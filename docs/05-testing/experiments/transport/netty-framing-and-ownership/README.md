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
