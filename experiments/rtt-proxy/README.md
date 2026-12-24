# rtt-proxy：用户态 RTT 注入 + 主题 4 驱动

- `DelayProxy.java`：零依赖 TCP 延迟代理（单程 = RTT/2，每方向有序队列 + 流水线，不用 root / tc）。
  用法：`java DelayProxy.java <listenPort> <targetHost> <targetPort> <rttMs>`，就绪打印 `READY delay-proxy ...`。
- `run-topic4.sh [A|B|all]`：A = RTT≈0 同 TLS 公平对照（Dubbox mTLS / Dubbo 3.3 TLS / 明文 × 64 B、256 KiB，3 轮）；
  B = RTT 0.1 / 1 / 10 ms 扫描（1 轮）。结果写 `p4-results/p4.1-local-tls-rtt-*.txt`。
- 前置：`mvn -DskipTests compile`；`experiments/e6-dubbo-perf` 以 `-Ddubbo.version=3.3.8` 编译并生成 `target/e6cp.txt`；
  `experiments/e6-dubbo-perf/gen_certs.sh` 生成含本机 LAN IP SAN 的证书（Dubbo Triple TLS 客户端按 LAN IP 校验主机名）。
- 结果与分析见 `p4-results/P4-RESULTS.md` §1。
