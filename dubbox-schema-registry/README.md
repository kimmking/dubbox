# dubbox-schema-registry

可选 artifact：**schema registry**（descriptor → `schema-hash` 注册/校验）与**兼容性门禁**（breaking / lint）。
仅 JDK + `dubbox-agent`（descriptor 最小解析器、最小 JSON），**0 第三方依赖**。

白皮书 P2 要求：「`.proto`（Editions）唯一真源 → schema registry 与兼容性门禁（breaking / lint / 公共字段注释必填）」。
`schema-hash` 口径与内核一致：整个 descriptor set 字节的 SHA-256 小写 hex（spec §3，`SchemaHash.of`）。

## 用法

```bash
# 构建（首次）
mvn -B -q -pl dubbox-schema-registry -am package -DskipTests
CP="dubbox-schema-registry/target/classes:dubbox-agent/target/classes:dubbox-codec-proto/target/classes"

# 注册 descriptor set 中全部 service（schema_hash + 方法签名）到 spec/registry.json
java -cp "$CP" dev.dubbox.registry.RegistryCli register spec/registry.json path/to/descriptor.pb 1

# 校验：descriptor 中每个 service 必须已注册、哈希一致、方法签名一致
java -cp "$CP" dev.dubbox.registry.RegistryCli verify spec/registry.json path/to/descriptor.pb

# 兼容性门禁：旧 → 新 descriptor 的 breaking 变更 + 注释 lint（breaking>0 或 lint 非空 → exit 1）
java -cp "$CP" dev.dubbox.registry.RegistryCli check old.pb new.pb [service]

# 注释 lint：service / method / 输入输出 message 字段注释必填
java -cp "$CP" dev.dubbox.registry.RegistryCli lint path/to/descriptor.pb

# 列出注册表
java -cp "$CP" dev.dubbox.registry.RegistryCli list spec/registry.json
```

退出码：`0` 通过；`1` 门禁失败（未注册 / 哈希漂移 / 方法签名漂移 / breaking / lint）；`2` 用法或 IO 错误。

## 注册表格式（`spec/registry.json`）

```json
{
  "format_version": 1,
  "services": {
    "shop.v1.OrderService": {
      "schema_hash": "939d5ccd52d270552b92cb93c3783a99ec3d29b0956d1fb607b20aa76cfb273d",
      "version": "1",
      "source_file": "orders/v1/orders.proto",
      "methods": [
        {"name": "GetOrder", "input": ".shop.v1.GetOrderRequest", "output": ".shop.v1.Order",
         "client_streaming": false, "server_streaming": false}
      ]
    }
  }
}
```

## 兼容性规则（`Compat.diff`）

breaking（任一出现即门禁失败）：

| 类别 | 规则 |
|---|---|
| 方法 | 删除；streaming 形态变化（unary / client stream / server stream / bidi）；输入/输出 message 类型变化 |
| 字段 | 删除；编号变化；字段名 / JSON 名变化；proto 类型或 message/enum 类型变化；repeated 变化 |
| 枚举 | 枚举值删除 |

非 breaking：新增方法、新增字段（未复用被删编号）、新增枚举值、注释变化（service / method / field）。

注释 lint 口径与 `dubbox-agent` 一致：service、每个 method、被引用的输入/输出 message 的每个字段都必须有注释。

## 与 CI 门禁的关系

`scripts/ci.sh` 的第三步即本模块门禁：对 `spec/registry.json` 与 `dubbox-agent` 的两个夹具 descriptor
（`shop-orders.pb` / `inventory.pb`）执行 `verify` ×2、`lint` ×2、`check`（自比较）。
仓库级门禁一次跑完：spec 夹具 → Java 全量测试 → schema registry → Go conformance → TS conformance。

## 边界

- descriptor set 需由 `protoc --include_source_info --include_imports --descriptor_set_out=...` 生成（lint 依赖注释）。
- 只解析 service / method / message 字段 / 注释；不做 proto 语法解析、不做 wire 兼容的完整规则集
  （如 `reserved`、oneof 语义、packed 编码变化）；`oneof` 成员按普通字段处理。
- 注册表是文件型（JSON），不含服务发现 / 签名 / 权限；多副本同步留给控制面。
