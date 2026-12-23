# 单调截止、停止与生命周期资源责任实验

**D1-05 T1～T4 · 2026-12-23 · Java21.0.10 / Maven3.9.14 / Jackson Core 2.21.10**。输入 [53ab5a8](https://github.com/fcj0633/span-rpc/commit/53ab5a8d1690f4ceb5f9b0974c745fe0643aa18d)。关联 [05 时间与生命周期基础设计](../../../../03-design/05-时间与生命周期基础设计.md)及 [D1-05 实施任务](../../../../04-development/tasks/D1-05-时间预算与生命周期基础.md)。候选隔离研究，验证基础值和实际 JDK/载体反例。

## 文件与运行

| 文件 | 用途 |
|---|---|
| LifecycleProbe.java | T1 可控单调时间，T2 受限载体停止/调度延迟，T3 六状态/启停身份，T4 物理资源及回滚责任 |
| run.ps1 | 自脚本路径定位工程，复用已有 Maven 实验依赖 classpath，编译生产 core 源码及探针，使用 -Xmx64m 执行 |

运行命令（仓库根目录，也支持从其他工作目录调用脚本）：

```powershell
& docs/05-testing/experiments/lifecycle/deadlines-and-resource-ownership/run.ps1
```

临时产物在 target。探针 Deadline/Lifecycle/CloseRequest/CleanupReport 为独立候选，使用真实核心 Operation、BoundedInput/BoundedSink、ByteCapacity 及既有错误分类，未新增生产依赖。

## 实验记录

| 分组 | 实际操作及预期 | 实际观察 |
|---|---|---|
| T1 | 控制负起点、Long.MAX_VALUE前500000ns起点并跨符号回绕，恰好/前后截止，1000个随机起点/余量，同一 clock 一次采样最短共享等待，跨 clock 非法，最大int毫秒/0/负值、非法倒退 | 1000随机对照通过，直接绝对值比较的提前到期反例成立，正常差值仅在真实截止到期；共享物理建连期限保持原起点，跨源拒绝，最大int毫秒合2147483647000000ns |
| T2 | 实际 BoundedSink 已取得容量后推进可控 clock 至截止；BoundedInput 的撤销布尔值；StopCheck 异常；单线程真实 ScheduledExecutorService 被 latch 占用，Fake clock 达截止，定时回调尚未执行 | 输出中途 STOPPED、已取得容量归0，输入停止及 Operation 首失败锁定通过，异常 checker INTERNAL。回调被阻塞期间，最小候选判断在恰好截止返回 TIMEOUT，已有结果仍保留；解除 latch 后回调才执行 |
| T3 | Created、Starting、Running、StartFailed、Closing、Closed；正常启动、失败、超期及 close 中止、重复/迟到、错身份、固定关闭报告；真实线程池4个启动请求/4个关闭请求，所有状态访问由测试外部 monitor 串行化 | 单一启动成功；所有4个关闭请求共享同一 Deadline 且仅1个owner；follower不能提交报告，已定报告/启动成功保留，关闭中迟到启动不发布。超期先达成后关闭形成 TIMED_OUT 且无额外失败清理 |
| T4 | 逆序回滚 fixture 一项释放失败仍处理其他项，外部共享资源仅解除关系；真实单线程 executor 的任务忽略中断，Future.cancel(true)、shutdownNow、awaitTermination(20ms)，测试 latch 再解除，迟到创建清理 fixture | 回滚记录顺序 second/first，失败后仍处理独立项，外部对象关闭计数0/关系解除1；Future已done但实际任务仍占1、有限等待未终止，解除后实际归0，既定残余报告仍1；迟到取得资源仅释放一次 |

实际输出：

```text
T1: signed wrap, 1000 random origins, exact cutoff, shared wait minimum, max millis, cross-clock rejection
T2: actual bounded output/input STOPPED, failure latched, held=0, bad checker INTERNAL; delayed timer boundary reproduced
T3: six-state paths, start timeout/abort, fixed close/report, 4 start candidates one accepted, 4 close callers share deadline, one owner (external lock)
T4: reverse rollback continues after release error; shared relationship only; cancelled future still held=1, eventual actual=0; late acquisition released
D1-05 T1-T4 PASS (isolated candidate)
```

现有主工程 mvn -B -ntp clean verify 已回归119项全通过（0失败、0错误、0跳过）。

**适用范围。** T1 是可比较半周期内的差值实验，配置上限及采样同源契约另在设计固定。T2 使用实际载体但终态判断是顺序最小示例，假时钟与真实调度器配合只是迟到回调反例。T3 是调用者序列化访问的基础状态及身份实验，不证明真实业务开始、角色接纳或发布的原子性。T4 的回滚/共享身份及迟到创建为局部 fixture，JDK取消和等待为真实线程实验，20ms 仅是小窗口反例的测试参数，不是生产关闭时间、性能结果或对外 SLA。真实 Netty/Nacos、G1/G2/G3、完整 ACC/PERF、生产 TL-A01～08 与历史 JMH 尚未执行。


## 生产实施后的复验（2026-12-23）

在 D1-05 基础实现完成后，原 T1～T4 顺序复验通过。生产 JUnit 新增18项，含真实 JSON DTO getter 后截止检查、实际容量归零、时钟回绕与并发启停身份、线程真实退出及固定报告。核心及根工程137项全部通过。详细结果及适用边界见 [D1-05 实施验收](../../../../04-development/tasks/D1-05-时间预算与生命周期基础.md#5-实施与验收记录)。实验保留其原候选模型及历史证据。
