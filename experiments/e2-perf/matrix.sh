#!/usr/bin/env bash
# 在 bench-host 上执行的变体矩阵（由 remote_run.sh 同步过去后用 nohup 后台执行）。
# 完成（或失败）后写 results/MATRIX_DONE / results/MATRIX_FAIL，供本地轮询。
set -euo pipefail
cd "$(dirname "$0")"
JDK17=/usr/lib/jvm/java-17-openjdk-amd64
JDK21=/usr/lib/jvm/java-21-openjdk-amd64

./gen_certs.sh
mvn -q -DskipTests -f grpc/pom.xml package dependency:build-classpath -Dmdep.outputFile=target/cp.txt
pkill -f "dubbox.bench.JdkH2[S]erver" 2>/dev/null || true
pkill -f "dubbox.bench.NioH2[S]erver" 2>/dev/null || true
sleep 0.5

for i in 1 2 3; do
  JAVA_HOME=$JDK17 RUN_TAG=round$i OPT_TAG=base   DUBBOX_BENCH_OPT= PHASES=jdk ./bench.sh || { touch results/MATRIX_FAIL; exit 1; }
  JAVA_HOME=$JDK17 RUN_TAG=round$i OPT_TAG=opt    DUBBOX_BENCH_OPT=nodelay,batchflush,window PHASES=jdk ./bench.sh || { touch results/MATRIX_FAIL; exit 1; }
  JAVA_HOME=$JDK21 RUN_TAG=round$i OPT_TAG=opt-vt DUBBOX_BENCH_OPT=nodelay,batchflush,window,vthread PHASES=jdk ./bench.sh || { touch results/MATRIX_FAIL; exit 1; }
  JAVA_HOME=$JDK21 RUN_TAG=round$i OPT_TAG=nio    DUBBOX_BENCH_OPT= SERVER_CLASS=dubbox.bench.NioH2Server PHASES=jdk ./bench.sh || { touch results/MATRIX_FAIL; exit 1; }
  JAVA_HOME=$JDK17 RUN_TAG=round$i OPT_TAG=grpc17 PHASES=grpc ./bench.sh || { touch results/MATRIX_FAIL; exit 1; }
  JAVA_HOME=$JDK21 RUN_TAG=round$i OPT_TAG=grpc21 PHASES=grpc ./bench.sh || { touch results/MATRIX_FAIL; exit 1; }
done

# 冷启动分段探针（根因证据链，保留在结果里）
(DUBBOX_BENCH_OPT=nodelay,batchflush,window $JDK21/bin/java -Xms512m -Xmx512m -cp jdk/out dubbox.bench.JdkH2Server 9443 certs/server.pem certs/server.key certs/ca.pem > /tmp/probe-server.log 2>&1 &) && sleep 1.5
$JDK21/bin/java -cp jdk/out dubbox.bench.ColdStartProbe 9443 certs/client.pem certs/client.key certs/ca.pem 12 results/probe-bench-host-nodelay.jsonl || true
pkill -f "dubbox.bench.JdkH2[S]erver" 2>/dev/null || true

touch results/MATRIX_DONE
echo "matrix done"
