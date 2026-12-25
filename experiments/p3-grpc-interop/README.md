# P3 对端验证：真实 gRPC-Java / gRPC-Go 客户端与流式吞吐对照（bench-host）

依据 ROADMAP 主题 2 / 3 的验收项：

- 主题 2：gRPC-Java、gRPC-Go 客户端各跑 256 KiB / 1 MiB / 4 MiB 流式与大包 unary 全部通过。
- 主题 3：流式吞吐 ≥ 同轮 grpc-java 的 80%；取消/deadline 语义（Java 单测 + 三语言 conformance 覆盖）。

## 文件

| 文件 | 作用 |
|---|---|
| `InteropServer.java` | 被测 Dubbox H2Server（mTLS，gRPC 兼容 `content-type: application/grpc`）：`Grpc/Echo`（unary 回显）、`Grpc/Collect`（client-stream 聚合）、`Grpc/StreamEcho`（full-duplex 回显）、`Grpc/ServerStream`（3 条）、`Grpc/Slow`（2s 阻塞，测 deadline） |
| `GrpcJavaClient.java` | 真实 gRPC-Java 1.66.0 客户端（raw Marshaller，无 protoc）：4 档形态 × 3 档大小 + deadline |
| `go/main.go` | 真实 gRPC-Go 1.66.0 客户端（自定义 raw codec）：同矩阵 |
| `StreamBenchServer.java` | grpc-java 1.66.0 服务端（mTLS，`Grpc/StreamEcho` full-duplex 回显） |
| `StreamBenchClient.java` | 流式吞吐基准客户端（gRPC-Java，窗口 16 条在途），对 Dubbox / grpc-java 两侧同口径测量 |
| `pom.xml` | 仅用于生成 gRPC-Java 依赖 classpath（`dependency:build-classpath`） |

## bench-host 运行步骤

```bash
# 同步内核类（本地 mvn compile 后）
rsync -az --delete dubbox-core/target/classes/ root@bench-host:/root/dubbox-p3/core/
rsync -az --delete dubbox-codec-proto/target/classes/ root@bench-host:/root/dubbox-p3/codec/
rsync -az --delete dubbox-transport-http/target/classes/ root@bench-host:/root/dubbox-p3/transport/
rsync -az experiments/p3-grpc-interop/ root@bench-host:/root/dubbox-p3/interop/

# bench-host 上编译
cd /root/dubbox-p3/interop
J=/usr/lib/jvm/java-21-openjdk-amd64
CP=/root/dubbox-p3/transport:/root/dubbox-p3/core:/root/dubbox-p3/codec
$J/bin/javac -cp "$CP" -d . InteropServer.java
mvn -q -o dependency:build-classpath -Dmdep.outputFile=cp.txt   # 首次可去掉 -o
$J/bin/javac -cp "$(cat cp.txt)" -d . GrpcJavaClient.java StreamBenchServer.java StreamBenchClient.java

# 启动 Dubbox InteropServer（9455）与 grpc-java 基准服务端（9456）
(setsid $J/bin/java -Xms1g -Xmx1g -cp "$CP:." InteropServer 9455 /root/dubbox-p3/certs > server.log 2>&1 < /dev/null &)
(setsid $J/bin/java -Xms1g -Xmx1g -cp "$(cat cp.txt):." StreamBenchServer 9456 /root/dubbox-p3/certs > bench-server.log 2>&1 < /dev/null &)

# 对端验证
$J/bin/java -cp "$(cat cp.txt):." GrpcJavaClient 127.0.0.1 9455 /root/dubbox-p3/certs
export PATH=/usr/local/go/bin:$PATH GOPROXY=https://goproxy.cn,direct
(cd go && go mod tidy && go run . 127.0.0.1 9455 /root/dubbox-p3/certs)

# 流式吞吐（3 轮交替顺序，payload×消息数：4 KiB×50000 / 64 KiB×5000 / 1 MiB×300）
for round in 1 2 3; do
  for cfg in "4096 50000" "65536 5000" "1048576 300"; do
    set -- $cfg
    [ $((round % 2)) -eq 1 ] && order="dubbox grpc-java" || order="grpc-java dubbox"
    for t in $order; do
      [ "$t" = dubbox ] && port=9455 || port=9456
      $J/bin/java -Xms1g -Xmx1g -cp "$(cat cp.txt):." StreamBenchClient 127.0.0.1 $port /root/dubbox-p3/certs $t $1 $2
    done
  done
done
```

## 结果摘要（2026-12-24，bench-host）

- `GrpcJavaClient`：256 KiB / 1 MiB / 4 MiB ×（unary、client-stream、server-stream、full-duplex）全 PASS；deadline 250 ms → `DEADLINE_EXCEEDED`（252 ms）。原始输出 `p3-results/interop-java.txt`。
- Go 客户端：同矩阵全 PASS；deadline → `DeadlineExceeded`（250 ms）。原始输出 `p3-results/interop-go.txt`。
- 流式吞吐（MB/s，3 轮中位数，同一 gRPC-Java 客户端驱动两侧 mTLS 服务端）：

| payload × 消息数 | Dubbox | grpc-java | 比值 |
|---|---|---|---|
| 4 KiB × 50,000 | 204.0 | 217.4 | 93.8% |
| 64 KiB × 5,000 | 564.9 | 613.7 | 92.0% |
| 1 MiB × 300 | 815.1 | 793.1 | 102.8% |

原始输出 `p3-results/stream-bench3.txt`（优化前 `stream-bench2.txt` 记录 64 KiB 为 78.6%，本目录未保留，结论见 `p3-results/P3-RESULTS.md`）。
