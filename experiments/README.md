# Dubbox 先行实验 E1–E5：可行性排序与执行记录

> 对应白皮书第 8 节「五个先行验证实验」。本目录只做验证，不产出框架实现。

## 结论：按可行性从高到低

| 顺序 | 实验 | 可行性 | 主要依据 | 执行环境 | 状态 |
|---|---|---|---|---|---|
| 1 | **E1 互通** | 最高 | 单个 Go 模块即可：`grpc-go` 服务端 + `connect-go` 客户端；依赖仅 protobuf/grpc/connect 三个模块；本机已装 protoc 34.1、Go 1.25.5，插件可即时安装；无外部服务、无账号 | 本机 macOS arm64 | **通过**：50/50 断言，见 `e1-interop/RESULTS.md` |
| 2 | **E5 外置治理** | 高 | 复用 E1 的 Go+gRPC 栈；delta xDS 只需 envoy discovery 两个消息类型；控制面与客户端都在同一仓库、同一进程组可控；唯一工作量是客户端 ~300 行与 LKG 状态机 | 本机 | **通过**：热更新/回退拒绝/SIGKILL 后 LKG 60/60，见 `e5-xds/RESULTS.md` |
| 3 | **E2 性能下限** | 中 | 客户端 `java.net.http.HttpClient` 现成；难点是 **JDK 没有内置 HTTP/2 服务端**，要用 `ServerSocket` + 最小 HPACK/帧解析自写（零依赖的代价要实测）；基准需独占机器，放 bench-host（32 核 / 125 GB，Linux 6/7）。首轮两个不达标项当日完成根因修复（冷启动：服务端 Nagle × 延迟 ACK；并发 p99：Java 21 + 虚拟线程）；另以 NIO 对照版否证「换 I/O 模型可追平 p50/吞吐」假设 | bench-host（Linux x86_64）+ Java 17/21 | **通过（吞吐观察项）**：冷首调 6.05–7.36ms vs grpc 5.98–6.25ms；8 路并发 p99 ≤ grpc +8.4%（21 版反超 −3%）；并发 p50/吞吐 +39%/−17% 观察项（NIO 对照：无收益、p99 恶化 36%），见 `e2-perf/RESULTS.md` |
| 4 | **E4 Agent** | 中 | proto→MCP tools / A2A Agent Card 生成器纯解析 descriptor，简单；LLM 用 bench-host 上已运行的 `llama-server`（Qwen4-35B-A3B，OpenAI 兼容，:8082，需验证工具调用）；预算 429 逻辑在 E1 服务端上增量很小 | 本机生成 + bench-host 推理 | **通过**：0 手写描述，预算超限被模型正确理解，见 `e4-agent/RESULTS.md` |
| 5 | **E3 迁移** | 最低 | 需要拉取 Dubbo 3.3.8 全套运行时并跑起 Triple 服务：依赖图最重、Triple 代码生成链（protoc 插件 / 泛化调用）版本敏感，是五个里唯一可能被「构建与启动」本身卡住的实验 | bench-host（Maven 3.8.7 + Java 17/21） | **通过（有条件）**：4/4 断言，gRPC/JSON 均可加信封头调用；暴露 ImplBase 映射歧义、await 阻塞、错误体无 ErrorInfo；63 jar / 30 MB / 240 MB RSS，见 `e3-migration/RESULTS.md` |

**排序口径**：可行性 = 依赖体量 × 环境准备成本 × 结果不确定性 × 失败是否容易归因。先做能被最小代价证伪、且能复用到后续实验的（E1 的客户端/信封校验是 E5、E4、E3 的公共底座）。

## 环境速查（2026-12-22 实测）

| 项 | 本机（macOS arm64） | bench-host（Linux x86_64） |
|---|---|---|
| CPU/内存 | Apple M4 / 16 GB | 32 核 / 125 GB，RTX 4090 23 GB |
| JDK | 8 / 11 / 17.0.19 / 25.0.3 | 8 / 17 / 21（默认 21） |
| Maven | 3.9.15 | 3.8.7 |
| Go | 1.25.5 | 未安装 |
| protoc | 34.1 | 未安装 |
| Docker | 无 | 29.1.3（root 可用） |
| LLM | OPENROUTER_API_KEY 由运行环境注入 | llama-server :8082（Qwen4-35B-A3B）；litellm :4000 需 key |
| 网络 | Maven Central / goproxy.cn / GitHub 均 200 | Maven Central / goproxy.cn 200 |

## 目录约定

```
experiments/
  README.md                本文件（排序、口径、结果索引）
  e1-interop/              E1：protobuf + grpc-go 服务端 + connect-go 客户端 + 信封校验
  e5-xds/                  E5：delta xDS 控制面 + 客户端（热更新 / fail-static）
  e2-perf/                 E2：JDK-only h2 unary 与 grpc-java 同机对照
  e4-agent/                E4：proto → MCP tools / A2A Agent Card + LLM 调用 + 预算超限
  e3-migration/            E3：Dubbo 3.3 Triple 服务 + connect 客户端零改码调用
  e6-dubbo-perf/           E6：与 Dubbo 3.3 对照基准 + P4/P5 脚本（netem / 治理矩阵）
  e7-coldstart/            P10：冷启动 / jlink / native-image 矩阵
  governance-bench/        主题 5：治理热路径本机基准
  h2-dos/                  主题 11：HTTP/2 DoS 攻击 before/after
  p3-grpc-interop/         P3：gRPC-Java / gRPC-Go 对端互操作与流式基准
  p12-cleanroom/           主题 12：隔离代理洁净室 Node 服务端 + SPEC-GAPS
  rtt-proxy/               主题 4：用户态 RTT 延迟代理
  shadow-drill/            影子流量离线演练
  triple-bridge/           P7：Dubbo 2.7 泛化桥 vs 3.3 Triple 桥基准
  wasm-policy/             主题 8/17：Rust 策略模块源码与 WASM 基准
  istio-xds/               主题 6/P8：真实 Istio 1.24.2（kind）delta ADS/EDS 联调
  official-agent-interop/  主题 19：官方 MCP TS SDK / A2A JS SDK 客户端互操作
```

每个实验目录包含：源码、`run.sh`（可复现）、`results/`（原始输出与结论）。
