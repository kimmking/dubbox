#!/usr/bin/env bash
# 在 bench-host（32 核 Linux）上跑 E2 变体矩阵：3 轮 × {jdk17-base, jdk17-opt, jdk21-opt-vt, grpc17, grpc21}，
# 把结果同步回 results/bench-host/。
#   jdk17-base : DUBBOX_BENCH_OPT=           （E2 原始基线，Java 17 运行）
#   jdk17-opt  : nodelay,batchflush,window   （协议优化，Java 17 运行）
#   jdk21-opt-vt: nodelay,batchflush,window,vthread（协议优化 + 虚拟线程，Java 21 运行）
#   grpc17/grpc21: grpc-java 对照（Java 17 / 21 运行）
set -euo pipefail
cd "$(dirname "$0")"
REMOTE=bench-host
RDIR='~/dubbox-exp/e2-perf'
JDK17=/usr/lib/jvm/java-17-openjdk-amd64
JDK21=/usr/lib/jvm/java-21-openjdk-amd64

ssh "$REMOTE" 'mkdir -p ~/dubbox-exp/e2-perf'
rsync -az --delete \
  --exclude results --exclude jdk/out --exclude grpc/target --exclude certs \
  ./ "$REMOTE:$RDIR/"

ssh "$REMOTE" "cd $RDIR && ./gen_certs.sh && \
  mvn -q -DskipTests -f grpc/pom.xml package dependency:build-classpath -Dmdep.outputFile=target/cp.txt && \
  pkill -f 'dubbox.bench.JdkH2[S]erver' 2>/dev/null; sleep 0.5; \
  for i in 1 2 3; do
    JAVA_HOME=$JDK17 RUN_TAG=round\$i OPT_TAG=base    DUBBOX_BENCH_OPT= PHASES=jdk ./bench.sh || exit 1
    JAVA_HOME=$JDK17 RUN_TAG=round\$i OPT_TAG=opt     DUBBOX_BENCH_OPT=nodelay,batchflush,window PHASES=jdk ./bench.sh || exit 1
    JAVA_HOME=$JDK21 RUN_TAG=round\$i OPT_TAG=opt-vt  DUBBOX_BENCH_OPT=nodelay,batchflush,window,vthread PHASES=jdk ./bench.sh || exit 1
    JAVA_HOME=$JDK17 RUN_TAG=round\$i OPT_TAG=grpc17  PHASES=grpc ./bench.sh || exit 1
    JAVA_HOME=$JDK21 RUN_TAG=round\$i OPT_TAG=grpc21  PHASES=grpc ./bench.sh || exit 1
  done"

mkdir -p results/bench-host
rsync -az "$REMOTE:$RDIR/results/" results/bench-host/
echo "synced results/bench-host:"
ls -la results/bench-host/*.jsonl
