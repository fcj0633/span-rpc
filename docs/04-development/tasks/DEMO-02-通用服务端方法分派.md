# DEMO-02 通用服务端方法分派

2026-12-29，承接 [DEMO-01](DEMO-01-双进程直连示例.md)。依据 [10 服务端分派与执行设计](../../03-design/10-服务端分派与执行设计.md) 实施 SVC-01～04/07、RPC-02～06、ERR-02 在 ACC-01～04 的局部路径。

## 范围与验收

在 core 中复用已有可信接口绑定，实现同步服务端分派。示例负责装配多个服务，消费者仅按本地声明发出一次调用。保留原有命令行用法和双进程运行方式。无需新增依赖。

- A01 按完整身份及声明签名选择实现，区分同名跨服务方法、重载和继承。重复服务、未知服务或未暴露方法不得进入目标。
- A02 验证参数拒绝、正常值、null、void、目标异常和响应失败。保留请求号，错误码及执行证据匹配实际阶段。
- A03 双 JVM 验证原有除法和除零错误，新增另一方法和另一接口，保留启动脚本与正常退出检查。
- A04 Java 21 构建与既有回归通过。记录实际运行结果、限制与暂缓事项。

## 实施与验收记录

2026-12-29，Windows 11、Oracle JDK 21.0.10、Maven 3.9.14，A01～A04 局部验收通过。未修改 POM、依赖或线上帧格式。

[ServiceDispatcher](../../../span-rpc-core/src/main/java/edu/swu/fcj/spanrpc/server/ServiceDispatcher.java) 持有按服务身份组织的不可变定义和协议计划。[ProtocolAssembly](../../../span-rpc-core/src/main/java/edu/swu/fcj/spanrpc/protocol/ProtocolAssembly.java) 分离路由与参数恢复，保留原单服务入口。示例把计算器实现移到 CalculatorImpl，另装配 GreetingService。DirectPeer 只负责通信，DirectProvider 在主线程调用分派器。消费者共用按本地 Method 发送的单次调用逻辑。

| 项目 | 操作与实际结果 |
|---|---|
| A01 | [ServiceDispatcherTest](../../../span-rpc-core/src/test/java/edu/swu/fcj/spanrpc/server/ServiceDispatcherTest.java) 验证同名跨服务调用、继承、两个重载接收相同 null 时仍按声明区分。重复身份被拒。错误分组、额外方法、default 和 Object 方法搭配非法正文仍优先得到对应路由错误，业务进入次数为零。 |
| A02 | 非法正文及到期请求未调用目标。引用 null 返回 VALUE，void 返回空 VOID，结果超限返回 RESPONSE_FAILURE。目标抛出的 IllegalArgumentException 映射为 BUSINESS，Error 原样传播。响应保留请求号，帧及编码容量均归还。 |
| A03 | [DirectRpcTest](../../../span-rpc-examples/src/test/java/edu/swu/fcj/spanrpc/examples/direct/DirectRpcTest.java) 的四次独立提供者进程验证除法、除零、加法和中文问候。按 [README](../../../README.md#运行双进程直连示例) 实跑脚本，默认结果 42，自定义除法结果 33，加法结果 19，字符串为 `Hello, SpanRPC!`。除零返回 REMOTE_BUSINESS，客户端退出码 1，提供者正常退出。 |
| A04 | 先定向运行 ProtocolTest、ServiceDefinitionTest、DirectRpcTest 和 ServiceDispatcherTest。再执行 `.\span-rpc-examples\run-direct.ps1 -Rebuild`，完成 clean verify、复制运行时依赖和一次真实调用。父工程与三个子模块成功，Surefire XML 显示 core 182 项、examples 4 项，失败、错误、跳过均为 0。 |

已停止 worker 的注册拒绝日志来自 NioEndpointTest 的既有异常用例，Nacos 适配模块仍有空 JAR 警告。每次只处理一个请求。未实施通用客户端代理、连接复用、运行中服务更新、并发启停及 Nacos 集成，未开展压力测试。涉及生产接纳和关闭顺序的工作留给对应共享合同验证。
