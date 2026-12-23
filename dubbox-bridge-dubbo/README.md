# dubbox-bridge-dubbo

Dubbo 迁移桥（可选 artifact）：把 Dubbox/1 请求转成 **Dubbo 2.7 泛化调用**（`GenericService.$invoke`），
并把后端异常补全为 Dubbox 结构化错误体（spec §7.2 迁移桥三条件）。唯一带 Dubbo 依赖的模块；
`dubbox-core` / `codec` / `transport` 仍 0 第三方运行时依赖。

## 用法

请求体（JSON，`POST` 到桥端点）：

```json
{"method":"sayHello","types":["java.lang.String"],"args":["world"]}
```

- `method` 必填；`args` 可选（默认空数组）；`types` 可选，缺省按 `args` 值类型推断
  （`String`/`Integer`/`Long`/`Double`/`Boolean`/`Map`/`List`/`null → java.lang.Object`）。
- 响应体：`{"result":<json>}`。
- 请求体非法（非 JSON / 非对象 / 缺 `method` / `types` 与 `args` 长度不一致）→
  `DUBBOX_BRIDGE_BAD_REQUEST`（`invalid_argument` 3 / 400，retryable=false）。

装配（挂在 H2Server 桥端点，跳过信封校验，spec §7.3）：

```java
H2Server server = new H2Server(9447, null, serverCtx, null, null, null);
server.registerBridge(DubboBridge.DEFAULT_PATH, new DubboBridge(genericService));
```

CLI（直连 Dubbo 2.7 provider，无注册中心）：

```bash
java --add-opens java.base/java.lang=ALL-UNNAMED \
  -cp "dubbox-bridge-dubbo/target/classes:dubbox-transport-http/target/classes:dubbox-core/target/classes:$(cat cp.txt)" \
  dev.dubbox.bridge.dubbo.DubboBridgeServer \
  9447 certs/server.pem certs/server.key certs/ca.pem \
  dubbo://127.0.0.1:20880 com.example.DemoService
# READY dubbox-bridge-dubbo port=9447 iface=com.example.DemoService url=dubbo://127.0.0.1:20880
```

## 错误映射（`DubboErrors`）

| 后端异常 | Dubbox reason | gRPC / HTTP | retryable | details |
|---|---|---|---|---|
| `RpcException.isTimeout()` | `DUBBOX_UNAVAILABLE` | 14 / 503 | true（`retry_after_ms=100`） | `backend=dubbo`、`method`、`rpc_code`、`cause=timeout` |
| `RpcException.isBiz()`（业务方法抛出） | `DUBBOX_INTERNAL` | 13 / 500 | false | `cause=biz`、`error_class`、`method` |
| 其余 `RpcException`（无提供者/网络/序列化） | `DUBBOX_UNAVAILABLE` | 14 / 503 | true | `cause=transport`、`rpc_code` |
| 非 Dubbo 异常 | `DUBBOX_INTERNAL` | 13 / 500 | false | `cause=unknown`、`error_class` |

## 测试（8）

- `DubboBridgeTest`（7）：显式 `types` 调用、`args` 类型推断、timeout/biz/transport 三类异常映射、
  5 种非法请求体、真实 mTLS H2Server 桥端点无信封端到端（含 timeout 结构化错误）。
- `DubboProviderDirectTest`（1）：内嵌 Dubbo 2.7.18 provider（`ServiceConfig` + `dubbo://127.0.0.1:<port>` 直连，
  `RegistryConfig.NO_AVAILABLE`）经桥泛化调用返回 `{"result":"hello dubbo"}`。

## 依赖与运行注意

- `org.apache.dubbo:dubbo:2.7.18`（传递：netty 4.1.66、javassist 3.23、gson 2.8.5、spring 5.2.8 等，仅本模块 classpath）。
- Dubbo 2.7 的 javassist 代理生成在 JDK 17+ 需要 opens：`--add-opens java.base/java.lang=ALL-UNNAMED`
  （surefire 已配 `java.lang`/`java.util`/`java.lang.reflect`/`java.net`/`java.math`）。

## 边界

- 方向只做 Dubbox/1 → Dubbo（调用存量 provider）；反向（Dubbo 客户端 → Dubbox 服务）不在本原型范围。
- 参数走泛化调用的 JSON 形态（标量/Map/List），不做 proto↔POJO 字段映射；返回值经 JSON 序列化。
- 直连 URL 为主；注册中心发现（ZooKeeper/Nacos）未验证。Dubbo 3.x（triple 协议）未验证。
- 桥端点是独立端口 + 独立 H2Server（按端点能力声明），不校验信封头。
