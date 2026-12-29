# DEMO-01 双进程直连示例

2026-12-29，目标是用现有组件跑通一次真实的同步调用。对应 SVC-02/07、RPC-01～04/06、PRO-01～08、ERR-02、NFR-24/25，覆盖 ACC-02/03/04/26 的部分路径。依据 [D1-02](../../03-design/02-服务身份与方法模型.md)、[协议 §3～4](../../03-design/06I-RPC帧与路由协议设计.md)、[传输设计](../../03-design/07-Netty网络通信设计.md)和[本地网络验收](D2-NET-网络与协议实施任务组.md)。

## 实施范围与设计

仅在 `span-rpc-examples` 组装独立示例。限制为本机回环、一个公开的 `Calculator.divide(int, int)`、一条连接、一个请求和一个响应。提供者和消费者分别启动，通话结束后退出。无需注册中心。示例不提供通用代理、动态分派或生产生命周期 API。

1. 两端按同一接口建立本地目录和协议计划。消费者按声明方法取得真实签名，使用单次连接内唯一的请求号。提供者先验证服务身份、方法及参数，对匹配的声明显式调用本地计算器。除零时仅返回固定 BUSINESS 错误，已进入业务的证据为 ENTERED。
2. 两端复用默认 JSON、ProtocolAssembly、NioEndpoint 与 TxMailbox。每端共用一份显式字节额度。EventLoop 只交接完整帧和处理实际写入。主线程在有限期限内等待、解码和执行业务。消费者先匹配连接、响应方向和请求号，再按 VALUE 或 ERROR 恢复。
3. 完整帧由接收者用完归还。写入接管后由发送队列和 Netty 释放。提供者等待消费者收到响应并关闭连接，避免队列接管后立即停机丢失响应。失败或到期退出并清理端点，检查实际终止以及显式容量归还。

## 验收

- DEMO-A01 启动两个 Java 21 进程，经回环 TCP 传入两个整数，消费者得到提供者的计算结果，双方正常退出。
- DEMO-A02 除数为零时，消费者得到受控远端业务错误，无目标异常文本或堆栈。接收和发送的资源均能归还。
- DEMO-A03 在仓库根目录构建，记录命令及运行结果，现有测试可回归。

保留 [G1/G3 研究收口](D1.5-G1-G3-共享合同收敛验证任务.md#本轮研究收口)及 [G2 实际进入反例](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#17-d15-g2-生命周期与实际进入)的判定。生产实例预算、异常停机和业务开始竞争待对应任务解决。此示例不改变 D2-SER-05 准入，也不代表 M3、M4 或完整 ACC 通过。

## 实施与验收记录

2026-12-29，Windows 11、Oracle JDK 21.0.10、Maven 3.9.14。示例源码位于 [examples/direct](../../../span-rpc-examples/src/main/java/edu/swu/fcj/spanrpc/examples/direct)，两端共用现有 core 组件。示例模块显式声明已由父 POM 管理的 Netty transport 和测试用 JUnit Jupiter，未修改 core、注册中心模块或依赖版本。

示例限定每端一个 IO worker、一个连接槽、一个接收帧槽、一个写槽。帧上限 16 KiB，显式字节额度 128 KiB，覆盖连接、接收帧、编码载体和发送副本。消费者调用期限 5 秒，提供者启动后最多等待 60 秒接收请求。完整收帧后给本次处理和等待对端关闭共 5 秒。端点终止后检查写槽和显式字节归还。以上为示例参数，未推导生产实例的内存上限。

| 项目 | 实际操作与结果 |
|---|---|
| DEMO-A01 通过 | 分别启动 DirectProvider 和 DirectConsumer，提供者监听 `127.0.0.1:19090`，消费者输出 `84 / 2 = 42`，双方退出码均为 0。启动脚本传入 99、3 得到 33。独立 JVM 测试传入 -51、7 得到 -7。 |
| DEMO-A02 通过 | 输入 84、0，消费者输出 `RPC failed: REMOTE_BUSINESS` 并返回 1，提供者正常返回 0。[DirectRpcTest](../../../span-rpc-examples/src/test/java/edu/swu/fcj/spanrpc/examples/direct/DirectRpcTest.java) 核对 REMOTE 来源、一次尝试、已进入、无未知证据和无原始异常。 |
| DEMO-A03 通过 | [启动脚本](../../../span-rpc-examples/run-direct.ps1) 的 `-Rebuild` 执行根工程 clean verify、复制运行时依赖并发起真实调用。父工程及三个模块成功。核对 Surefire XML，core 177 项、examples 2 项，失败、错误、跳过均为 0。Nacos 适配模块仍有空 JAR 警告。 |

从仓库根目录按 [README](../../../README.md#运行双进程直连示例) 运行。首次只筛选 DirectRpcTest，core 因未选中任何测试停止。加入 BuildSmokeTest 后定向测试通过。此 Windows 环境直接运行 Java 时，默认临时目录下的 Selector 唤醒连接失败。脚本将 `jdk.net.unixdomain.tmpdir` 仅对本次构建和示例进程设为仓库根目录，再次启动成功。

未执行压力测试、异常退出回收或 Nacos 集成。连接复用时须重新验证请求号分配与并发响应关联。引入并发关闭时再验证真实业务开始和关闭的顺序。
