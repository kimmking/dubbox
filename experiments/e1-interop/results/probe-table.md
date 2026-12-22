| 目标 ← 客户端 | 协议 | 用例 | 期望 | 实际 | 结果 |
|---|---|---|---|---|---|
| grpc-go  <- connect-go(gRPC) | gRPC | unary_get_ok | ok | ok | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | unary_create_idempotent | ok | ok | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | missing_deadline | invalid_argument / DUBBOX_DEADLINE_REQUIRED | invalid_argument / DUBBOX_DEADLINE_REQUIRED | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | expired_deadline | deadline_exceeded / DUBBOX_DEADLINE_EXPIRED | deadline_exceeded / DUBBOX_DEADLINE_EXPIRED | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | unknown_dubbox_header | invalid_argument / DUBBOX_UNKNOWN_HEADER | invalid_argument / DUBBOX_UNKNOWN_HEADER | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | client_supplied_principal | permission_denied / DUBBOX_PRINCIPAL_CLIENT_SUPPLIED | permission_denied / DUBBOX_PRINCIPAL_CLIENT_SUPPLIED | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | schema_hash_mismatch | invalid_argument / DUBBOX_SCHEMA_MISMATCH | invalid_argument / DUBBOX_SCHEMA_MISMATCH | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | write_missing_idempotency_key | invalid_argument / DUBBOX_IDEMPOTENCY_KEY_REQUIRED | invalid_argument / DUBBOX_IDEMPOTENCY_KEY_REQUIRED | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | error_policy_denied | permission_denied / DUBBOX_POLICY_DENIED | permission_denied / DUBBOX_POLICY_DENIED | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | error_budget_exhausted | resource_exhausted / DUBBOX_BUDGET_EXHAUSTED | resource_exhausted / DUBBOX_BUDGET_EXHAUSTED | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | error_grpc_code_passthrough | unavailable / DUBBOX_SIMULATED | unavailable / DUBBOX_SIMULATED | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | server_stream_ok | ok (3 msgs) | ok (3 msgs) | PASS |
| grpc-go  <- connect-go(gRPC) | gRPC | bidi_chat_ok | ok (3 echoes) | ok | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | unary_get_ok | ok | ok | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | unary_create_idempotent | ok | ok | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | missing_deadline | invalid_argument / DUBBOX_DEADLINE_REQUIRED | invalid_argument / DUBBOX_DEADLINE_REQUIRED | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | expired_deadline | deadline_exceeded / DUBBOX_DEADLINE_EXPIRED | deadline_exceeded / DUBBOX_DEADLINE_EXPIRED | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | unknown_dubbox_header | invalid_argument / DUBBOX_UNKNOWN_HEADER | invalid_argument / DUBBOX_UNKNOWN_HEADER | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | client_supplied_principal | permission_denied / DUBBOX_PRINCIPAL_CLIENT_SUPPLIED | permission_denied / DUBBOX_PRINCIPAL_CLIENT_SUPPLIED | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | schema_hash_mismatch | invalid_argument / DUBBOX_SCHEMA_MISMATCH | invalid_argument / DUBBOX_SCHEMA_MISMATCH | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | write_missing_idempotency_key | invalid_argument / DUBBOX_IDEMPOTENCY_KEY_REQUIRED | invalid_argument / DUBBOX_IDEMPOTENCY_KEY_REQUIRED | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | error_policy_denied | permission_denied / DUBBOX_POLICY_DENIED | permission_denied / DUBBOX_POLICY_DENIED | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | error_budget_exhausted | resource_exhausted / DUBBOX_BUDGET_EXHAUSTED | resource_exhausted / DUBBOX_BUDGET_EXHAUSTED | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | error_grpc_code_passthrough | unavailable / DUBBOX_SIMULATED | unavailable / DUBBOX_SIMULATED | PASS |
| connect-go <- connect-go(gRPC-Web) | gRPC-Web | server_stream_ok | ok (3 msgs) | ok (3 msgs) | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | unary_get_ok | ok | ok | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | unary_create_idempotent | ok | ok | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | missing_deadline | invalid_argument / DUBBOX_DEADLINE_REQUIRED | invalid_argument / DUBBOX_DEADLINE_REQUIRED | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | expired_deadline | deadline_exceeded / DUBBOX_DEADLINE_EXPIRED | deadline_exceeded / DUBBOX_DEADLINE_EXPIRED | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | unknown_dubbox_header | invalid_argument / DUBBOX_UNKNOWN_HEADER | invalid_argument / DUBBOX_UNKNOWN_HEADER | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | client_supplied_principal | permission_denied / DUBBOX_PRINCIPAL_CLIENT_SUPPLIED | permission_denied / DUBBOX_PRINCIPAL_CLIENT_SUPPLIED | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | schema_hash_mismatch | invalid_argument / DUBBOX_SCHEMA_MISMATCH | invalid_argument / DUBBOX_SCHEMA_MISMATCH | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | write_missing_idempotency_key | invalid_argument / DUBBOX_IDEMPOTENCY_KEY_REQUIRED | invalid_argument / DUBBOX_IDEMPOTENCY_KEY_REQUIRED | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | error_policy_denied | permission_denied / DUBBOX_POLICY_DENIED | permission_denied / DUBBOX_POLICY_DENIED | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | error_budget_exhausted | resource_exhausted / DUBBOX_BUDGET_EXHAUSTED | resource_exhausted / DUBBOX_BUDGET_EXHAUSTED | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | error_grpc_code_passthrough | unavailable / DUBBOX_SIMULATED | unavailable / DUBBOX_SIMULATED | PASS |
| connect-go <- connect-go(Connect+JSON) | Connect(JSON) | server_stream_ok | ok (3 msgs) | ok (3 msgs) | PASS |
| connect-go <- connect-go(gRPC) | gRPC | unary_get_ok | ok | ok | PASS |
| connect-go <- connect-go(gRPC) | gRPC | unary_create_idempotent | ok | ok | PASS |
| connect-go <- connect-go(gRPC) | gRPC | missing_deadline | invalid_argument / DUBBOX_DEADLINE_REQUIRED | invalid_argument / DUBBOX_DEADLINE_REQUIRED | PASS |
| connect-go <- connect-go(gRPC) | gRPC | expired_deadline | deadline_exceeded / DUBBOX_DEADLINE_EXPIRED | deadline_exceeded / DUBBOX_DEADLINE_EXPIRED | PASS |
| connect-go <- connect-go(gRPC) | gRPC | unknown_dubbox_header | invalid_argument / DUBBOX_UNKNOWN_HEADER | invalid_argument / DUBBOX_UNKNOWN_HEADER | PASS |
| connect-go <- connect-go(gRPC) | gRPC | client_supplied_principal | permission_denied / DUBBOX_PRINCIPAL_CLIENT_SUPPLIED | permission_denied / DUBBOX_PRINCIPAL_CLIENT_SUPPLIED | PASS |
| connect-go <- connect-go(gRPC) | gRPC | schema_hash_mismatch | invalid_argument / DUBBOX_SCHEMA_MISMATCH | invalid_argument / DUBBOX_SCHEMA_MISMATCH | PASS |
| connect-go <- connect-go(gRPC) | gRPC | write_missing_idempotency_key | invalid_argument / DUBBOX_IDEMPOTENCY_KEY_REQUIRED | invalid_argument / DUBBOX_IDEMPOTENCY_KEY_REQUIRED | PASS |
| connect-go <- connect-go(gRPC) | gRPC | error_policy_denied | permission_denied / DUBBOX_POLICY_DENIED | permission_denied / DUBBOX_POLICY_DENIED | PASS |
| connect-go <- connect-go(gRPC) | gRPC | error_budget_exhausted | resource_exhausted / DUBBOX_BUDGET_EXHAUSTED | resource_exhausted / DUBBOX_BUDGET_EXHAUSTED | PASS |
| connect-go <- connect-go(gRPC) | gRPC | error_grpc_code_passthrough | unavailable / DUBBOX_SIMULATED | unavailable / DUBBOX_SIMULATED | PASS |
| connect-go <- connect-go(gRPC) | gRPC | server_stream_ok | ok (3 msgs) | ok (3 msgs) | PASS |
| connect-go <- connect-go(gRPC) | gRPC | bidi_chat_ok | ok (3 echoes) | ok | PASS |
