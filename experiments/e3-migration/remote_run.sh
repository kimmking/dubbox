#!/usr/bin/env bash
# E3 迁移实验一键复现：bench-host 上构建/启动 Dubbo 3.3.8 Triple 服务，本机未改造 connect-go 客户端加 Dubbox 信封头调用。
# 前置：ssh bench-host 免密；bench-host 有 Maven 3.8.7 + JDK 17；本机有 Go 1.25+。
set -euo pipefail
HOST=${HOST:-bench-host}
ADDR=${ADDR:-192.0.2.10}
REMOTE_DIR=${REMOTE_DIR:-dubbox-exp/e3-migration}
PORT=${PORT:-50071}
ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

echo "== 1/6 rsync dubbo-server -> $HOST:~/$REMOTE_DIR"
ssh "$HOST" "mkdir -p ~/$REMOTE_DIR"
rsync -az --delete --exclude=server.pid --exclude=server.log dubbo-server "$HOST:~/$REMOTE_DIR/"

echo "== 2/6 mvn compile on $HOST"
ssh "$HOST" "cd ~/$REMOTE_DIR/dubbo-server && JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 mvn -B -DskipTests clean compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt > build.log 2>&1 || { tail -40 build.log; exit 1; }"

echo "== 3/6 start Dubbo Triple server on $HOST:$PORT"
BOOT_MS=$(ssh "$HOST" "cd ~/$REMOTE_DIR/dubbo-server
if [ -f server.pid ]; then kill \$(cat server.pid) 2>/dev/null || true; fi
if ss -ltn | grep -q ":$PORT "; then
  PIDS=\$(ss -ltnp "sport = :$PORT" 2>/dev/null | grep -o 'pid=[0-9]*' | cut -d= -f2 | sort -u)
  [ -n "\$PIDS" ] && kill \$PIDS 2>/dev/null || true
  sleep 0.5
fi
for i in \$(seq 1 50); do ss -ltn | grep -q ":$PORT " || break; sleep 0.1; done
if ss -ltn | grep -q ":$PORT "; then echo PORT_BUSY_$PORT; exit 1; fi
rm -f server.log
CP=\"target/classes:build/generated/source/proto/main/java:\$(cat target/cp.txt)\"
S=\$(date +%s%3N)
nohup /usr/lib/jvm/java-17-openjdk-amd64/bin/java -Dport=$PORT -cp \"\$CP\" dubbox.e3.greet.TriGreeterServer </dev/null > server.log 2>&1 &
echo \$! > server.pid
for i in \$(seq 1 600); do
  if grep -a -q '^READY' server.log 2>/dev/null; then break; fi
  sleep 0.1
done
if ! grep -a -q '^READY' server.log; then echo BOOT_FAILED; tail -30 server.log; exit 1; fi
E=\$(date +%s%3N)
echo \$((E-S))")
READY_LINE=$(ssh "$HOST" "grep -a '^READY' ~/$REMOTE_DIR/dubbo-server/server.log | tail -1")
echo "   in-process startup: $READY_LINE (wall from spawn: ${BOOT_MS}ms)"

echo "== 4/6 build connect-go client locally"
(cd connect-client && go build -o bin/connectclient ./cmd/connectclient)

echo "== 5/6 run connect client -> Dubbo Triple ($HOST:$PORT)"
mkdir -p results
./connect-client/bin/connectclient -addr "$ADDR:$PORT" \
  -proto dubbo-server/src/main/proto/greet.proto -out results/e3-result.json > /dev/null

echo "== 6/6 collect logs and assert"
rsync -az "$HOST:~/$REMOTE_DIR/dubbo-server/server.log" results/dubbo-server-bench-host.log
python3 - <<'PY'
import json, sys
r = json.load(open('results/e3-result.json'))
print('checks:', json.dumps(r['checks'], ensure_ascii=False))
print('t1(gRPC+envelope):', r.get('t1_reply'))
print('t2(gRPC no envelope):', r.get('t2_reply'))
print('t3 fail -> grpc-status:', r.get('fail_grpc_code'), r.get('fail_grpc_code_name'), '|', r.get('fail_raw'))
print('t4(JSON+envelope):', r.get('t4_http_status'), r.get('t4_body'))
print('t5(fail JSON):', r.get('t5_fail_json'))
print('PASS' if r['pass'] else 'FAIL')
sys.exit(0 if r['pass'] else 1)
PY
ssh "$HOST" "cd ~/$REMOTE_DIR/dubbo-server && kill \$(cat server.pid) 2>/dev/null || true"
for i in $(seq 1 50); do ssh "$HOST" "ss -ltn | grep -q ':$PORT '" || break; sleep 0.1; done
echo "E3 done: pass=$(python3 -c "import json;print(json.load(open('results/e3-result.json'))['pass'])")"
