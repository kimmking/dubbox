/**
 * 主题 18 残余：服务发现端点解析（ZooKeeper / Nacos），把注册中心里的服务实例映射为内核
 * {@link dev.dubbox.core.gov.EndpointSet}（供 {@link dev.dubbox.core.gov.GovernedClient} 消费）。
 *
 * <p>两个实现均为可选 artifact（独立模块，不影响内核零第三方依赖纪律）：
 * <ul>
 *   <li>{@link dev.dubbox.discovery.ZooKeeperResolver}：Curator {@code PathChildrenCache} 监听
 *       {@code /dubbox/<service>/<instance>} 子节点（JSON 或 {@code host:port}），增删改实时热更新；</li>
 *   <li>{@link dev.dubbox.discovery.NacosResolver}：Nacos OpenAPI HTTP 轮询
 *       {@code /nacos/v1/ns/instance/list?serviceName=...}（零额外依赖，仅 JDK HttpClient），
 *       按 health/weight/enabled 映射 Endpoint。健康实例优先（不健康仍保留但 healthy=false）。</li>
 * </ul>
 */
package dev.dubbox.discovery;
