# V2-03 方法级多视图与准备事务实验

关联 [D1-V2](../../../../04-development/tasks/D1-V2-序列化验证.md)、[06F 方法计划设计](../../../../03-design/06F-方法级多视图与计划准备设计.md)及 [02 §7](../../../../03-design/02-服务身份与方法模型.md)。验证 RPC-02～05、SVC-02/06/07、PRO-06、NFR-01/17/18，局部对应 ACC-02/03/04/06。输入基线 94dc92fa233e18b1caf66a6f675082de10b34dae。

## 1. 目的与执行

在真实 D1-02 MethodCatalog 上验证同键视图的参数、返回各自的共同声明，检查真实键、已验证桥接入口及混合方法目录。实验使用 V2-02 的 Bean 访问准备与小规模流式读写代码，避免重做绑定实现。只使用可信本地接口。Oracle JDK 21.0.10、Maven 3.9.14、既有 V2-01 POM 的 Jackson 2.21.10，进程堆上限 64 MiB。

- MethodPlanProbe.java：接口、泛型继承测试类型、投影及合并原型、准备事务、代理和绑定对照。
- run.ps1：用真实 core 源码和既有 DTO 探针编译，运行断言。从任意工作目录调用均以脚本目录定位。

从仓库根目录执行：

```powershell
& docs/05-testing/experiments/serialization/method-plan-resolution/run.ps1
```

## 2. 判据及实际结果（2026-12-21）

| 组 | 操作及预期 | 实际 |
|---|---|---|
| M1 | Raw/Typed 父接口互换，参数与返回选 List<Long>；Split 两视图互补，各槽来源是真实声明 | 通过。Split 无完整单视图；逐槽合成 List<Long> 参数和 ArrayList<Long> 返回 |
| M2 | raw 子接口覆盖 typed 后只剩 raw；单独方法变量缺确定形状；RawCell 通过 unchecked 成为 Cell<Long> 的协变返回候选 | 全部受控拒绝合并，原因分别 parameter、return、return（RawOverride、Unchecked、MethodVar） |
| M3 | raw Cell/Cell<Long> 与 List[]/List<Long>[] 成对视图；验证同擦除 raw 别名规则是否可推广 | 两种均可收敛完整形状，属于待负责人确认的扩展候选，未绑定数据 |
| M4 | Wide/Narrow 双亲互换，8 个返回：upper、lower、collection、object、number、array、bean、any | 8 个合并一致。分别为 ArrayList<Long>、List<Number>、ArrayList<Long>、String、Long、Batch<Long>[]、Batch<Long>、List<String> |
| M5 | List<? super Integer>/List<Integer>；人为构造错误实参的 List<String>/ArrayList<Long> 及嵌套不变性反例 | 下界正例通过，两个错误投影均拒绝；反例以 TypeShape 输入验证比较器，非合法同键 Java 声明 |
| M6 | List<Number> 合并虽成功，闭包仍不支持 Number；LinkedList<Long> 窄返回、List<Long> 宽返回 | 两个方法均 Unsupported；不回退宽返回；ArrayList<Long> 与宽 Collection<Long>、通配符宽返回构成 Ready |
| M7 | 祖先 Generic#bridge(Object)、真实 Bridge#bridge(String)、编译器 bridge；继承 Bounded<T> 特化与 String 重载；Generic<String>/Concrete 两个真实不同擦除键 | bridge/祖先只映射到目标；伪造 bridge wire key 不存在。Bounded 的祖先仍指向 CharSequence 擦除键。两个真实键的 Roots 相同但条目独立 |
| M8 | 两种父接口顺序分别构造 JDK Proxy，raw 与 typed 调用正确元素；raw 传 String 失败 | 每组两次业务调用成功，错误元素在调用目标前被拒绝，目标计数仍为 2 |
| M9 | 协变 Batch<Long> 多层投影后，以窄返回的 DTO 访问索引读写，核对继承 Long 与新增 version 字段 | 通过；值 42L、version=v1 保留 |
| M10 | Mixed 准备八个条目，含两个不支持、void、多参数、变参；default 不进入目录；不同目录分别准备；Broken<Long> 的属性含不支持的 Object，失败根还含已发现的 Cell | 6 Ready / 2 Unsupported；3 个完整 DTO 形状共享一份索引；失败局部暂存未合入；独立索引的 Batch<Long> JSON 参数/返回恢复通过；异目录 ServiceMethod 不能查本目录计划 |
| M11 | 投影精确工作预算与少一项；全不支持；整体预算用尽；在一个成功方法后注入内部错误 | 101 个探针逻辑工作单位通过，100 拒绝。后三种均抛出异常、无返回的部分目录 |
| M12 | 四个线程共享冻结目录，400 次本地 Ready 与远端 Unsupported 查找 | 全部通过 |

运行退出码 0。核心输出包含：

```text
RawOverride rejected parameter
Unchecked rejected return
MethodVar rejected return
projection exact work=101, one less rejected
declarations, projection, bridge and distinct keys passed
two proxy parent orders, raw wrong-element rejection, covariant DTO field retention passed
mixed 6 ready / 2 unsupported, rollback, independent JSON roundtrip, 400 concurrent lookups passed
```

## 3. 实验范围及局限

探针只覆盖测试中需要的 List/ArrayList、Cell/Batch/Broken 及少数标量，关联 06B/06D 的完整种类准入仍需生产验收。M4、M7、M10 中数组、多参数、primitive 与 void 主要验证计划形状和选择，数据层复用既有探针。M8 用固定单参数 JDK Proxy 加本地反射模拟调用；没有实际连接、帧、生命周期或统一错误码。M9 使用已准备的窄返回槽，未执行真实提供者方法。并发只证明固定目录的并行只读查找，未证明发布、关闭竞争或全实例容量。

工作量 101 是当前实验算法对 bean 协变例的逻辑计数，非耗时或生产限额；投影与 DTO 探针分别计量，尚未合成一个真实总预算。未实现一般化 Java 类型推断、非静态 owner 投影、类加载器/模块边界、所有集合、完整 wildcard 组合或准备资源账目。实验未执行 JMH 或正式 ACC/PERF，当前阶段主要比较一次性准备的算法复杂度。正式准入、失败时点及 raw 别名范围由负责人评审，V2-04 仍须补充过程保护证据。
