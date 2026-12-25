# P10：冷启动 / 体积 / 内存与 native-image（ROADMAP 主题 10）结果 — 2026-12-25

> 结论先行：**三形态对比表已给出；native-image 验收「启动 <50 ms 且 p99 退化 ≤20%」只在 64 B 小包上成立，
> 256 KiB 大包 p99 退化 +330% 不达标 → 对本项目（mTLS 默认开、含大包场景）结论是「不建议」**。
> 本机 Apple M4 / Zulu JDK 25.0.3 / Oracle GraalVM 25.0.4（社区版 native-image）。
> 实测：JVM（G1/ZGC/Serial）ready wall 142–170 ms（进程内 93–104 ms）、RSS 126–270 MB；
> jlink 裁剪运行时（32 MB 镜像）与原 JVM 几乎相同（ready 186 ms / RSS 153 MB，只省体积）；
> native-image 二进制 30.9 MB、ready wall **47.8 ms**（进程内 30 ms）、RSS **99 MB**、64 B p99 **164 µs（比 JVM 好 −53%）**，
> 但 256 KiB mean 7.5 ms / p99 7.9 ms vs JVM 0.73 / 1.79 ms（**10× / 4.4× 慢**）。
> 对照实验（JVM `-XX:-UseAES`：256 KiB mean 735 → 3010 µs，+4.1×）指向根因：**native-image 在该平台
> 没有 TLS AES-GCM 硬件加速**（软件 AES），TLS 默认开的 Dubbox 在大包上被 AEAD 拖慢。

## 1. 交付物

| 文件 | 说明 |
|---|---|
| `experiments/e7-coldstart/src/ColdStartServer.java` | 最小被测服务：mTLS `H2Server` + Echo 端点，打印进程内 `{"ready_ms":..}`，支持 `lifeMs` 到点退出 |
| `experiments/e7-coldstart/src/ColdStartClient.java` | 所有形态共用的 JVM 客户端（mTLS `HttpClientTransport`，64 B / 256 KiB sequential mean/p50/p99） |
| `experiments/e7-coldstart/measure.py` | 形态矩阵度量：`/usr/bin/time -l` 取 max RSS、wall↔ready 计时（读 ready 行）、统一客户端；2 轮 |
| `experiments/e7-coldstart/run.sh` | 一键：编内核 classes → 202 KB fat jar → `jlink` 32 MB 运行时（`java.base,java.net.http,jdk.crypto.ec`）→ `native-image --enable-https`（43.6 s）→ measure |
| `p10-results/` | `startup-matrix.jsonl`、`sizes.txt`、`native-image-build.log`、本报告 |

## 2. 度量矩阵（2 轮，每轮取中位；本机 M4，loopback，mTLS；server 每组 `-Xms64m -Xmx256m`，native-image 默认堆）

| 形态 | ready wall (ms) | ready 进程内 (ms) | max RSS (MB) | 64 B mean / p99 (µs) | 256 KiB mean / p99 (µs) | 体积 |
|---|---|---|---|---|---|---|
| JVM G1（`-XX:+UseG1GC`） | 141.9 | 93.0 | 148.8 | 102.1 / 346 | 740.1 / 1756 | jar 202 KB + JDK |
| JVM ZGC（`-XX:+UseZGC`） | 169.8 | 104.0 | 269.6 | 102.3 / 379 | 744.8 / 1781 | 同上 |
| JVM Serial（`-XX:+UseSerialGC`） | 155.2 | 93.5 | 125.8 | 108.4 / 376 | 721.1 / 1859 | 同上 |
| jlink 运行时（G1） | 185.9 | 111.0 | 152.9 | 99.5 / 376 | 728.5 / 1871 | 镜像 32 MB（3 模块：java.base、java.net.http、jdk.crypto.ec） |
| **native-image**（GraalVM 25.0.4） | **47.8** | **30.0** | **99.1** | **94.7 / 164** | **7500.1 / 7872** | 可执行文件 30.9 MB（构建 43.6 s，峰值 2.47 GB RSS） |

原始数据 `p10-results/startup-matrix.jsonl`（每形态 2 轮：`ready_wall_ms`、`ready_inproc_ms`、`rss_mb`、
`p64_*`、`p262144_*`）；体积 `p10-results/sizes.txt`。
说明：进程内 ready 含 `Pem.context`（JCA 首次初始化 + X.509/私钥解析）；ZGC 的 RSS 含大页/并发标记区，故显著高于 G1/Serial。

### 2.1 native-image 验收对照

| 验收项 | 结果 |
|---|---|
| native-image 启动 < 50 ms | ✔ 进程内 30 ms；wall 47.8 ms（两轮 39.3 / 56.2 ms，贴着 50 ms 线） |
| p99 退化 ≤ 20% | **拆分**：64 B p99 164 vs 346 µs（**−53%，更好**）；256 KiB p99 7872 vs 1756 µs（**+330%，不达标**） |
| 可复现脚本 | ✔ `experiments/e7-coldstart/run.sh`（需 `GRAALVM_HOME`） |
| 三形态对比表 | ✔ §2 |

### 2.2 归因：为什么 native-image 大包变慢

- 64 B：每调用 TLS 记录很小（AES-GCM 处理量小），native-image 的「无 JVM 启动 + 更小 RSS + 更稳 p99」优势体现（p99 −53%）。
- 256 KiB：TLS 1.3 AES-GCM 变为主要成本。**对照实验**：同一 JVM（G1）加 `-XX:-UseAES`（关掉 AES 硬件内建）后
  256 KiB mean 735 → **3010 µs（+4.1×）**、64 B mean 102 → 193 µs；native-image 实测 256 KiB 7.5 ms（比 JVM 软件 AES 还慢 ~2.5×），
  方向一致 → **native-image 在该 macOS aarch64 平台上没有 TLS AEAD 硬件加速（软件 AES）**，加上 TLS 默认开，
  大包被 AEAD 拖慢；同类证据见 P3 归因（JDK 17 `UseAES=false` 时 256 KiB 慢 13 倍）。
- jlink：只裁剪运行时体积（32 MB），启动/RSS/延迟与完整 JDK 的 JVM 无实质差异（class 加载与 JIT 照旧）；对「体积」目标有意义，对「启动/内存」目标不如 native-image。

## 3. 结论与建议

- 对 Dubbox 这种 **mTLS 默认开 + 大包** 的 RPC 网关/代理：**不建议**用 native-image（除非目标平台的 native-image
  有 AES-GCM 硬件加速，或关闭传输 TLS 交给 TLS 终止代理）；JVM（G1 或 Serial 更省内存，ZGC 更贵）足够：
  wall 142–155 ms 满足白皮书 ≤200 ms 预算，RSS 126–149 MB，p99 与其它形态持平。
- 若场景是**小包 + 启动敏感**（CLI/边缘函数/sidecar 控制面）：native-image 有明确收益（启动 −66%、RSS −33%、64 B p99 −53%），
  可配 `--enable-https` 构建（43.6 s）。
- jlink（32 MB 运行时）适合只想要更小分发体积的场景；三项指标不改。
- 未验证：Linux/x86 GraalVM native-image 的 AES 加速（bench-host 不可达；`PENDING-147.md` P7 保留）、
  native-image 的 `-march`/PGO/堆上限调优、`--enable-monitoring` 可观测性。

## 4. 复现

```bash
# 需 GRAALVM_HOME 指向 GraalVM 25（含 native-image）；默认 /tmp/gvm/graalvm-jdk-25.0.4+7.1/Contents/Home
export GRAALVM_HOME=/path/to/graalvm-jdk-25
cd experiments/e7-coldstart && ./run.sh results 2
# 对照实验（JVM 关闭 AES 内建）：
java -Xms64m -Xmx256m -XX:+UseG1GC -XX:-UseAES \
  -cp build/coldstart-app.jar dev.dubbox.coldstart.ColdStartServer 19588 ../../dubbox-transport-http/certs 12000 &
java -cp "<core>:<codec>:<transport>:build/classes" dev.dubbox.coldstart.ColdStartClient \
  19588 ../../dubbox-transport-http/certs 262144 200 100   # mean ≈ 3010 µs
```