# D2-NET 网络与协议实施任务组

2026-12-24 · V3 / D1.5-G1/G3 / D2 · D2-NET-01～03 已完成局部验收，后续任务按各自准入。输入 [a86d498](https://github.com/fcj0633/span-rpc/commit/a86d49846e1f61cd0d9fb3b8453c0ebaf5d72624)，需求1.10 / Java21。依据 [06I](../../03-design/06I-RPC帧与路由协议设计.md)、[07](../../03-design/07-Netty网络通信设计.md)、[共享合同08](../../02-architecture/08-跨模块关键合同与验证门槛.md)。V3 [独立实验及当前证据](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md)。D2-SER-01～04 已通过局部验收；D2-SER-05 原门槛保留。

## 1. 任务依赖与推荐顺序

```mermaid
flowchart TD
    A["确认06I/07候选"] --> B["D2-NET-01 纯协议与路由"]
    B --> C["D2-NET-02 Netty NIO 与有界组帧"]
    C --> D["D2-NET-03 真实写责任及接管"]
    D --> E["G1/G3 剩余共享合同验证"]
    E --> F["D2-SER-05 协议与实例资源集成"]
    C --> E
    F --> G["D2 M3 独立进程消息交换"]
    E --> H["D3/D4 相关合同"]
```

01 可先独立进行，02 经版本安全复核与局部准入。03 按已经验证的真实局部写责任范围分步实施；最终多边界发送提交算法、角色资源与终态尚未证明时保持待证，不提前冻结。G1/G3 是共享合同验证，不是另起一套网络模块；G2、V4/V5 按阶段推进。若实验出现影响正式行为的冲突，先报告选择和影响供负责人确认。V1 可独立验证注册中心与 Netty 依赖共存。M3 需要真实独立进程，不以同 JVM 回环代替。

## 2. D2-NET-01 固定帧与路由协议

**依据** PRO-02/04～08、RPC-02/04/05、CON-02、ERR-02、RES-04、ACC-03～06/22 局部；06I §2～5。负责人指示按计划执行，按06I已提出的候选实施本任务。无新增 Netty 生产依赖。

**实施** 在 core protocol 包实现固定24 B头值、明确码表、安全长度算法、分支与路由有界编解码；规范配置 maxFrameBytes 与 partialFrameTimeoutMillis 的实例级候选合同（先实现 M 适用部分，可按04/06A扩展 TransportConfig）；以本地目录/ServiceIdentity/MethodSignature 核对完整名称及候选准入，利用原 PlanEntry 混合目录语义处理不可编码路由。准备路由/写体的 B 算术，消费现有 CodecAssembly，不改业务值合同。对外响应状态与实际调用关联的生产协调留 D3/D4。

| 验收 | 实际要执行的测试 |
|---|---|
| NET01-A01 线字段 | 固定 golden hex fixture，字节序、版本、种类、编码、正 long ID、四分支及零体 |
| NET01-A02 容量/整数 | M128/1 MiB/16 MiB及逐值少一、负长度、最大int/组合溢出、R=64KiB及少一/超一；先验检查和不申请大数组 |
| NET01-A03 路由 | Unicode、嵌套Class、primitive/数组擦除、0/255槽、乱码、空白、溢出、重复及尾随；无 Class.forName |
| NET01-A04 共同合同 | 真实 CodecAssembly 请求/结果/错误体段偏移，null/void/ERROR/未知码；B 精确及少一、防止不合法体交付 |
| NET01-A05 准备/失败 | 真实目录合法及路由不可编码混合兼容、全不支持、低 M 和失败诊断；回归151项、F1～F7 |

验收通过仅表示协议字段/路由及局部边界生产就绪。完整消息传输、跨进程及角色行为另验收。

### 2.1 实施与验收

2026-12-24，按负责人指示从 [06520d5](https://github.com/fcj0633/span-rpc/commit/06520d50bbc4e3bb541ae01f930289611091e598) 的干净 master 继续执行。core 新增 protocol 包中的 FrameHeader、WireProtocol、RequestRoute、ProtocolAssembly、OutboundFrame、ProtocolException，以及 TransportConfig。ClientConfig/ServerConfig 原创建入口保留并委托到带 TransportConfig 的创建入口。按06I实现固定24 B头及两阶段安全边界/分支校验、64 KiB严格 UTF-8 路由、局部 CodecAssembly 入出参及错误体对接、可信目录准入。协议组装直接写调用方已接纳的 ByteBuffer，业务体仍由原 SealedBody 及许可管理。

| 验收项 | 前置、实际操作与结果 |
|---|---|
| NET01-A01 | 4个固定 golden hex，使用小端目标验证固定大端线格式；未知编码/状态安全框定后拒绝；4分支、正long ID及空VOID通过 |
| NET01-A02 | M128/1MiB/16MiB 分别验证精确、少一和超一；负/组合溢出、R 65535/65536/65537、非法magic/version/kind/ID。仅用24字节头验证，边界测试无大额分配；V3 F6实测1MiB组帧 |
| NET01-A03 | Unicode含补充字符、嵌套名、原始类型及数组、重复类型保序、0/255槽通过；256槽、非法序列、空白、截断、尾随及过长拒绝；完整可信签名查找，不加载线数据中的类名 |
| NET01-A04 | 真实CodecAssembly：带非零偏移的参数回读，B精确与少一、null/void/ERROR/未知码、错误分支和截断，目标少一失败且位置不变，业务体许可归零 |
| NET01-A05 | M128的真实混合目录保留Ready，无法编码路由为Unsupported(ROUTE)，全不可用拒绝；其他装配的计划、未知服务/方法及损坏路由拒绝；默认/自定义实例快照通过 |

Java21 根工程 `mvn -B -ntp clean verify org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree`、V3 `run.ps1` 均成功。主工程157项（新增6项），V3隔离实验13项，均0失败、0错误、0跳过；依赖树无Netty生产依赖。初次编译发现 PlanFailure 构造器为包内可见，改用协议层固定错误后完成全量复验。生产 Netty、实际 TCP 接入、部分帧期限的调度、G1/G3共享合同、双进程 M3、系统 ACC/PERF 仍依后续任务。16MiB 当前验证的是完整帧头边界，真实同尺寸组帧由 NET02-A02 执行。

## 3. D2-NET-02 NIO 基础与有界组帧

**依据** PRO-01～06、RES-02/04、LIFE、TIME、ACC-05/06/19/24，07 §2/3。前置：01、Netty 版本/依赖批准，实施当日核对公告与固定 BOM，明确授权。

**实施** 在 core transport 包按07提供有限 NIO 角色物理资源及 FrameReceiver/FrameLease；先实现独立环回测试角色，固定读配置、每连接短头、单 Deadline、先接纳后精确分配及传出真实 lease。完整帧后继使用有限接纳测试件，真实未确认的服务端接纳/关闭合同留 G2/G3，不对外声称角色完整可运行。拒绝未登记 child 及关闭时登记存量须补证或保持相关局部阻塞。不得新增完整 RPC 调用/路由选择。

| 验收 | 实际要执行的测试 |
|---|---|
| NET02-A01 NIO | Java21 Windows/Linux适用环境，明确版本与依赖，至少双真实 TCP 客户端及双方收发；实际组帧测试角色 |
| NET02-A02 拆拼 | 每处拆分、所有头字段边界、16 MiB上限、混合连续帧，实际读分片≤8192；完整后继所有权一次 |
| NET02-A03 时间 | 首批入口同源样本，连续帧+下一部分帧、恰好到期、慢滴、无数据定时器、取消与迟到身份，不误关正常 idle |
| NET02-A04 资源 | 小容量共享部分/完整帧，先取得槽与字节，真实 close/handlerRemoved/异常清理，反复故障后归零；非法头零大分配 |
| NET02-A05 连接 | 真实接受前资源门槛、worker注册拒绝、连接关闭与迟到回调；若未证明 accept 旁路计量则阻塞真实角色装配 |
| NET02-A06 回归 | F、G组，主工程与依赖树；未证项明确限制 |

### 3.1 实施与验收

2026-12-24，负责人明确授权执行。以 [ce636b4](https://github.com/fcj0633/span-rpc/commit/ce636b47e52870c2d3f2b3f7ed1656debc514e45) 为输入，Oracle JDK 21.0.10、Maven 3.9.14、Windows 11。复核 [Netty 官方发布列表](https://netty.io/news/)、[4.2.22.Final 发布说明](https://netty.io/news/2026/12/07/4-2-22-Final.html)和[安全公告](https://github.com/netty/netty/security/advisories)，固定生产 `netty-bom:4.2.22.Final`，core 直接依赖 transport 和 buffer，common/resolver 随同版本传递。以 07 §2～3 的 NIO/固定接收方案落地，实际调用和发送责任仍由后续任务协调。

| 验收 | 前置、实际操作与证据 |
|---|---|
| NET02-A01 | 两条真实 TCP 客户端连接，分别使用生产 NioEndpoint 客户端和 Java Socket，连接共享服务器端点。实际相互收发的帧字节逐一相等，生产读缓冲实测容量8192 B |
| NET02-A02 | EmbeddedChannel 在24 B零体帧和31 B帧的每个切点拆分。真实TCP发送分片、同次写入的帧尾及两个完整后继帧；真实16 MiB帧字节完全相等，接收期账目为帧容量加连接读包络 |
| NET02-A03 | 上一帧处理推进时钟，后一帧沿用同批首样本；新增字节没有续期，恰好截止拒绝。验证旧timer取消、后继新身份及正常空闲。真实TCP发送头后静默，在500ms实验期限关闭，已接纳64 B帧及连接许可归零 |
| NET02-A04 | 超限及非法头零帧分配；槽/字节不足、handlerRemoved、正常关闭、后继拒绝和抛错释放；20次拒绝后归零。已交接帧由后继关闭，连接关闭时不提前归还 |
| NET02-A05 | 服务端在 boss 上先取得连接槽及读包络，再提交 worker 注册。单连接上限时额外真实 socket 被关闭且没有增加许可；原 socket 释放后新连接可收发。已停止 worker 真实拒绝登记并归还许可；屏障暂停待注册 child，关闭先发生后放行，业务接收次数为零且容量归零 |
| NET02-A06 | 主工程167项（新增10项）和 V3 F1～F7/G1/G3 13项均通过，零失败、零错误、零跳过。Jackson 类型适配5项及序列化资源/替换 R1～R5 复验通过。依赖树为单一 Netty 4.2.22.Final，无 HTTP、TLS 或原生传输模块 |

实际命令（本机 Windows JDK Selector 需要独立进程临时目录，沿用 V3 诊断）：

```powershell
$socketDir = (New-Item -ItemType Directory -Force target/net02-sockets).FullName
mvn -B -ntp clean verify org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree "-Djdk.net.unixdomain.tmpdir=$socketDir"
& docs/05-testing/experiments/transport/netty-framing-and-ownership/run.ps1
```

早期测试发现注册失败监听被 Netty 默认 Promise 再投递到已停止的 worker，真实测试可见连接读包络未归还。改为向 Netty 传入使用 ImmediateEventExecutor 的内部注册 Promise，提交前安装清理回调；修正后相同故障通过。另将后继 RuntimeException 归为固定 DOWNSTREAM 事件，测试检查关闭及两份责任真实释放。采用生产依赖后，首次隔离 V3 Maven 复编译因 Netty 仍是 test scope 而失败；更新读取全量 core 源码的实验 POM，复用父 BOM 的生产模块版本。

局部验收通过。传输端点是物理接口，连接存量/关闭残余、退役、真实 worker 待解码槽、发送接管、终态及控制队列上界仍按 G1/G2/G3、NET03 和 D2-SER-05 准入。此轮在 Windows 真 TCP 回环执行，Linux、双进程 M3、系统 ACC/PERF 尚未执行。低层 socket 强制关闭异常、终止后迟到的外部准备者与完整角色关闭不视为已证明。

## 4. D2-NET-03 有限写责任与真实接管验证

**依据** PRO-06、CON-03～05/08、RES-03/04、TIME-03、LIFE、ACC-07/08/17～19/24；07 §4～6。前置：01/02适用局部验收、G1/G3候选边界的负责人确认及独立授权。先实现/验证确证的 direct frame 准备和真实物理释放，再逐步集成共享合同。

**实施** 固定 exact unpooled direct frame，源/目标重叠许可，独立 write slot 与 ByteCapacity，受信 pipeline 及不可取消私有 promise；有限 mailbox 真实接管、锁外合并 wake 与失败摘取、短批量 drain/writability；每个真实 owner 的释放异常与残余。依 [共享合同08 §2](../../02-architecture/08-跨模块关键合同与验证门槛.md#2-ar-01真实发送与终态) 复核协调锁序。不新增第二套逻辑调用终态，也不冻结尚未证明的多边界机制。

| 验收 | 实际要执行的测试 |
|---|---|
| NET03-A01 准备/所有权 | 源SealedBody、direct容量、重叠精确/少一、真实分配失败/stop/flush失败、原引用消失，实际账目回零 |
| NET03-A02 真正写入 | 正常、未 flush、closed/pipeline异常、不可取消promise、write/close竞争，证明确认释放后才归还 |
| NET03-A03 有限接管 | 固定 slot、拒绝全满、绑定/截止/终止先后、屏障窗口、唯一责任与事件，真实 Channel 连接失效 |
| NET03-A04 进展 | 并发 producer 与清除 wake 竞争、批量重唤醒/拒绝、slow write、普通队列满、必要控制与关闭仍推进 |
| NET03-A05 配置/残余 | 真实 socket close、已接受尚未执行任务、异常释放和迟到回调；核对实例组合容量与释放窗口、不得虚假归零 |
| NET03-A06 回归 | G1/G3 分类矩阵、真实 NIO 及根工程构建；未证共享合同继续下节 |

### 4.1 实施与验收

2026-12-24。基线为 D2-NET-01/02 局部验收与负责人对 NET03 的单独授权。复核 G1 §2 的最终时钟采样和传输接管次序、G3 对写进展和实际归还的要求。继续使用 Netty 4.2.22.Final，依赖树中 core 的直接生产模块为 transport 和 buffer。本次已验证连接内的两阶段写接管。

| 验收 | 前置、动作及实测结果 |
|---|---|
| NET03-A01 | 生产协议生成源帧，比较重叠容量正好和少 1 B、注入分配失败及 stop。精确 direct 输出在准备结束时仅余目标许可，拒绝或丢弃后归零。 |
| NET03-A02 | loopback TCP 按序收到 16 帧，Netty 的私有 promise 无法取消；用第二次写入的估算故障停在 flush 前，两帧 48 B 仍持有。并发关闭 mailbox 后，首帧继续送达，次帧被 Netty 拒绝，容量归零。另注入 pipeline 次序变化，未移交的帧释放。 |
| NET03-A03 | 校验写槽满、连接队列满、错误归属、重复尝试和截止拒绝。屏障覆盖最终采样完成后时钟到期并发关闭，接管先成立，随后关闭清除已接受责任。 |
| NET03-A04 | 四个 producer 与可写恢复并发，收到 64 个唯一帧；首次唤醒与批次重唤醒拒绝均清理，后者使第 17 帧释放。普通执行器饱和且真实 TCP 对端停读时仍可关闭。 |
| NET03-A05 | 慢写时四帧实际持有 4,704,196 B 及四个写槽，关闭清理 Netty 与队列两种责任后均归零。许可释放异常时只尝试一次，保留槽位并标为 RELEASE_UNCERTAIN。 |
| NET03-A06 | Windows、Java 21。主工程 clean verify 与依赖树共 177 项测试通过，其中 10 项 NET03；V3 隔离回归 13 项通过。真实网络测试使用同进程 TCP，两 JVM M3、角色级总量、底层 EventLoop 所有任务来源和完整 ACC/PERF 按 §5 继续。 |

从仓库根执行。socket 目录仅应用于 Maven 测试 JVM。

```powershell
$socketDir = (New-Item -ItemType Directory -Force target/net03-sockets).FullName
mvn -B -ntp clean verify org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree "-Djdk.net.unixdomain.tmpdir=$socketDir"
& docs/05-testing/experiments/transport/netty-framing-and-ownership/run.ps1
```

验收入口为 core 的 `TxMailboxTest`。实例停止后已接受但未执行的唤醒、真实连接退役、快速响应与终态以及完整计量继续按下节验证。

## 5. G1/G3 剩余共享合同及 D2-SER-05 准入

| 门槛 | 仍需明确的证据 | 影响范围 |
|---|---|---|
| G1 最终发送与终态 | 生产生命周期门闩、调用、连接槽、mailbox的真实同步顺序；最终采样至接管不可失败；关闭/中断/快速响应/截止/旧连接/ID退役/实际失效先后 | 禁止冻结生产 D3发送/终态及 D2-SER-05依赖边界 |
| G3 必要控制与物理占用 | Netty 内部 task/tail/scheduled 实际来源计量，唤醒接受后shutdown、重排失败、accept/worker registration、慢写/关闭时必要结果及控制路径 | 真实实例资源容量、完整集成 |
| G2 真实业务开始 | 许可至真正目标进入的屏障反例及关闭协调 | D4相关合同 |
| V5 关闭与恢复 | 真正运行/空闲/退役连接、关闭残余、迟到资源、控制任务进展、恢复窗口 | 角色关闭与全系统资源 |
| OPEN-14 | 预定负载、版本、调度容差、重复次数、实际资源统计和恢复窗口；不以实验短时限为生产性能 | 完整 ACC/PERF |

G1/G3 与 NET03 可交叉验证；任何外部前置未证部分仍待证。满足相应门槛后由负责人独立授权 [D2-SER-05](D2-SER-序列化实施任务组.md#6-d2-ser-05-协议和实例资源集成)，将真实实例配置、协议、CodecAssembly、ByteCapacity、工作/值槽与实际 Netty 责任合并，避免再次编写重复的帧与接管逻辑。G2 相关未证部分不阻塞确有独立合同的任务，但 D4 实际业务开始不能提前放行。

2026-12-24 已执行 [NET03 后角色共享合同补证](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#5-net03-后角色共享合同补证)。真实连接上验证了角色关闭、截止与队列接管顺序、连接代际隔离、接受唤醒后停机、显式容量与关闭残余。G1 的物理关闭与逻辑失效发布存在实测窗口；G3 的主队列和 tail 计数无法覆盖未到期定时与角色执行责任。适用共享合同仍待证，D2-SER-05 保持阻塞。

后续[失效发布与容量原型](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#6-失效发布和实例容量验证原型)接通了真实 channelInactive，新增等待摘取和恢复责任优先级证据，量化了主队列、tail、定时移除、工作/值/交付和实际关闭残余。全局缩小主队列会拒绝真实 Channel.close；保留单个控制槽的对照通过。完整生产事件接线、所有任务来源上界及实例组合接纳仍依本节前置。

[角色容量表与联合故障验证](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#7-角色容量表与联合故障验证)已补齐当前来源及缺证索引。一次真实 NIO 饱和实验确认预留关闭、两项已领取恢复、目录借用与 Codec 责任可以量测且在实际退出后归还。完整角色控制并发上界及实例规模包络仍待证，D2-SER-05 暂未放行。

2026-12-26 [每 EventLoop 控制额度与边界容量](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#8-每个-eventloop-的控制额度与边界容量)补齐多来源并发、真实服务端待注册、停机丢失到期定时回调及关闭控制直接裁决的对照。全连接分布下的内部控制来源、批次进展及生产实例包络仍待证。

2026-12-26 [单 worker 集中注册与角色容量复核](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#9-单-worker-集中注册与角色容量复核)实测集中注册和跨线程通知可使关闭批被拒，直接停机出现注销任务拒绝和 8,216 B 残余。分批等待实际归还对照通过。DTO 浅布局及目录准备取得样本，完整控制进展和实例硬上限仍待证，D2-SER-05 保持阻塞。

2026-12-26 [07A 专项评审](../../03-design/07A-G1-G3共享合同收敛与准入评审.md)形成候选算法和适用前置，按[验证任务](D1.5-G1-G3-共享合同收敛验证任务.md)补齐证据。D2-SER-05 维持待准入。

2026-12-27 [期限后清理实测](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#11-期限后清理与双角色容量边界)核对单连接的注销、通知和定时并发及真实归还。全来源并发界和控制环境退出后的清理仍待证。

2026-12-27 [重叠控制与角色配置容量取证](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#12-重叠控制与角色配置容量取证)确认多来源受控重叠和角色槽位组合，生产全来源上界与实例字节包络仍待证，D2-SER-05 待准入。

2026-12-27 [生产来源与并行恢复实测](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#13-生产来源核对故障接续与并行恢复)补充集中竞争、退出和并行准备证据。已登记连接异常退出的责任、全路径控制上界和实例存活预算待闭合，D2-SER-05 维持待准入。

2026-12-27 [双期限、异常退出与目录深层观察](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#14-双期限回灌异常退出与目录深层观察)测得双期限回灌、异常退出残余及目录图分项。已登记连接异常退出的物理归还、完整实例预算待证，D2-SER-05 维持待准入。

2026-12-28 [显式 Socket 责任与目录换代重叠](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#15-显式-socket-责任与目录换代重叠)记录原始句柄的安全关闭与幂等归还对照，补双角色共享和准备重叠分项。生产在途责任、全来源上界及完整实例预算待证，D2-SER-05 维持待准入。

2026-12-28 [终止后缓冲摘取与角色预算](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#16-终止后部分帧与出站摘取及角色预算)已实测部分帧及真实出站引用释放、通知失败、条件队列上界和跨线程分项。完整结算路径与实例存活预算未闭合，D2-SER-05 维持待准入。

2026-12-28 [共享合同研究收口](D1.5-G1-G3-共享合同收敛验证任务.md#本轮研究收口)。1A 的隔离证据可用，1B 与 1C 本轮未通过，D2-SER-05 维持待准入。已有证据转入回归，按具体生产形态的变化再核对对应缺口。

## 6. 本次研究实际状态

V3 候选技术研究、协议/网络详细设计及13项隔离实验已取得局部证据，具体报告含真实 NIO、JDK Selector 环境诊断、4.2.22 依赖树、准确容量结果与未证边界。D2-NET-01～03 已通过局部生产验收，各阶段的证据分别见 §2.1、§3.1、§4.1。正式需求、优先级及全局风险门槛维持基线。D2-NET-02 已固定生产 Netty BOM 及最小模块。
