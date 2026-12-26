# Netty 组帧、发送接管与资源归属专项实验

**V3 / G1 / G3 · 2026-12-24 · 隔离候选验证。** 输入 [a86d498](https://github.com/fcj0633/span-rpc/commit/a86d49846e1f61cd0d9fb3b8453c0ebaf5d72624)，Windows 11 / Oracle JDK 21.0.10 / Maven 3.9.14，Netty 4.2.22.Final，Jackson Core 2.21.10。关联 [06I 协议](../../../../03-design/06I-RPC帧与路由协议设计.md)、[07 网络](../../../../03-design/07-Netty网络通信设计.md)、[D2-NET 任务](../../../../04-development/tasks/D2-NET-网络与协议实施任务组.md)。生产代码及生产 POM 未修改。

## 1. 实验目的、文件与复现

问题：如何在 TCP 拆拼包时尽早验证长度，以实际 backing 容量接纳；首字节期限能否防止零星字节永久保留；NIO direct 写、取消、失败、关闭时何时真实释放；截止与真实队列接管是否可使用同一短边界；普通任务满载是否影响必要控制。

| 文件 | 作用 |
|---|---|
| pom.xml | 独立 Maven 实验，Netty BOM固定4.2.22，读取真实 core 源码 |
| run.ps1 | 任意工作目录运行本目录全部测试及依赖树 |
| src/test/java/.../WireProbe.java | 24B候选头、路由语义夹具、显式组帧、实际容量账本 |
| src/test/java/.../FrameProbeTest.java | F1～F6，EmbeddedChannel 及真实 CodecAssembly |
| src/test/java/.../TransferProbeTest.java | F7、G1-1～4、G3-1～2，真实 NIO loopback、direct buffer 和共享边界夹具 |
| src/test/java/.../RoleContractProbeTest.java | NET03 后补证，复用生产生命周期、NIO、协议和写队列；角色协调和账本为实验夹具 |
| src/test/java/.../InstanceCapacityProbeTest.java | 实际 NIO 主队列与 tail 替换为可计量的有限队列，只读观察定时堆，并核算真实恢复工作和交付责任 |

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

## 5. NET03 后角色共享合同补证

2026-12-24，基线 [8740ce4](https://github.com/fcj0633/span-rpc/commit/8740ce46c0f8663fcdef627106e17ddd5a33500a)。依据 [08 §2、§3、§4](../../../../02-architecture/08-跨模块关键合同与验证门槛.md)、[07 §5～6](../../../../03-design/07-Netty网络通信设计.md)、CON-02/04/05/08、TIME-02/03、CH-03/05/06、LIFE-03/04、RES-01～04 和 ACC-07/08/17～20/24 的适用判据。Windows 11、Oracle JDK 21.0.10、Maven 3.9.14、Netty 4.2.22.Final。角色夹具使用受控时钟、固定 TCP 端点和真实生产组件，生命周期门闩、调用锁、地址槽、mailbox 按此顺序进入。等待表以连接代际及 ID 关联，接收走生产组帧；简单 void 响应在夹具内恢复后参与终态竞争。

| 验证项 | 操作与实测证据 |
|---|---|
| G1 截止采样与关闭 | 在最终单调时钟采样后暂停发送者，推进到截止并让关闭线程等待生命周期门闩。恢复后接管成功，关闭随后进入；调用判 TIMEOUT、执行证据 UNKNOWN，真实 TCP 收到一帧，物理归还和已有终态独立。关闭、中断事件或到期在接管前生效时原准备者继续持有责任，释放后归还。 |
| G1 等待登记与恢复 | 真实 TCP 返回响应，按连接与 ID 匹配。恢复前切换截止或关闭，分别得到 TIMEOUT 或 CLOSING。及时恢复可提交 SUCCESS，重复或迟到反馈保持既定终态。中断案例注入本地终止事件，真实同步 API 的中断交付仍需验证。 |
| G1 代际与退役 | 两条实际 TCP 连接使用同一 ID；旧连接退役后拒绝新登记，已登记存量仍可发送。旧响应只能完成旧调用，旧连接物理关闭及迟到失效处理不会清除新代际，其余旧尝试按未发送结束。 |
| G1 物理关闭取序 | 在最终时钟采样处暂停，先等待 Netty 的 closeFuture 完成且通道已 inactive，然后放开发送者。mailbox 仍返回 ACCEPTED；旧 socket 对端收到 EOF，队列释放帧、容量归零。此反例限定了角色失效发布和物理状态检测之间的证明边界。 |
| G3 锁外唤醒与停机 | TCP 通道可写且 EventLoop 能执行控制屏障时，省略 requestDrain 会保留已接管责任，补发唤醒才完成写入。普通执行器饱和、EventLoop 暂停时，32 次请求只新增 1 项待处理唤醒；唤醒已入队后启动真实停机。关闭期限到达时记录 3 份本地责任（连接、发送、已交接帧），恢复 EventLoop 后只余已交接帧，真实消费结束后归零；关闭报告保留原快照。 |
| G3 Netty 队列口径 | 在固定 Netty 上实测 `pendingTasks()` 对 tail 任务增量为 1，注册在定时堆中且尚未到期的任务增量为 0。该方法可以用于局部观测，容量推导须分别覆盖主队列、tail、定时和取消后实际待移除的状态。 |
| G3 组合字节容量 | 两连接读取包络共 16,432 B，完整及部分帧各 30 B。共享账本上限 20,618 B 时成功覆盖实际编码体和 direct 目标重叠，峰值 20,618 B；少 1 B 时拒绝，峰值 20,588 B。后续归还一个入站帧使写准备恢复。端点关闭后只剩 30 B 已交接帧，持有者释放后归零。 |

### 5.1 准入判断与后续验证

- G1 可保留短锁序和真实 mailbox 接管候选。角色失效以受协调的逻辑发布参与裁决；观测到物理关闭至发布之间存在窗口，单次 `Channel.isActive()` 检查无法消除它。下一次验证应将真实失效发现、等待登记摘取、角色关闭和终态接入同一协调边界，并在发现先于采样、发现等待采样、关闭先于恢复等顺序下检查。优先比较同一连接协调边界内封闭 mailbox 接纳的方案；涉及修改失效判定语义时按原评审流程确认。
- G3 显式字节预算的组合和恢复已取证。建议由角色的提交路径在退出共同边界后的 `finally` 负责投递已接受唤醒，再检验生产角色关闭能接管未投递责任。仍需为连接注册、完成监听、组帧/连接/调用定时及关闭清理逐项建立实际待处理来源与上界；同时用真实工作、值槽、恢复和交付责任覆盖关闭残余。测试账本、合成关闭期限与单机 TCP 的数字只适用于本轮输入。
- D2-SER-05 仍阻塞。角色事件的完整布线和定时/控制/执行槽的实例组合上界是当前准入缺口。G2 业务实际进入、跨进程 M3、完整 ACC/PERF、生产默认容量和性能数据分别按各自阶段验证。

使用本目录 `run.ps1` 复现，共 22 项通过（9 项新增、13 项回归）。另连续三次单独运行 `RoleContractProbeTest`，每次 9 项通过。主工程 `mvn -B -ntp clean verify` 在 Java 21 下使用同类短 socket 目录，177 项通过。物理关闭案例的首轮脚本曾卡在夹具读取同一受锁帧结果，移除该观察后通过，关闭时点通过独立的 Netty closeFuture 断言。生产源码及生产依赖无变更。

## 6. 失效发布和实例容量验证原型

2026-12-24，基线 [99cf820](https://github.com/fcj0633/span-rpc/commit/99cf820808a27f6fc6785fc1b0c5095b6b2cc32d)。依据 [08 §2～4](../../../../02-architecture/08-跨模块关键合同与验证门槛.md)、[07 §5～6](../../../../03-design/07-Netty网络通信设计.md)、[06G 序列化资源保护](../../../../03-design/06G-序列化资源保护与替换机制设计.md)、CON-02/04/05/08、CH-05/06、TIME-02/03、LIFE-03/04、RES-01～04 和 ACC-07/08/17～20/24 的适用判据。Windows 11、Oracle JDK 21.0.10、Maven 3.9.14、Netty 4.2.22.Final。同进程使用真实 TCP 和生产组件，角色协调、队列尺寸、槽位及锁内暂停均由隔离原型控制。

### 6.1 G1 真实失效发布与终态

实际 `channelInactive` 触发失效发布。在生命周期读门闩与地址槽边界内标记失效、按代际撤下当前连接，一次摘取该代际的等待表。在释放这两个边界后逐个处理摘取责任；每项终态在生命周期、调用、地址槽的同一锁序内重验截止和关闭。已交给恢复者的完整响应使用原尝试身份和原期限，领取和摘取由同一地址槽裁决。

| 场景 | 实测结果 |
|---|---|
| 物理关闭早于最终采样后的接管 | Netty closeFuture 先完成，真实失效发布仍等待接管边界。接管结果为 ACCEPTED，对端读到 EOF；随后 channelInactive 摘取 1 个等待项，终态 DISCONNECTED、执行证据 UNKNOWN，物理归还为零。 |
| 失效摘取与关闭、超时 | 在一项成功终态和一项未发送存量下，真实 EOF 原子摘取剩余 1 项，等待表立即为零。暂停逐项终态期间，新绑定和发送被拒，关闭线程能取得写门闩；到期后未发送存量终态为 TIMEOUT、证据 NOT_EXECUTED，既有 SUCCESS 保留。 |
| 完整响应先取得恢复责任 | 对端返回的完整帧先匹配并领取，再发生真实 EOF。摘取等待表以后仍可按原预算恢复并提交 SUCCESS；恢复期间的截止或关闭先成立时分别为 TIMEOUT、CLOSING。失效后不能再次领取。 |
| 同 ID 的新旧代际 | 旧连接的真实 channelInactive 只摘取旧等待表；新代际在同一地址和 ID 上仍可收发并成功结束。已退役但仍有效的旧存量可继续，旧失效后拒绝旧准备帧。 |

### 6.2 G3 实际队列、恢复和关闭存量

实验通过 Netty 的受保护构造入口提供实际使用的 4 项主队列和 2 项 tail 队列。定时堆只在 EventLoop、暂停闩锁或终止边界读取，以区分逻辑取消与物理移除。对外配置与生产实现不依赖这个观察入口。公开构造入口及定时任务转移路径见 [SingleThreadIoEventLoop 源码](https://netty.io/4.2/xref/io/netty/channel/SingleThreadIoEventLoop.html) 与 [AbstractScheduledEventExecutor 源码](https://netty.io/4.2/xref/io/netty/util/concurrent/AbstractScheduledEventExecutor.html)。

| 资源 | 注入与实测 |
|---|---|
| Netty 主队列 | 暂停 EventLoop 时起点为 0。16 次 mailbox 申请合并成 1 个唤醒，另一次实际连接注册加 1 项，跨线程定时取消的移除指令再加 1 项，总计 3 项。 |
| Netty tail | 独立注入 1 项时主队列不变；满载对照将 tail 填至 2 项，再投递被拒。 |
| Netty 定时堆 | 实际部分帧定时 1 项、原型调用截止 1 项。跨线程将调用定时取消后，Future 已取消而堆仍有 2 项；EventLoop 执行移除后只剩 1 项。停机后主队列、tail、定时堆分别为 0，写槽及显式字节也归零。 |
| 关闭控制 | 主队列 4 项、tail 2 项时，真实 Channel.close 的 Future 以 RejectedExecutionException 结束，连接及 8,216 B 仍实际持有。主队列只允许 3 项普通任务的对照里，同一关闭请求进入第 4 项，执行后容量归零。这个对照覆盖一个已知控制来源，完整角色仍需逐来源限定。 |
| 工作、值、交付槽 | 原型入队前组合占用，实验上限依次为 2/3/3。实际恢复线程、队列和已交付前结果分别持有对应槽，并各自从实物或真正状态转换观察归还。满载拒绝与单独耗尽值槽、交付槽均不留部分占用。 |
| 关闭期间的物理残余 | 停止新接纳、关闭端点并移除未启动工作后，统计为工作/值/交付 1/2/2，运行中工作仍有 33 B 帧。已恢复结果仍可从独立交付位置取出；该结果交付后为 1/1/1，真实工作退出后槽与字节均归零，原关闭快照保留。 |

### 6.3 准入结论

原型支持继续采用连接失效边界内整表摘取、边界外裁决每项终态，以及恢复责任在断连前明确交接的方式。生产角色仍需把等待字节、已领取但未恢复的调用、恢复错误及截止任务纳入同一存量；实验直接在 EventLoop 上逐项处理摘取结果，尚未验证生产容量下的必要控制分批进展及实际中断交付。

G3 已取得若干可复现的增量和残余。本轮未覆盖所有建连超时、服务端 accept 与 worker 注册组合、Netty 内部通知/重排、所有定时取消来源以及真实配置下的最大量。单例 String 恢复只证明工作、值、交付责任的实际迁移，生产实例的 `S_library`、`R_values`、目录保有上限及关闭残余仍需联合取证。当前 D2-SER-05 保持阻塞，下一轮应将已证队列来源与未证来源汇成角色容量表，在同一次饱和和故障注入中核对保留控制额度、已领取恢复责任和关闭进展。G2、双进程 M3、完整 ACC/PERF 保持原阶段安排。

按 §1 复现，共 28 项隔离测试通过。单独复验两个角色和容量类，连续三次各 15 项通过。主工程 Java 21 `mvn -B -ntp clean verify` 使用工作区短 socket 目录，177 项通过。首次编译将可能抛出 CodecFailure 的任务修正为 Callable；首轮运行中注册 Promise 使用 ImmediateEventExecutor，直接等待触发 Netty 检查，改为有界观察完成状态后复验通过。生产源码及生产依赖无变更。

## 7. 角色容量表与联合故障验证

2026-12-24，基线 [17e4d24](https://github.com/fcj0633/span-rpc/commit/17e4d24258d2300bba2c9008b7695642cc80436d)。适用依据为 [概要设计 08 §2～4](../../../../02-architecture/08-跨模块关键合同与验证门槛.md)、[网络设计 §5～6](../../../../03-design/07-Netty网络通信设计.md)、[序列化资源设计 §3、§6～7](../../../../03-design/06G-序列化资源保护与替换机制设计.md)、[D2-SER-05 准入](../../../../04-development/tasks/D2-SER-序列化实施任务组.md#6-d2-ser-05-协议和实例资源集成)。对应 CON-02/04/05/08、CH-05/06、TIME-02/03、LIFE-03/04、RES-01～04 和 ACC-07/08/17～20/24 的局部判据。

### 7.1 角色容量表

表中数字是当前隔离夹具或已执行对照的观测口径。生产配置及每个 EventLoop 的最坏并发来源须按覆盖范围继续取证。线程数和单次运行峰值只用于描述实验条件。

| 来源及槽位 | 占用与归还边界 | 已证容量或行为 | 剩余验证 |
|---|---|---|---|
| 生命周期、调用终态、连接失效 | 角色封闭新接纳；同代次按地址槽摘取等待登记；逐项裁决在原期限内进行 | 真实 channelInactive 摘取、旧代次隔离、截止/关闭竞争，见 §6.1。联合实验两项已领取响应在关闭先确定后保留 CLOSING | 真实角色入口和同步中断接线；有界等待登记及大批失效存量的分批处理和必要通知 |
| 连接总量与注册 | 物理接纳前占用连接槽和 8,216 B；注册失败或真正关闭后归还 | NET02 服务端 worker 注册前接纳已验证。联合实验共 2 个连接槽，暂停时新增 1 项实际客户端注册任务 | 同一角色所有实例竞争时的注册/撤销、迟到成功、服务端 accept 与关闭组合上限 |
| Netty 主队列普通来源 | 唤醒合并、实际注册、跨线程定时移除进入主队列；执行时摘取，真实资源另按所有者释放 | 联合实验 3 项分别来自上列三项来源，占满普通测试额度 | 逐项核对 Netty 内部通知、重排、连接操作、其他跨线程回调的最大待处理数与线程归属 |
| Netty 主队列必要控制 | 关闭、必要完成与清理各有明确接纳路径；同角色关闭由唯一所有者协调 | 前轮满 4 项时 Channel.close 被拒。联合实验普通额度 3，关闭进入第 4 项，随后额外主队列投递被拒 | 多种必要控制同时发生时的预留上界；验证来源限流或独立控制路径，避免共用 1 槽导致丢失 |
| Netty tail | 归属具体任务来源，物理摘取才归还排队占用 | 独立 2 项注入达该测试上限，再投递被拒，两个已接纳任务执行完成 | 核对生产真正使用 tail 的内部工作及进展；该对照的 2 项由夹具注入 |
| 定时堆、取消与主队列重叠 | 组帧、调用、连接和关闭定时按实际持有；取消标志与物理移除单独计数 | 部分帧 1 项、原型调用截止 1 项。取消已经发生，主队列持有移除指令且堆内仍占 2 项；停机后均归零 | 实际角色调用及连接定时的最坏并发、取消与移除路径、重复更新或重新调度的上界 |
| 入站帧、写槽、显式字节 | 完整/部分帧、源与 direct 写、连接包络按实际 backing 计。占有者归还后恢复容量 | 联合快照 16,600 B；两个完整响应、一个部分帧包络、一个实际待写帧及两个连接占用。停机后仅持有 43 B 完整响应 | 在服务端回包、拒绝及迟到资源路径上核对同一实例账本，保持实际容量归还证据 |
| 已领取响应与工作槽 | 匹配身份和有界领取后，排队、运行及关闭后的迟到使用持续占槽；实际任务离开才归还 | 工作峰值 2（一正在 DTO setter 内、一排队）；关闭后排队可摘除，运行者及 43 B 真实帧仍持有。注入 ACCESS 后保留原 CLOSING 并最终归还 | 跨角色恢复失败、丢弃和同步交付接线；证明同时到来的必要结果不消耗无保障的普通队列余量 |
| 值与必要交付槽 | 领取前预留可能的值与必要交付责任；只按实际处置归还，已交调用方后的持有不再计在角色内 | 峰值分别为 3 与 3，关闭快照分别为 2 与 2。已经恢复的结果继续可取，迟到的恢复异常不改终态。预留槽包含尚无完整结果的责任 | 结合结构限额、生产对象布局与各恢复分支验证 `R_values`、工作内部 `S_library` 的保守包络 |
| 可信目录与准备/借用 | 准备前占用目录许可，目录退役只封闭新借用，最后借用结束后清除真实计划引用 | 2 个真实准备目录共 3 个方法槽；第三个在准备前拒绝。关闭时保留 1 个目录、2 个方法槽和 1 个实际借用，退出后均归零 | 不同目录方法与形状规模如何消耗实例保有预算，准备暂存、布局、绑定及目录代次的组合上限 |
| Codec 组件和关闭报告 | 已在途编解码与组件关系分别追踪；汇总以唯一所有者计量，避免把同一使用叠加 | 快照显示组件关系及活动使用合计 2；关闭报告中该活动使用与运行中的恢复去重，共 4 份本地责任。后续归零保留原报告 | 完整客户端/提供者分支、组件关闭异常及极端期限下真实联合残余、控制依赖停机顺序 |

### 7.2 单次饱和和故障注入

测试入口是 `InstanceCapacityProbeTest.saturatedRoleKeepsClaimedResponseAndDirectoryUntilFaultedRecoveryActuallyExits`。Windows 11、Oracle JDK 21.0.10、Maven 3.9.14、Netty 4.2.22.Final。同一真实 NIO EventLoop 上先用实际 JSON 编解码取得一个可交付结果，再领取两个带可信目录的真实响应。一个恢复任务阻塞在生产 JSON Codec 调用的 DTO setter 内，另一个留在已满的工作队列。两个可信目录和工作、值、交付槽此时全部达到实验限额。

并发保留部分帧定时和原型调用截止，暂停 EventLoop 后加入合并唤醒、实际连接注册、跨线程取消和 tail 注入。物理关闭占据最后一个主队列槽，队列快照为 **主队列 4 / tail 2 / 定时 2**。当时显式字节为 **16,600 B**。解除暂停后执行真实关闭、清空三个队列并归还传输槽；取消仍未执行的恢复工作，保留已经开始恢复的责任。受控关闭期限到达时观测如下。

| 观察 | 饱和时 | 关闭快照 | 真正清理后 |
|---|---:|---:|---:|
| 工作 / 值 / 交付槽 | 2 / 3 / 3 | 1 / 2 / 2 | 0 / 0 / 0 |
| 目录 / 方法槽 / 目录借用 | 2 / 3 / 2 | 1 / 2 / 1 | 0 / 0 / 0 |
| 显式帧及连接字节 | 16,600 B | 43 B | 0 B |
| 关闭报告中的本地责任 | — | 4 | 原报告仍为 4 |

两个领取均先确定 CLOSING。将 DTO setter 从暂停切换为抛错后，生产 JSON Codec 返回 ACCESS，迟到异常无法改写调用终态。已取出的待交付值先归还自身槽，再由实际恢复者归还帧、目录借用和组件使用。关闭报告的 4 份本地责任分别为运行中的恢复、已恢复待交付结果、已退休目录、待关闭组件。角色测试以逻辑时钟固定报告时点，未将真实墙钟停止时长当作性能数据。

### 7.3 D2-SER-05 重新评估

本次证明了夹具中一类关闭在三类普通主队列来源、tail/定时饱和、恢复与目录同时持有的条件下可以推进，且关闭报告能够如实保留并去重。原型中额外连接的注册用于占据真实注册入口，能够完成并随后实际关闭；生产角色还须验证关闭封闭新资格、撤销旧资格与迟到注册结果的发布顺序。

**准入仍未满足。** 单份关闭控制额度尚无所有生产来源同时存在时的上界证明，另需将真实角色的工作和恢复值规模、目录及准备暂存上限合成一个实例包络。下一轮可优先把主队列的必要来源接纳或隔离落实为可观测原型，覆盖服务端注册、多个连接关闭、定时失效与结果交付同到，再把实例目录布局和工作/恢复值包络代入。G2、M3 和完整 ACC/PERF 保持原阶段安排。

按 §1 复现，共 29 项隔离测试通过，新增联合用例连续三次单独复验通过。主工程 Java 21 `mvn -B -ntp clean verify` 使用工作区短 socket 目录，177 项通过。生产源码及生产依赖无变更。

## 8. 每个 EventLoop 的控制额度与边界容量

2026-12-26，基线 [39d1eb2](https://github.com/fcj0633/span-rpc/commit/39d1eb2bb0ab5a37e3faac76e054d9b1eefd9903)。依据 [08 §2～4](../../../../02-architecture/08-跨模块关键合同与验证门槛.md)、[07 §5～6](../../../../03-design/07-Netty网络通信设计.md)、[06G §6.3](../../../../03-design/06G-序列化资源保护与替换机制设计.md) 与 [D2-SER-05 准入](../../../../04-development/tasks/D2-SER-序列化实施任务组.md#6-d2-ser-05-协议和实例资源集成)。对应 CH-05/06、CON-04/05/08、TIME-02/03、PRO-06、RES-01～04、LIFE-03/04，覆盖 ACC-07/08/17～20/24 适用的局部检查。Windows 11、Java 21、Maven 3.9.14、Netty 4.2.22.Final。

### 8.1 每个 EventLoop 的来源及上界

场景固定 1 个 acceptor、1 个 worker、3 个物理连接槽。开始有 2 条已注册连接，剩余 1 个物理槽可被待注册 child 占用。实验将 worker 主队列上限设为 4 项、tail 上限设为 2 项，另观察定时堆中的 1 项到期任务。主队列按 **2 项普通任务 + 1 项服务端注册 + 1 项合并控制** 排布；生产多连接、多 EventLoop 以及任务源交叉时须重算。

| EventLoop 与来源 | 实验在途界及归还点 | 生产扩大条件 |
|---|---|---|
| acceptor 监听及 accept | 实验一个监听；每次实际 accept 读取最多一个候选。worker 注册前已取得连接槽，第三个 child 从 3 个总槽中占用最后一个 | 多连接反复完成、迟到注册和接受者关闭组合；本轮未量测 acceptor 内部队列峰值 |
| worker 普通执行 | 2 个信用槽，提交前取得，执行完归还；普通第 3 项拒绝 | 生产的普通来源及内部跨线程回调应各自映射到信用或其他有限所有者 |
| worker 服务端 child 注册 | 两条活跃连接保持时，最多 1 条待注册；实际队列观察到 1 项，注册失败或关闭迟到 child 按原资源归还路径处理 | 连接槽含待注册；若无活跃连接保留，单 worker 可能承担全部 3 个 child 注册，当前 1 项预留只覆盖所测状态。需要分批、限制每 worker 在途注册，或增加可复核的预留 |
| worker 关闭及必要结果 | 提前持有 2 条连接关闭责任和 1 个已完成结果；固定批只投递 1 项，在 worker 内发起两个实际 close，结果交入固定 1 槽，由外部消费 | 还须验证重复事件合并、批次继续投递、正常写反馈、退役和必要交付竞争。进入 worker 后的 Netty 内部任务须计入，不能由一个批次入口直接推导总上界 |
| worker 已到期定时 | 堆中 1 项真实定时。只有能进主队列或执行才推进；停止可清除仍在堆内的到期任务 | 组帧、建连、调用及关闭的定时和取消各有实际所有者。关闭方以原单调截止时间裁决未完成调用；对大批等待登记仍须验证分批和上界 |
| tail 和其他内部队列 | 本轮并发快照 tail 为 0；前一轮独立测试注入 2 项、第三项拒绝 | 尚需核清实际内部 tail、重复唤醒、注册或注销通知、定时回灌及关闭各自来源与共存上界 |

### 8.2 普通额度满载与停机对照

用生产 NioEndpoint 监听和接收第三条真实 TCP 连接。worker 暂停时，普通额度 2/2，服务端注册已入队，定时任务已到期。合并控制成功占据主队列第 4 项，另行跨线程执行一次真实 Channel.close 被拒绝。解开暂停后，三组对照均完成两次物理关闭和一次已完成结果交付，最终显式连接容量和队列均归零。

| 对照 | 待注册 child | 到期调用 |
|---|---|---|
| worker 保持运行直至处理完成 | child 注册并实际收到探针帧，随后端点关闭 | 定时回调完成 TIMEOUT |
| worker 排空前进入停机，依赖定时回调 | 等待注册的连接对端读到 EOF，未交付新帧 | 停机清除了仍在定时堆内的已到期任务，原型未产生调用终态 |
| 同样先停机，已接纳控制复核调用原期限 | 对端读到 EOF，未交付新帧 | 直接提交一次 TIMEOUT，保留单次必要结果交付 |

这一反例将“期限终态由角色保证”与“定时回调唤醒角色”分开。停机前已接纳的控制仍能进展，不能据此推定定时回调也会执行。Netty 的定时任务转移与停机取消路径参见 [AbstractScheduledEventExecutor](https://netty.io/4.2/xref/io/netty/util/concurrent/AbstractScheduledEventExecutor.html) 和 [SingleThreadEventExecutor](https://netty.io/4.2/xref/io/netty/util/concurrent/SingleThreadEventExecutor.html)。

### 8.3 工作、恢复值和目录的边界输入

固定 M=1,624 B、B=1,600 B、D=4、E=8、N=12、C=64。两份实际完整帧在两个工作槽中并行恢复，合法帧同时命中 M、E、C。每个结果 8 项 64 码元字符串，共恢复 1,024 个 UTF-16 码元。两帧占用 **3,248 B**，显式账本少一字节时第二帧拒绝，归还后再次可接纳。另分别使体段、单容器项数、单字符串码元、嵌套值计数超一，验证协议或 Codec 拒绝及合法请求恢复。并行结果完成后工作槽归零，结果责任仍持满 2 槽直至转交。两个不同的真实方法目录共 2 个方法槽，第三目录准备前拒绝；被借用的退休目录在归还前保持计量，最后归零并能准备后续目录。

将实验参数代入 06G §6.3 的数组内容分项，固定读缓冲、文本段、临时副本、保守数字项和诊断项加总为每工作槽 393,234 B；每值槽 String 和基本数组内容项为 3,296 B，列表及增长重叠另有 288 个引用槽候选界。对两工作槽、两值槽及 3,248 B 显式账本，仅数组内容项的组合小计是 **796,308 B**，另外保有最多两个准备目录。对象头、引用宽度、其他容器及 DTO 浅布局与目录准备暂存分别加计。ThreadMXBean 输出的是两个解码线程的**累计分配样本**，不能用于推定存活峰值、整机容量或默认配置。

### 8.4 准入判断

**D2-SER-05 仍未达到准入。** 对照支持合并关闭和结果交付，也证明停机参与者应在同一角色边界确定到期调用的唯一终态。尚需验证所有生产连接允许集中到单个 worker、失效摘取大量等待登记及内部通知同时发生时，注册与必要控制的容量上界和进展。本轮代表性类型已具备数组内容小计和目录、值、工作槽正反例；仍需覆盖受支持 DTO 的浅布局、准备暂存、实际目录保有量及客户端/服务端角色的组合责任。实验批大小、预留数和容量参数未冻结为生产配置。

复现用 §1 的 `run.ps1`，全组 33 项通过；`InstanceCapacityProbeTest` 连续三次单独复验，每次 9 项通过。主工程 Java 21 `mvn -B -ntp clean verify` 177 项通过。生产源码及生产依赖无变更。

## 9. 单 worker 集中注册与角色容量复核

2026-12-26，基线 [e9a256b](https://github.com/fcj0633/span-rpc/commit/e9a256b576508333e9f00d7d4d22e8552fd0572b)。沿用 §8 的需求、设计和验收口径。运行 §1 的 run.ps1，新增集中注册实验及隔离 JVM 布局实验。受控环境为 Windows 11、Oracle JDK 21.0.10、Maven 3.9.14、Netty 4.2.22.Final。

### 9.1 单 worker 在途来源

InstanceCapacityProbeTest 使用 1 个 acceptor、1 个 worker、6 个连接槽和 4 项主队列。两条已注册连接分别有 64 个隔离等待项。暂停 worker，真实 accept 将其余连接送入同一 worker。由外部完成 ChannelPromise，引发 Netty 的跨线程监听通知。下表的关闭批在同一个 worker 内执行，真实 channelInactive 逐项完成等待责任。实验等待项为无用户回调的本地 Future。

| 待注册 | 此时主队列内通知 | 首次提交关闭批 | 释放暂停后的实际进展 |
|---:|---:|---|---|
| 2 | 1 | 第 4 项成功 | 两条旧连接共 128 项完成，两个新 child 均能收帧 |
| 3 | 1 | 队满拒绝 | 观察通知完成后由测试线程重投，128 项完成，三个 child 均能收帧 |
| 4 | 0 | 队满拒绝 | 主队列清空后才完成 Promise 并重投，128 项完成，四个 child 均能收帧 |

这里的注册上限是 6 减去仍持有物理槽的连接数。若没有存量连接，理论上允许 6 份注册责任集中在同一 worker，主队列最多容纳 4 项。对两条活跃连接，普通、待注册、通知及必要批入口的同时在途数分别记作 O、R、N、K。只看已列入口就需要 O+R+N+K 个位置。R=4 时，即使 O=0，N=1、K=1 也需要 6 个位置。拒绝后重投由夹具负责，生产控制仍需具备独立进展路径。

**关闭期间另有真实的内部投递。** 初次运行在 4 个新 child 仍存活时直接停止端点，Netty 在 prepareToDestroy → close → deregister → invokeLater 处出现 RejectedExecutionException，worker 退出后账本剩 8,216 B。复验改为每批最多关闭两个 child，实测每个 child 在关闭调用返回时新增 1 个延后任务，等实际连接额度退回后再处理下一批。全部三组均在停止端点前归还完整连接额度，终止后主队列、tail、定时堆均为零。初次失败仅为一次观测，无法据此推定每次停机都损失同样的额度。

候选核算须按阶段同时覆盖主队列已有占用与本批延后任务，若同批关闭 b 条，需为本路径保留 b 个可投递位置。控制入口被取走只腾出一个位置。实际部署还须约束同时到来的其他通知和注册，明确拒绝后的责任归属，验证强制关闭期限下的迟到清理。仅放大固定队列难以解决来源之间的竞争。

### 9.2 DTO 浅布局和准备暂存

RoleLayoutProbeTest 在临时目录生成只供测试子 JVM 使用的 instrumentation agent，使用 getObjectSize 读取经过生产协议实际恢复的对象浅大小。两个 DTO 都有 1 个可绑定字符串属性，Wide 继承 Small 并增加 8 个 transient long。实测引用宽度 4 B，浅大小分别为 16 B 和 80 B。按属性个数估算浅大小会漏计本地字段。该对照未测量所有用户 Class，也没有给正式配置设置统一 DTO 大小。

每个目录预热后，以 ThreadMXBean 测量一次 MethodCatalog.inspect 到 ProtocolAssembly.prepare 的当前线程累计分配。两个目录在测量期间同时保有。累计分配含短命对象以及形成的目录，无法单独分离真实保有量、准备暂存峰值或类加载成本。下表用两个测量值之和近似两份保有项，再叠加一次较大准备样本，刻意保守地展示单个准备槽与存量重叠的情形。此处没有测量并发准备的最坏值。

沿用 §8 的 B、N 和显式帧预算。每值槽加入列表引用及浅对象项后为 3,296 + 288 × 4 + 12 × 80 = 5,408 B。用 §8 的 2 工作槽、2 值槽与 §7 的 2 工作槽、3 值槽作两组代入，显式帧统一取 3,248 B。目录和工作项使用相同的实验假设，实际连接、写入及其他显式容量按对应角色另计。

| 角色槽位代入 | 帧、工作及恢复分项 | 目录样本合计 | 额外准备样本 | 组合样本 |
|---|---:|---:|---:|---:|
| 工作 2、值 2 | 800,532 B | 45,592 B | 28,672 B | 874,796 B |
| 工作 2、值 3 | 805,940 B | 45,592 B | 28,672 B | 880,204 B |

本次全组运行中 SmallApi 与 WideApi 的准备分配分别为 28,672 B 和 16,920 B。以上为本机代表性输入的分项代入，尚缺全部对象头、其他容器、实际角色元数据及生产配置上限。两组槽位来自已有原型，客户端和提供者尚无已冻结的生产实例槽位可供替换。

### 9.3 准入复核

**D2-SER-05 保持阻塞。** 真实注册和内部通知在没有普通任务时也能挤掉必要控制，现有端点直接停机在小队列条件下出现注销拒绝及额度残余。建议下一步验证按 worker 限制待注册数量、预留必要控制和批内注销额度、由独立关闭责任在拒绝后继续推进的方案。布局侧须明确实际角色配置、每个可信目录如何决定具体 DTO 浅布局和准备上限。依照 [实施任务 §6](../../../../04-development/tasks/D2-SER-序列化实施任务组.md#6-d2-ser-05-协议和实例资源集成)复核后再决定准入。

主工程 Java 21 clean verify 177 项通过，§1 脚本 35 项通过。上述原始失败与分批改动均发生在隔离实验中。未运行双 JVM RPC、生产角色压力及完整 ACC/PERF。
