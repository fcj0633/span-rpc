# Netty 组帧、发送接管与资源归属专项实验

**V3 / G1 / G3 · 2026-12-24 · 隔离候选验证。** 输入 [a86d498](https://github.com/fcj0633/span-rpc/commit/a86d49846e1f61cd0d9fb3b8453c0ebaf5d72624)，Windows 11 / Oracle JDK 21.0.10 / Maven 3.9.14，Netty 4.2.22.Final，Jackson Core 2.21.10。关联 [06I 协议](../../../../03-design/06I-RPC帧与路由协议设计.md)、[07 网络](../../../../03-design/07-Netty网络通信设计.md)、[D2-NET 任务](../../../../04-development/tasks/D2-NET-网络与协议实施任务组.md)。生产代码及生产 POM 未修改。

## 1. 实验目的、文件与复现

问题：如何在 TCP 拆拼包时尽早验证长度，以实际 backing 容量接纳；首字节期限能否防止零星字节永久保留；NIO direct 写、取消、失败、关闭时何时真实释放；截止与真实队列接管是否可使用同一短边界；普通任务满载是否影响必要控制。

| 文件 | 作用 |
|---|---|
| pom.xml | 独立 Maven 实验，Netty BOM固定4.2.22，读取真实 core 源码 |
| run.ps1 | 任意工作目录运行13项测试及依赖树 |
| src/test/java/.../WireProbe.java | 24B候选头、路由语义夹具、显式组帧、实际容量账本 |
| src/test/java/.../FrameProbeTest.java | F1～F6，EmbeddedChannel 及真实 CodecAssembly |
| src/test/java/.../TransferProbeTest.java | F7、G1-1～4、G3-1～2，真实 NIO loopback、direct buffer 和共享边界夹具 |

```powershell
& docs/05-testing/experiments/transport/netty-framing-and-ownership/run.ps1
```

等价执行独立 POM 的 clean test dependency:tree；Windows 如 Selector 的 Unix domain socket 默认临时目录异常，脚本传入仅该 JVM 有效的 jdk.net.unixdomain.tmpdir 指向根 target/v3-sockets；可显式传 -SocketTempDir <现有短绝对路径>。首次测试出现4个真实 NIO 测试构造 EventLoop 失败，错误为 Unable to establish loopback connection / UnixDomainSockets.connect0 Invalid argument。使用最小 JDK Selector.open（无 Netty）复现；指定工作区短绝对目录后成功，改用 WindowsSelectorProvider、preferIPv4Stack、默认 C 盘临时目录均未解决。实验脚本使用工作区短路径后全量通过，未改系统设置。故障原因的更底层 OS 细节未证，实际部署需确认运行环境可正常打开 Selector。

依赖树证实 netty-transport、netty-common、netty-resolver、netty-buffer、netty-codec-base 全为4.2.22.Final；codec-base 用于 LFBFD 对照。JDK21 编译，Netty 4.2 新 MultiThreadIoEventLoopGroup/NioIoHandler 实际运行。观察到实验编译有 deprecated API 提示，生产实施时按 4.2 固定 API 收敛。没有引入 Netty 至生产模块。

## 2. F 组：帧、路由、组帧

| 编号 | 前置与操作 | 预期及实际证据 |
|---|---|---|
| F1 | 28 B帧27个分割点；一次输入两完整帧+第三帧7 B | 均只在完整后输出；合并两帧同时持有峰56 B，最终0 |
| F2 | M=1024，精确合法声明、容量1023拒绝，负值/组合溢出/超 M/非法 magic、version、kind、ID | 精确通过，非法头0次大额申请；错误状态/未知编码/VOID带体能安全框定并判非法分支 |
| F3 | fake NanoClock 首字节起算10ms；9ms追加少量，精确到期再收；EmbeddedEventLoop 静默timer、连接关闭 | 不刷新期限、恰好截止关闭且0容量；正常 idle 不触发 |
| F4 | 真实 ServiceIdentity/MethodSignature、Unicode、数组、0/255槽及256拒绝、65536字节单名拒绝、非法UTF8、截断/尾随；真实 CodecAssembly 请求/ERROR | 真实样例路由103 B，B按1024-H-R设置；实际业务段 offset 恢复中文参数，固定 SERVER_BUSY 映射 NOT_EXECUTED；SealedBody 与 exact direct frame 并存账目峰1031 B，释放后0 |
| F5 | stock LFBFD，8192 B父 backing 内4B长度+1B消息 | 输出 slice.capacity=1，父 refCnt>0，slice.release 后父 refCnt=0；证明按有效段计费会低估 |
| F6 | M=1 MiB，8192 B分片接收整帧；连续400个帧的定时取消 | 峰1048576 B，全部释放；EmbeddedChannel.runScheduledPendingTasks 返回-1，无剩余有效定时工作 |
| F7 | 真正 TCP，500ms局部期限，发完整头但声明100B不发体 | 自动关闭，精确124 B frame backing 最终归零 |

F4 的路由编码、测试输出复制为局部夹具。生产路由增长/预检、工作槽、帧体交接责任及连接接纳须按设计实现。F1～F7 账本计实际帧数组及指定 direct/Sink 重叠，不含测试数据数组、固定头/读缓冲与 JVM/OS 总内存；生产需用连接读包络与实例统一账本补齐。M=16 MiB 上限未实测，需 NET01/02 验收。定时样本使用解码循环首消费；生产批入口样本与新旧 timer 竞争另补。

## 3. G1/G3 组：真实接管、慢写及资源

| 编号 | 前置与操作 | 实际证据及范围 |
|---|---|---|
| G1-1 | 真实64 B direct ByteBuf；单 monitor 固定槽；最后采样后插入屏障，时钟恰好到期，另一线程试图提交终态 | 观察者被隔离，已接受 queue 与提交事实可见，逻辑终态仍占64 B至实际 release；到期/终态先确定拒绝且原owner归还。监视器夹具支撑候选论证，非生产多锁证明 |
| G1-2 | 固定1槽填满，第二个拒绝；无效连接拒绝；实际已停止的 Netty EventLoop.execute | 真实 RejectedExecutionException，摘取已接纳缓存并释放，提交事实保持，账目0 |
| G1-3 | 两条真实 NIO 回环连接，同一数值ID=1，在发送前登记本地等待映射；固定8192读分配 | 各2个关联与真实响应独立；私有不可取消 Promise listener 观察 direct refCnt=0 后归还，容量0。回环 echo 为传输夹具，无真实终态协调 |
| G1-4 | EventLoop 暂停，4个已接纳32B direct frame，合并一次真实 wake；关闭后发送失败 | 一次唤醒 drain 全部；关闭 Channel 的真实失败回调 refCnt=0，容量归零。仅验证单生产者批次，竞争清除标志/多生产者及 shutdown 后尚未执行待证 |
| G3-1 | 真实 NIO 写入未 flush 的16B buffer；cancel(false) | Promise done=true 时 refCnt=1，flush 后才0；逻辑完成不能作容量释放证据 |
| G3-2 | 对端 AUTO_READ=false，SO_SNDBUF/RCVBUF=4096，8份1MiB direct；普通线程及容量1队列填满 | 8/8写尚未完成，高水位触发不可写，峰8388608 B，控制 EventLoop 任务仍推进，真实 close 后8份释放、容量0。8MiB是本次写容量夹具，非生产默认值或内存峰值 |

真实写出使用 exact unpooled direct byte buffer、固定受信 pipeline、私有 setUncancellable Promise；其引用为唯一引用。正常/关闭失败路径观察 refCnt=0，迟到逻辑结束不能提前释放。未验证任意自定义 handler retain/吞消息、池化 backing、未注册 child 关闭、socket 接管资格与完整角色竞争。慢写实验只说明该回环负载下控制进展及实际释放，不提供性能 SLA。

## 4. 最终运行结果与限制

```text
F1 split points=27, coalesced two + partial third; peak=56
F2 exact M=1024, one-less capacity/overlong/negative/overflow rejected before allocation
F3 first-byte deadline exact; drip no refresh; silent timer + channel close release; idle exempt
F4 route=103 bytes, actual codec offset and error roundtrip; overlap peak=1031
F5 stock decoder 1-byte retained slice keeps 8192-byte parent alive until release
F6 full 1 MiB in 8192-byte reads, 400 cancelled timers, no pending deadline
F7 real TCP partial header advertises 100 body bytes, silent peer closed by 500 ms test deadline, 124-byte array returned
G1-1 real direct buffer handoff, barrier after sample, terminal blocked, pre-cutoff commit retained; expired/terminal rejected
G1-2 mailbox full/invalid rejection retained old owner; real Netty rejected wakeup drains accepted responsibility
G1-3 actual NIO loopback 2 channels, same ID isolated, registration precedes send, promise listener refCnt=0
G1-4 4 accepted direct buffers, single real wakeup, closed channel write failure refCnt=0
G3-1 NIO unflushed cancelled promise done with refCnt=1, actual flush refCnt=0
G3-2 slow peer pending=8/8, peak=8388608, worker queue full, control progressed, close released all
Tests run: 13, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

候选局部证据支持明确的24 B帧、固定头与 exact frame、unpooled direct output、有界真实 mailbox 及合并 wake。G1 生产多边界、G3 Netty内部队列/定时/accept/关闭残余的整体有界性、G2真实业务开始、V4/V5及完整 ACC/PERF 仍按原门槛。没有性能基准、Linux实网或生产角色集成数据。所有实验码均独立于生产运行。
