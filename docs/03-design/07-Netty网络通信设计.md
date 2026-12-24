# 07 Netty 网络通信详细设计（V3 / G1 / G3）

**DESIGN-NET · 2026-12-24 · 需求1.10 / Java21 · D2-NET-02/03 有界组帧与有限写已实施，角色共享合同继续按阶段取证。** 输入 [a86d498](https://github.com/fcj0633/span-rpc/commit/a86d49846e1f61cd0d9fb3b8453c0ebaf5d72624)，D1-01～05、D2-SER-01～04 已取得局部生产证据。依据 [概要设计08 §2、4](../02-architecture/08-跨模块关键合同与验证门槛.md)、[06I 帧与路由协议](06I-RPC帧与路由协议设计.md)、[05 时间与生命周期](05-时间与生命周期基础设计.md)、[06G/06H 序列化合同](06G-序列化资源保护与替换机制设计.md)。V3 独立实验见 [报告](../05-testing/experiments/transport/netty-framing-and-ownership/README.md)。本次不改变正式需求，不冻结未证共享合同。

## 1. 网络模块的职责与研究范围

传输处理连接上的有界字节流、组帧、真实写责任、连接事件及资源。调用协调器持业务方法计划、逻辑截止、等待关联、调用唯一终态，服务端分派持可信目录和真实业务入口。网络层不执行 DTO getter、用户业务、选择服务或重试。PRO-01～08、CON-02～08、CH-01～07、TIME-01～05、RES-01～05、LIFE-01～05、ERR、CFG、NFR-07/08/18 约束此处；ACC-05～08/13/17～19/21/22/24/28 依对应模块验收。G2 真实进入目标方法的风险继续独立处理。

## 2. Netty 版本、依赖与线程选择

2026-12-24 核对官方发布和安全记录。4.2.22.Final、4.1.142.Final 均为 2026-12-07 发布的补丁；4.1 将于 2027-07-01 EOL，4.2 为持续支持系列。Java21 满足4.2兼容基线。4.2 的默认 adaptive allocator 与 4.1 默认 pooled 行为不同。新项目无需从已有4.1生产部署迁移，推荐4.2.22.Final，实施当天再次核对。

| 版本 | 利益 | 代价/结论 |
|---|---|---|
| 4.1.142.Final | 成熟 API 与生态兼容性 | 支持期将结束，后续迁移；作为生态兼容备选 |
| 4.2.22.Final | 活跃维护、当前补丁、Java21 NIO 可用 | 需要核对4.2模块拆分与未来 Nacos SDK/其他依赖收敛；实验固定候选 |
| 预发布或历史版本 | 特定新能力或旧教程兼容 | 缺少当前补丁或稳定支持，当前没有采用理由 |

GHSA-3vw6-6r49-w3h8 影响 netty-buffer 的 adaptive allocator 竞争，4.2.11～4.2.21/4.1.132～4.1.141 受影响，4.2.22/4.1.142 修复。12月8日 TLS KeyUpdate 积压、HAProxy、kqueue、HTTP/3 等公告同批核对，相关修复已在本次候选发布；本项目 P0 使用 NIO TCP、明确 unpooled allocator，实验依赖不包含 HTTP、TLS、压缩、原生 transport 等模块。安全记录为当日选型依据，正式引入前继续核对实际依赖与可达功能。

出处：[4.2.22 公告](https://netty.io/news/2026/12/07/4-2-22-Final.html)、[4.1.142 公告](https://netty.io/news/2026/12/07/4-1-142-Final.html)、[4.1 EOL](https://netty.io/news/2026/09/09/4-1-EOL-announcement.html)、[4.2 migration guide](https://netty.io/wiki/netty-4.2-migration-guide.html)、[安全公告索引](https://github.com/netty/netty/security/advisories)、[buffer 竞争](https://github.com/netty/netty/security/advisories/GHSA-3vw6-6r49-w3h8)、[TLS 控制积压](https://github.com/netty/netty/security/advisories/GHSA-x5pq-xwf7-2r52)、[HAProxy 修复](https://github.com/netty/netty/security/advisories/GHSA-774v-gh38-hm4v)。

依赖候选在明确实施授权后由父 POM 的 netty-bom 统一版本，core 直接依赖 netty-transport 与 netty-buffer（common/resolver 传递）；netty-codec-base 仅实验对照 LFBFD，若后续证明生产需要再显式引入。禁止混用4.1/4.2，V1 启动 SDK 选型时核对依赖树及真实共存，不能为此提前增加 shaded 复制。D2-NET-02 已按该方案引入生产依赖，codec-base 仍为对照实验依赖。

网络使用 MultiThreadIoEventLoopGroup(nThreads,NioIoHandler.newFactory())、NioServerSocketChannel、NioSocketChannel；服务端一个 acceptor 和有限 worker IO，客户端有限 IO 组，均由独立角色拥有，启动/关闭由角色协调者（实验为单 JVM 回环，未测部署线程数）。采用 SocketChannelConfig，TCP_NODELAY=true，SO_KEEPALIVE 按 OS 及 P1 心跳另评，不引入原生 epoll/kqueue/io_uring、业务线程每连接或共享全局 bootstrap。依据[MultiThreadIoEventLoopGroup API](https://netty.io/4.2/api/io/netty/channel/MultiThreadIoEventLoopGroup.html)；实际 Java21/Windows Selector 默认临时目录异常和复现步骤见报告。生产启动若 Selector 无法初始化，按基础生命周期失败回滚，不自动修改主机系统属性。

| 执行环境 | 工作 | 约束 |
|---|---|---|
| acceptor/IO EventLoop | 接收连接、短组帧/头校验、实际 write/flush、连接事件、部分帧定时 | 候选固定线程数；禁止任意用户/Codec/SDK、同步 RPC、阻塞等待 |
| 有界工作者 | 路由及声明恢复、JSON 转换、准备帧、业务执行（D4） | 先接纳后排队，满即拒绝；不 CallerRuns |
| 调用/生命周期控制 | 短状态门槛、固定终态与真实存量、关闭协调 | 锁外外部动作；必要进展不依赖普通队列 |

线程数量/连接及队列默认值需 G3/V5 实证部署组合，首版不为每阶段建立独立线程池。IO 身份由实际运行组/受控标记判定，禁止线程名猜测。

## 3. TCP 组帧方案

| 选择 | 优点 | 代价与本项目结论 |
|---|---|---|
| Netty LengthFieldBasedFrameDecoder + ByteToMessageDecoder cumulation | 成熟长度分帧、处理拆并包方便 | 目前24 B 双长度，需定制计算；默认 cumulation/切片可能保留远大于有效段的 backing，缺少跨实例接纳和首字节期限；附加适配会隐藏真实分配 |
| 自定义 ByteToMessageDecoder cumulation | 复用框架缓存 | 合并/扩容及释放仍需完整接管，增加资源口径难度 |
| 显式 ChannelInboundHandlerAdapter + 固定头及精确有界帧数组 | 算法状态少，头合法且先接纳才申请整个 backing；直接适配现有 byte[]+offset CodecAssembly | 多一次从读缓冲复制；合法长声明会在部分帧期间占用整帧容量；通过有限实例许可和固定期限控制；推荐 |
| CompositeByteBuf 或 retained slice 零复制 | 可减少复制 | 跨 IO/worker 生命周期、组件引用、NIO 隐式复制与 backing 账目复杂，待真实性能瓶颈及另证再采用 |

实际 F5 显示一个1字节 retained slice 保持8192字节父分配存活，不能按 slice.capacity 计费。Thrift 0.22 framed 的先验长度检查及精确数组思路适用，Netty 负责真实 socket 读；[LFBFD API](https://netty.io/4.2/api/io/netty/handler/codec/LengthFieldBasedFrameDecoder.html)、[引用计数文档](https://netty.io/wiki/reference-counted-objects.html)。

### 3.1 每连接组帧状态

每条已接纳 Channel 的专有 FrameReceiver，EventLoop 独占，无 @Sharable。候选配置 UnpooledByteBufAllocator(true)、FixedRecvByteBufAllocator(8192).maxMessagesPerRead(1)，读取只借用一次 Netty ByteBuf。连接接纳预留一份8192 B读缓冲包络及24 B头；固定接收分配不随对端声明放大。生产需验证实际 NIO allocator 路径、读分配及一次回调内 release 的前提（实测 echo 8192 B）。保守允许 AUTO_READ；如果不能取得新帧责任，关闭该异常/受压连接以回收并避免在不读状态下无限等待；已安全接收的完整请求可尝试受控繁忙。P1 压力进入/恢复另设策略；P0 硬容量先行。

状态字段 header[24]、headerRead、current（已接纳 FrameLease 或 null）、used、partialDeadline、timerIdentity，一个连接最多一个正在组帧的租约、一个有效部分帧期限。接纳完整/部分共享 Q_rx 及槽位；每份租约持同一 backing及唯一许可。当完整数组送入后继时，不再留在 FrameReceiver，实际容量仍由后继持有。

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> HEADER: 首字节，建立固定期限
    HEADER --> HEADER: 积累未满24 B
    HEADER --> BODY: 检查头，接纳完整容量及槽
    BODY --> BODY: 复制剩余段
    BODY --> IDLE: 恰好完整且截止前，交接
    HEADER --> CLOSED: 长度/身份非法、到期、关闭
    BODY --> CLOSED: 到期、接纳/处理失败、关闭
    IDLE --> CLOSED: 连接关闭
```

1. channelRead 收到 ByteBuf，finally 独立 release，读缓冲不跨线程留存。每次读在当前帧首个字节建立 Deadline（候选默认5000ms，正int ms，实例级），后续分片不重建。
2. 先复制最多24个头字节，不为长度声明申请大数组；头完整时按06I §2 判版本、类型、正 ID、区段及 M/R。错误立即终止本连接。
3. 通过真实非阻塞字节许可及帧槽接纳 H+R+B_actual，失败封闭该连接并释放已有责任。接纳后在锁外申请等长 byte[]，复制头一次。
4. 每次复制 min(readable, remaining)，不越当前帧边界；每份复制前后检查固定截止，完成时再次取样。未完整只保留 current；完整且未到期时摘取 frame，清除当前状态及定时身份，在 EventLoop 短交接入口尝试下游实际接纳；失败仍由接收者释放。
5. 同一次读取包含后继帧时继续循环，后继首字节重新起算。每次 IO 读最多8192 B，因此循环次数也受最小完整帧大小约束。禁止在 EventLoop 执行路由大文本解码/对象恢复/业务。
6. 定时唤醒核对 captured Deadline identity，再按真实时钟判断（早醒重排剩余，迟醒立即关闭）；完成、handlerRemoved、channelInactive 或错误均摘除旧身份、取消任务、清除/归还实际 frame。定时任务物理移除与实际责任归还单独取证，不能仅凭 cancel 返回值。正常 IDLE 无部分帧期限，不影响连接空闲策略。

D2-NET-02 在 channelRead 入口采集本批时钟样本，批内首次出现的各帧使用此起点。定向测试使前一帧的后继处理推进时钟，再交付同批的第二帧首字节；第二帧保持原批起点，旧 timer 取消后不影响后继期限。逻辑到期不因定时器调度延迟而放宽。

## 4. 发送准备及 ByteBuf 所有权

输出先由工作者按06I计算 B、使用已有 CodecAssembly 形成 SealedBody。候选采用一个直接、非池化、固定容量的 ByteBuf 作为 Netty 待写整帧。NIO filterOutboundMessage 对 direct ByteBuf 可以直接交给 socket，heap ByteBuf 可能复制为 direct；预先建立 exact direct frame 使复制可计量。避免 composite、retainedSlice 或跨线程使用 readIndex 的别名。

| 时点 | 真实责任及处理 |
|---|---|
| 发送准备 | 先取得准备工作槽、路由暂存实际容量；CodecAssembly 独占 SealedBody 及其真实 backing 容量 |
| 形成完整 frame | 核对 M/B/分支；在 directBuffer(total,total) 申请前取得完整 frame 字节和一个待写责任槽，源与目标并存同时计量；在锁外复制 header、route、body 后关闭源及路由暂存。异常释放新目标，源按已有 owner 清理 |
| 尚未接纳 | PreparedWrite（拟名）独占 ByteBuf 与 write slot/容量许可；终态/停止/拒绝由原拥有者 release，确认 refCnt=0 后归还 |
| 实际接纳 | 共同边界内将同一责任转移给有限 TxMailbox，原拥有者立即失去访问资格；已提交事实与真实槽同时建立 |
| EventLoop drain | 摘取责任，写入前仅验证连接仍允许运输；已提交即使逻辑到期不承诺撤回。帧交给固定原生 Netty pipeline 后，由 Netty 负责该引用 |
| Netty write success/failure/close | 使用预先建立、不可取消的私有 ChannelPromise 记录真实完成；固定 NIO direct 路径源码证实释放在完成通知前，回调确认 refCnt=0 后只归还一次字节及写槽。异常或未确认释放保留账目 |
| 拒绝唤醒、连接失效、关闭 | 摘取还在 mailbox 的责任，在锁外实际 release；已交 Netty 的责任等其失败/实际释放回调；不得双重释放 |

Netty [AbstractNioByteChannel](https://github.com/netty/netty/blob/netty-4.2.22.Final/transport/src/main/java/io/netty/channel/nio/AbstractNioByteChannel.java) 的 direct filter、[ChannelOutboundBuffer](https://github.com/netty/netty/blob/netty-4.2.22.Final/transport/src/main/java/io/netty/channel/ChannelOutboundBuffer.java) 的 remove/remove0、[AbstractChannelHandlerContext](https://github.com/netty/netty/blob/netty-4.2.22.Final/transport/src/main/java/io/netty/channel/AbstractChannelHandlerContext.java) 的 write/跨线程 safeExecute 是本路径证据。不可取消私有 promise 从不暴露给调用者，不用 promise.cancel 表示逻辑取消。实验 G3-1 实测取消未 flush Promise 后 done=true 且 refCnt=1，随后 flush 才为0。固定 unpooled direct 路径真实正常/关闭失败回调均见 refCnt=0。production 禁止任意 outbound handler 拆分、retain 或吞掉消息；若必须新增 handler，重新验证所有异常和回调释放合同。不能在不确定 Netty 是否已取得消息的 catch 中盲目 release，固定 pipeline 边界须验证同步异常、无效 promise、关闭前后及任务拒绝；若 refCnt 未归零报告残余并阻塞相应资源合同。

复用 ByteCapacity 的有限许可口径与现有 SealedBody，网络新增最小 frame owner 与写责任，不建立第二种引用计数系统。使用精确 unpooled 容量作为账目，避免 pooled backing 映射及长存池的基线复杂度；JDK 直接内存实际页、Netty/JVM 元数据及 OS socket buffer 另计，不宣称精确限制进程总内存。

## 5. G1 真实发送接管候选

### 5.1 为什么不能直接 writeAndFlush 再标记发送

从普通工作线程调用 Channel.writeAndFlush 可能形成异步 WriteTask，在真正进入 EventLoop 之前已经积压；在调用锁内执行 pipeline 可能同步回调或重入。简单做法“检查 deadline，退出锁，调用 write”在截止、关闭或取消先确定时可能仍提交发送。Netty pending bytes、水位及 Future 也不能单独表达框架真实接管时点。

推荐有限、实际持有完整 direct frame 的 TxMailbox，每条已接纳连接可采用固定引用槽数组环形队列（小规模预分配），容量由真实写责任配额及实例总量推导。借鉴 [gRPC Java v1.75.0 WriteQueue](https://github.com/grpc/grpc-java/blob/v1.75.0/netty/src/main/java/io/grpc/netty/WriteQueue.java) 的 EventLoop 合并唤醒及写批处理；其队列本身为 ConcurrentLinkedQueue，本项目需显式限定槽与字节，不直接复制无界队列。

### 5.2 短边界及最终采样

```mermaid
sequenceDiagram
    participant W as 编码工作者
    participant C as 共同协调边界
    participant Q as 有限真实写队列
    participant L as EventLoop
    W->>W: 取得容量/写槽，完整direct frame与身份
    W->>C: TryAdmit
    C->>C: 生命周期→调用→连接→队列，复核关联/资格
    C->>C: 最后一次同源 deadline 采样
    alt 不合法或到期
        C-->>W: Rejected
        W->>W: 原owner释放
    else 候选不可失败接管
        C->>Q: 写入已预留槽及提交事实
        C-->>W: Accepted（责任已转移）
        W->>L: 合并唤醒（锁外）
        L->>Q: 摘取
        L->>L: 真实write/flush
    end
```

遵循08 §2.2 的锁顺序。先准备全部可能失败的资源（直接缓冲、槽许可、关联数据和必要回调对象），准备者仍为原 owner。在共同边界内核对角色许可、尝试非终态、匹配已登记、连接实例/代次及逻辑可发送状态、实际 frame 与槽可用。连接物理反馈在其逻辑有效性边界发布，仍需 G1/V4 验证同时物理断开及待处理事件的精确合同。最后采样必须小于截止；随后仅执行已验证数组索引的引用/状态/计数赋值及队列 wake 标志，不调用任何用户、Netty、动态分配、外部容量或可失败操作。提交记录与队列 owner 的所有观察者（终态、关闭、消费）使用相同逻辑边界，禁止读半发布。组件不将逻辑结果与物理 write success 混同。

G1-1 屏障在最后采样后强制时钟到期，使终态观察者等待短边界，实际 direct buffer 的槽及 committed 先可见；截止前失败案例保持原 owner，逻辑终态后仍实际占用。该结果支持“若其余所有观察者隔离且接管不可失败，最后时钟样本可作为逻辑线性化点”的候选证明方向；本实验为单 monitor 夹具，尚未证明生产多边界、完整真实连接失效/退役/中断、关联及 R/W gate 的原子性。G1 不关闭。需要后续用真实生命周期/连接/调用锁、快速响应、采样前后注入故障、物理失效先后、ID换代与在途等待关系补证；失败时调整候选或提交需求澄清，不能将许可冒充提交。

### 5.3 合并唤醒、拒绝及控制

队列内维护 wakeScheduled 与可写状态，首轮从空变非空的接管者确定唯一 wake 责任；锁外紧邻提交用 EventLoop.execute 投递，finally 确保尝试。后续提交若已有 wake 则不重复投递。EventLoop 短批量 drain（候选16帧或1 MiB，单个大帧允许一次≤M），每次摘取释放队列槽，但 write permit 继续持有至实际回调。队列清空时在同一队列边界清除 wake 标志，若有新项需继续或重排；非可写时停止普通推进，channelWritabilityChanged 恢复时直接或合并唤醒。已接纳控制清理不依赖普通工作队列空余。Netty writeBufferWaterMark 仅用于软节奏/观测（候选低32 KiB、高64 KiB），真实硬保护仍为 write slot 和实际容量；[API](https://netty.io/4.2/api/io/netty/channel/WriteBufferWaterMark.html)。

若 execute 因关闭/容量拒绝，锁内封闭该队列并摘取未消费责任，在锁外归还和通知实际连接失败；已提交事实保持，已被 EventLoop 摘取的责任由其实际 owner 释放。唤醒失败不得将已提交回滚成未提交。禁止持队列锁反向获取调用/连接锁，事件携带真实 connection/attempt identity，锁外短处理/必要控制。多个 producer/清除标志的竞争、异步执行器已接受但进入 shutdown 的边界、重排拒绝以及 Netty 内部任务队列上界仍需 G3/V5 证明。实验 G1-2 真实终止 EventLoop 拒绝 wake 后清理；G1-4 一次 wake drain 四帧、实际 closed channel 写失败 refCnt=0；没有生产队列与生命周期锁集成。

## 6. G3 实例资源与释放

建议单角色共享一个字节许可提供者和少数各阶段槽，不要求每个阶段独立池或通用资源 DAG。入队前同时接纳必要槽和真实字节，失败仅回滚已取得责任。本地预留只是保守占用，不把未申请的实际内存写成真实分配。每个 physical connection 从开始连接/接纳至 socket、接收责任和必要控制释放一直占用连接槽，退役及迟到连接仍计量。服务端 acceptor 每次最多一个接受候选（生产需验证），在 worker 注册前取得实际 connection slot；拒绝未注册 child 的安全关闭路径及瞬时接收上限须证明，不能只在 childHandler 才开始计量无限登记队列。真实连接共享及退役由09实现。

| 资源 | 候选计量 | 归还条件 |
|---|---|---|
| 连接与接收包络 | C×(8192 + H) 容量包络，另连接元数据 | 实际连接及相关读/控制结束 |
| 完整/部分帧 | Q_rx 字节和 N_rx 槽（所有权跨阶段） | 输入工作者最后实际使用，引用置空 |
| 编码及路由暂存 | Q_sink + Q_route，按实际增长重叠许可 | 引用清理及实际许可归还 |
| 待写 | Q_tx 与 N_tx，准备、队列、已被 Netty 接管皆计 | 实际 release (refCnt 0) |
| 恢复/交付 | work/value 槽，按06G分项 S_library、R_values 乘积 | 真实工作退出/已交业务所有者 |
| 控制、定时、元数据 | 每实际责任有限固定位与至多一个有效唤醒/期限；计入取消尚未物理移除任务 | 实际处理/退出或安全摘除 |

显式容量包络可由共享许可上限 Q 直接约束，分项口径为 C×(8192+24)+Q_rx+Q_sink+Q_route+Q_tx≤Q；再加 workSlots×S_library(B,C,D,N) + valueSlots×R_values + 有界元数据，避免同一 backing 在阶段迁移时重复记账。注意 C 此式为连接数，06G 结构 C 为文本最大码元，实施命名用 maxConnections 与 maxChars 区分。OS 接收发送缓存、JDK allocator 头/对齐、线程栈和用户业务内存独立观察。实例数值需结合实际接纳槽、部署和内存布局，不能从实验8 MiB直接冻结。建议 D2 局部测试配置 M=1 MiB、maxConnections=16、rx/tx slots 各8、work=4、显式 Q=8 MiB 作为可复现起点（组合并发下允许快速拒绝）；最终运行默认/上限候选由 G3 计量补证后在04/06A复审。单条最大帧在空闲时需能取得足够容量包含源/目标重叠，校验用 checked long，真实重叠至少按 M+B+R≤2M 及每连接读包络核算。16 MiB最大配置不能沿用8 MiB测试账本。

G3-2 在真实 TCP 对端不读、SO_SNDBUF/RCVBUF 4096、8份1 MiB direct frame、普通工作线程及队列满的情况下，实测8个 pending、真实 direct 容量8388608、isWritable=false，独立 EventLoop 控制操作可推进并关闭释放。G3-1 显示 Future cancel 不等于释放；G1-4 显示 coalesced wake 与真实失败释放。证据仍局部：未量化真实 Netty task/tail/scheduled 队列全部来源，未证明服务端 worker 注册前接纳、任意回调失败、必要通知及关闭后迟到责任。Netty 的 taskQueue API 可设 maxPendingTasks（[SingleThreadIoEventLoop](https://netty.io/4.2/api/io/netty/channel/SingleThreadIoEventLoop.html)），直接全局缩小队列可能拒绝必要控制。优先通过每种生产任务来源的固定存量和合并唤醒证明上界；若无法证明，单独验证 task queue/控制隔离策略，不用系统属性偷偷全局改变第三方实例。

## 7. 主要对象与接口候选

| 对象 | 职责及最小入口 |
|---|---|
| protocol.FrameHeader / RequestRoute / WireProtocol | 固定协议值、边界解析、路由/分支验证，见06I |
| transport.FrameReceiver | channelRead、channelInactive、handlerRemoved；单 EventLoop 持 current、deadline、timer |
| transport.FrameLease | 完整 byte[]、validated header、唯一实际许可/槽；借用只读段，close一次；交给真正 downstream owner 后原引用清除 |
| transport.PreparedWrite | 预建 direct ByteBuf、真实 write slot/byte permit、绑定的 connection/attempt identity、一次完成事实；创建者失败负责释放 |
| transport.TxMailbox | 固定槽、head/count、wakeScheduled、关闭标志；tryAdmit 在调用协调者共同边界下无外部回调，poll/detach 在短边界，实际 release 锁外 |
| transport.NettyConnection | 持 Channel 及真实 transport owner，短事件回传；连接逻辑槽、ID与等待关联由09/08负责 |
| transport.NettyEndpoint | 角色创建与关闭 IO 组、监听/连接物理资源；生命周期角色协调由D3/D4/G2/G3完成 |

这些是本轮可审查候选，D2-NET-01 可独立实现纯协议值；02 实际组帧与 IO 基础在其局部验收执行；03 传输接纳及 G1/G3 未证共享算法不得以实验类直接作为生产角色合同。实际角色入口、关联表、调用终态、连接退役、服务端开始、清理线程仍按08/09/10/14阶段。配置采用已有 ClientConfig/ServerConfig 的固定实例快照，建议稍后追加小型 TransportConfig（M、partialFrameTimeoutMillis，以及经G3证明的容量字段），不开放引用/方法覆盖。

## 8. 开发准入、过度设计及决策

保留24 B显式协议、独立路由、固定 read slab+精确 frame、exact direct 输出、必要 write permit/mailbox 以及现有的单调 Deadline、BodyCodec/Operation 和容量接口。每项对应已证资源/状态问题。现阶段无需通用 HTTP/2/TLV、零复制复合缓冲、自研通用 allocator、通用回调总线、动态 SPI、全局串行锁或按阶段大量线程池。允许在性能测量后单独比较 pooled/direct/slice 等优化，但须保留明确资源归属与共同值合同。

请负责人确认以下候选：Netty 4.2.22 实施时复核、NIO 与明确 unpooled、协议字段/码值、M/R/时间候选及路由规则、组帧与复制方案、G1 短边界/逻辑采样候选及 G3 有限槽策略。依据 [新任务组](../04-development/tasks/D2-NET-网络与协议实施任务组.md)，推荐先授权 D2-NET-01 纯协议及路由；再按 V3 局部证据 Netty 组帧任务，G1/G3 共享机制继续分步验证。G2/AR-02 独立，真实调用接纳与终态、真实实例总量及完整 ACC/PERF 尚待证。V3/REV-074/075、AR-01/03 与 OPEN-03/04/05/09/10/11/12/14 保持开放。

### 8.1 D2-NET-02 实施接口

NioEndpoint 管理有限 NIO 线程组与物理监听或建连入口。服务端显式使用 NioServerSocketChannel 的 boss 处理接收子连接，单 accept 读批上限为1，进入 worker 注册之前取得同一实例的连接数槽和 8216 B 读/头包络，拒绝未注册 child 时就地关闭。正常连接在固定 pipeline 清除接收者及相应读责任后归还连接许可。注册 Promise 的监听器在提交前安装，使用 ImmediateEventExecutor，避免 worker 拒绝注册后清理仍依赖该 worker。关闭封闭入口，先终止 acceptor 再终止 worker；待注册连接进入回调时复核关闭，具体角色残余及关闭窗口仍依后续验证。

FrameReceiver 对24 B头及同批首字节期限负责。头验证通过后 FrameAdmission 同时要求共享槽及实际长度字节许可，才分配精确数组。FrameLease 保存唯一责任，正常返回 true 的短后继入口取得该责任；拒绝或抛错立即归还，已交接帧可由后继持有到连接关闭之后。Netty 输入 ByteBuf 在同步读取退出时释放。当前保留固定头状态、最多一个部分帧和一个有效定时任务。真实 TCP、每个拆分点、16 MiB边界、定时及注册拒绝证据见[任务 §3.1](../04-development/tasks/D2-NET-网络与协议实施任务组.md#31-实施与验收)。有限发送接管见 §8.2，实例集成额度由 D2-SER-05 验证。

### 8.2 D2-NET-03 实施接口

`WriteAdmission` 同时约束共享写槽与实际字节数，从准备一直覆盖到 Netty 释放。对仍持有编码体的 `OutboundFrame`，`TxMailbox.prepare` 先取得目标许可再分配精确未池化 direct 缓冲，复制期间源和目标同时计量。准备结束归还源，返回绑定连接的 `PreparedWrite`；准备者关闭未移交帧时归还目标。准备、复制与释放均在接管锁外。

`TxMailbox.attach` 在活跃 NIO 连接的 EventLoop 固定最前的内部 handler。接管顺序为 mailbox 锁、准备帧状态、局部资格检查、最终 Deadline 采样和固定环形队列发布。已提交的责任由队列负责，调用方退出共同协调边界后调用 `requestDrain`。发送流程合并唤醒，以 16 帧或 1 MiB 的短批为上限，首帧可独占一批，通道可写事件触发继续发送。

drain 取得帧后，通过最前的 context 写入和 flush，将唯一引用交给 Netty。不可取消的内部 promise 在 Netty 释放引用后结算。账目只有在确认引用计数为零且字节许可成功归还时才恢复写槽。关闭或唤醒失败清除尚在队列中的责任，已交接帧由 Netty 完成或随实际 Channel 关闭释放；释放不确定时保留责任账目并暴露对应结果。Netty 4.2 的相关实现见 [ChannelOutboundBuffer](https://netty.io/4.2/xref/io/netty/channel/ChannelOutboundBuffer.html) 和 [AbstractChannel](https://netty.io/4.2/xref/io/netty/channel/AbstractChannel.html)。

局部物理结果供未来角色协调者关联身份，调用终态仍由 G1 裁决。实例组合接纳、生命周期门闩、连接代际及关闭残余仍依 G1/G3 和 D2-SER-05。实际结果见[任务 §4.1](../04-development/tasks/D2-NET-网络与协议实施任务组.md#41-实施与验收).
