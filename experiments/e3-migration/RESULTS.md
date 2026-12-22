# E3 迁移验证结果：Dubbo 3.3 Triple 存量服务 + Connect 客户端零改码加信封头调用

**结论：通过（4/4 断言）**。bench-host 上用 Maven 拉起 Dubbo 3.3.8 Triple 服务（`dubbox.e3.greet.Greeter`，JDK 17），本机未改造的 connect-go 客户端（gRPC 协议 + 7 个 `dubbox-*` 信封头）直接调用成功；不带任何信封头的存量客户端同样可调；错误以 HTTP/2 trailers-only 的 `grpc-status/grpc-message` 返回；`application/json` 形态也可被普通 HTTP 客户端携带信封头调用。交换两个发现：Dubbo 3.3.8 Triple REST 默认映射对继承 `GreeterImplBase` 的服务报 `AMBIGUOUS_MAPPING`；`DubboBootstrap.await()` 是阻塞到停机的，不能写在 READY 之前。

## 1. 被测对象

| 项 | 值 |
|---|---|
| 服务端 | `org.apache.dubbo:dubbo:3.3.8` + `dubbo-compiler:3.3.8`（`Dubbo3TripleGenerator`）+ protoc 4.33.4 + protobuf-java 4.33.4 |
| 服务实现 | `GreeterImpl implements Greeter`（Dubbo 3.3 stub 模式；**不感知任何 Dubbox 头**），`greet` 回 `hello,<name>`，`fail` 抛 `IllegalStateException(reason)` |
| 暴露方式 | `ProtocolConfig(CommonConstants.TRIPLE, 50071)`，无注册中心直连端口，`NettyPortUnificationServer` 绑定 `0.0.0.0:50071` |
| 调用方 | `connectrpc.com/connect v1.21.1`（Go，本机 macOS arm64），`connect.WithGRPC()` + 透传原始 protobuf 的 raw codec；`http2.Transport{AllowHTTP:true}` h2c |
| 运行环境 | bench-host（Linux x86_64，32C/125GB），JDK 17.0.21，Maven 3.8.7 |
| 服务端依赖体量 | **63 个 jar / 30 MB**（Dubbo 一个依赖带入 Netty 4.2 全家桶 40+ 个 jar：quic/io_uring/kqueue/dns/memcache/mqtt/redis/smtp/stomp/xml…）；空载常驻 **RSS ≈ 240 MB** |
| 服务端启动 | 进程内 `start()` 到可服务 **≈ 0.5 s**（页缓存热；`READY ... in_ms=481~509`） |

## 2. 断言与实测

| 编号 | 场景 | 期望 | 实测 | 结果 |
|---|---|---|---|---|
| T1 | connect-go gRPC + 7 个 `dubbox-*` 信封头（version/deadline/schema-hash/idempotency-key/tenant/intent/retry-budget）调用 `/dubbox.e3.greet.Greeter/greet` | 未改码 Dubbo 服务忽略未知头正常返回 | `hello,dubbo-3.3.8` | ✅ |
| T2 | 同一连接、同一客户端，**不带任何信封头**（模拟存量调用方） | 仍可调用（信封头是普通 HTTP 头，不破坏兼容） | `hello,dubbo-3.3.8` | ✅ |
| T3 | `/fail` 抛 `IllegalStateException("simulated-dubbo-error")`，读 HTTP/2 状态码与 `grpc-status/grpc-message` | 错误映射为 gRPC 状态码且消息可读 | `HTTP 200` + trailers-only 头 `grpc-status: 2 (UNKNOWN)`、`grpc-message: simulated-dubbo-error` | ✅ |
| T4 | 同服务 `POST /greeter/greet`，`Content-Type: application/json` + 信封头（curl 风格） | JSON 映射可调，信封头不干扰 | `200 {"message":"hello,curl-client"}` | ✅ |
| T5 | 同服务 `/fail` JSON 形态（记录用，不计入 pass） | 观察错误形态差异 | `HTTP 500 {"message":"simulated-dubbo-error","status":"500"}` | 记录 |

原始输出：`results/e3-result.json`；服务端日志：`results/dubbo-server-bench-host.log`。

## 3. 两个由实测暴露的坑（对白皮书的口径有直接影响）

1. **Dubbo 3.3.8 Triple 的 REST 默认映射与 `GreeterImplBase` 冲突**：按旧文档 `extends DubboGreeterTriple.GreeterImplBase` 时，Triple REST 默认映射把父类方法与子类重写方法各登记一次（`GreeterImpl#greet~G` 与 `DubboGreeterTriple$GreeterImplBase.greet~GS`，6 条映射），`Content-Type: application/json` 请求全部返回 `HTTP 500 {"message":"Ambiguous mapping for '/dubbox.e3.greet.Greeter/greet'"}`（gRPC 编码不受影响）。改为按 Dubbo 3.3 stub 模式 `implements Greeter`（4 个方法含 `greetAsync/failAsync`）后映射为 4 条、JSON 正常。
   → 说明存量 Dubbo 3.3 服务在「同一个端口上同时支持 JSON」时存在升级陷阱；Dubbox 若坚持「契约唯一真源 + JSON 只是编码映射」，必须在生成器层杜绝这种重复登记。
2. **`DubboBootstrap.await()` 是阻塞到停机**（内部 `Condition.await()` 循环直到 `destroy()` 唤醒）：`start().await()` 之后打印 READY 永远不会执行——实测只有进程被 kill 时 `await()` 返回才打印出 READY（导致探活误判）。正确顺序：`start()` → 打印 READY → `await()` 挂住主线程。
3. **trailers-only 错误响应**：Dubbo Triple 的错误把 `grpc-status/grpc-message` 放在**响应头**而非 HTTP/2 trailers 帧；Go 客户端只读 `resp.Trailer` 会拿到空值，必须回落到 `resp.Header`。且错误体不是 `google.rpc.Status` 结构，只有 `grpc-message` 文本——与 E1 的 Dubbox `ErrorInfo` 形成对比（迁移方要拿结构化的 reason/domain/metadata 需要改造或旁路）。
4. **JSON 路径的状态码语义与 gRPC 分叉**：同一异常 gRPC 编码是 `grpc-status 2`，JSON 编码是 `HTTP 500` + `{"status":"500"}`（非 `google.rpc.Status`）。也就是说 Dubbo Triple 的「一个服务三种编码」并不保证同一错误语义。
5. **环境变量代理干扰**：本机 `http_proxy` 会让 Go `http.Transport` 对 `192.0.2.10` 也走代理（绝对 URI 形式 `POST http://192.../fail`），Dubbo 按绝对路径找不到 Invoker 返回 404 `Invoker not found`；测试 HTTP 客户端须 `Proxy: nil`。

## 4. 复现

```bash
cd experiments/e3-migration
./remote_run.sh        # rsync dubbo-server -> bench-host, mvn compile, 启服务, 本机编译并跑 connect 客户端, 断言
```

前置：`ssh bench-host` 免密、bench-host 有 Maven 3.8.7 与 JDK 17、本机有 Go 1.25。脚本用 `ss -ltnp "sport = :50071"` 清理端口残留，结束时停掉远端服务。

## 5. 对白皮书第 8 节 / ADR 的修正建议

- E3 判定：**通过（有条件）**——Dubbo 3.3 Triple 的线格式确实是「HTTP/2 + gRPC 帧」，Dubbox 信封头作为普通 HTTP 头可被存量服务无损忽略，迁移路径在协议层成立。
- 条件：迁移方若同时使用 Dubbo 的 JSON/REST 能力，需处理 ①`ImplBase` 映射歧义 ②HTTP 状态码与 gRPC 码不一致 ③错误体缺结构化 `ErrorInfo`；这三种都要么改 Dubbo 配置/实现方式，要么由 Dubbox 网关侧做统一状态映射。
- 依赖体量口径可直接引用：单服务 63 jar / 30 MB / 空载 240 MB RSS，对照 E2「JDK-only」零依赖与 E1「三个 Go 模块」。
