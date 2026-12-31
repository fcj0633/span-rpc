# DEMO-07 Nacos 注册发现与真实调用

依据 [Nacos 注册发现最小接入](../../03-design/15-Nacos直连扩展设计.md)，承接 [DEMO-06](DEMO-06-直连启动与有界关闭.md)。

- A01 使用真实 Nacos 查询服务端启动后登记的实例。
- A02 仅以服务接口创建消费者引用，完成一次真实 TCP RPC，并区分空查询和查询失败。
- A03 服务端关闭后用独立查询确认注销，同时核对角色关闭报告。
- A04 运行原有 Maven 测试和独立 JVM 直连示例，核对顺序复用、乱序匹配和关闭回归。

## 实施与验收记录

2027-01-01 完成局部验收。Windows 11、JDK 21.0.10、Maven 3.9.14。Nacos SDK 和真实服务端均为 3.3.2，服务端以启用认证的独立命名节点运行。官方 Docker 镜像拉取遇到连接中断，集成验证改用官方独立发行包。本机验证使用 HTTP 18848、gRPC 19848 和 RPC 19091。

| 验收项 | 实际结果 |
|---|---|
| A01 注册 | 提供者启动后，独立 SDK 客户端以非订阅查询读到 `GreetingService` 完整身份对应的 `127.0.0.1:19091` 实例 |
| A02 发现与调用 | 代理仅接收接口，无提供者地址。通过真实 TCP 调用返回 `Hello, Nacos!`。启动前实例为空时返回 `NO_AVAILABLE_INSTANCE`，认证拒绝返回 `DISCOVERY`，两种失败的 RPC 尝试数均为零 |
| A03 关闭与注销 | 服务端关闭报告完整，独立 SDK 查询确认原实例消失，原客户端再次调用报告 `NO_AVAILABLE_INSTANCE`，客户端关闭报告完整 |
| A04 直连回归 | `run-direct.ps1 -Rebuild -Operation sequence` 执行根工程 clean verify，186 项 core、11 项 examples 测试全部通过，无失败、错误或跳过。保留双进程直连、顺序复用、乱序响应、超时隔离及有界关闭。双进程顺序示例输出 42、19、`Hello, SpanRPC!` |

执行命令见 [README](../../../README.md#验证-nacos-注册调用与注销)，验证时传入 `NacosSmoke 18848 19091`。以 `mvn -pl span-rpc-core -am org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree "-Dincludes=com.alibaba.nacos:*"` 检查父工程和 core，无 Nacos 依赖。示例类路径出现 SLF4J 未配置实现的提示，未影响上述测试。

本切片覆盖单节点、单提供者的主动发现与注销。共享订阅缓存、集群故障恢复、多实例和连接池联动，以及 V1/D6 正式矩阵待各自阶段验证。

[D5-01 主路径复验](D5-01-双进程直连主路径验收.md#实施与验收记录)在完成直连主路径回归后，以本地官方 Nacos 发行包再次验证了注册、发现、真实调用以及关闭注销。
