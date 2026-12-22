#!/usr/bin/env bash
# 在 bench-host（32 核 Linux, JDK17）上构建并运行 E2，把结果同步回 results/bench-host/。
set -euo pipefail
cd "$(dirname "$0")"
REMOTE=bench-host
RDIR='~/dubbox-exp/e2-perf'

ssh "$REMOTE" 'mkdir -p ~/dubbox-exp/e2-perf'
rsync -az --delete \
  --exclude results --exclude jdk/out --exclude grpc/target --exclude certs \
  ./ "$REMOTE:$RDIR/"

ssh "$REMOTE" "cd $RDIR && ./gen_certs.sh && \
  mvn -q -DskipTests -f grpc/pom.xml package dependency:build-classpath -Dmdep.outputFile=target/cp.txt && \
  for i in 1 2 3; do JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 RUN_TAG=run\$i ./bench.sh || exit 1; done"

mkdir -p results/bench-host
rsync -az "$REMOTE:$RDIR/results/" results/bench-host/
echo "synced results/bench-host:"
ls -la results/bench-host
