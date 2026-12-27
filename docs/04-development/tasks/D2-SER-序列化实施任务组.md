# D2 序列化实施任务组

2026-12-22 · 需求1.10 / Java21 · 输入 [648f810](https://github.com/fcj0633/span-rpc/commit/648f810bdf62091c56a5aa4b04d2e840861c4c8d)。按 [06H 综合实施合同](../../03-design/06H-序列化实施合同与准入评审.md) 和 [设计准入规则](../../03-design/00-详细设计计划.md) 拆分 D2 序列化任务。D0-01、D1-01/02 已有生产模型；D1-V2-01～04 局部研究、V2-05 评审建议已形成，负责人已确认按推荐进行。D2-SER-01/02/03 已通过生产局部验收，后续任务依各自证据与明确实施授权推进。各任务的验证门槛独立，真实跨模块风险仍按 [共享合同](../../02-architecture/08-跨模块关键合同与验证门槛.md)。不修改需求、优先级和 ACC/PERF 编号。本文件是任务分工及进入/退出判据，不复制详细设计。

## 1. 顺序与依赖

```mermaid
flowchart TD
    V["V2-05 对应合同评审及实施授权"] --> T1["D2-SER-01 可信方法计划与类型准备"]
    V --> T2["D2-SER-02 单次预算与受限载体"]
    T1 --> T3["D2-SER-03 JSON 双向业务值实现"]
    T2 --> T3
    T3 --> T4["D2-SER-04 错误体、替换合同及角色装配验证"]
    F["D1-03 错误、D1-04 配置、D1-05 时间"] --> T4
    T4 --> T5["D2-SER-05 协议及真实资源集成"]
    G["D2 帧、V3、G1/G3 与所需终态/生命周期"] --> T5
    T5 --> I["D3/D4/D5 真实分派及双 JVM 验收"]
```

01 与02是相互独立的本地机制，可按一次一任务顺序逐个提交；无须因无关的 Netty 风险阻塞它们。03 在确定库版本、类型合同及本地机制后完成统一 JSON 值绑定。04 依赖真实错误模型及配置/停止合同，05 需要实际网络、任务和资源协调。D1-03/04/05 与可独立的 G1～G3 工作按首批计划推进。Q7 所发现的目录前置泛型展开缺口已由 [D1-02A](D1-02A-可信方法目录有界准备补强.md#5-实施与验收记录) 补强并通过局部验收，D2-SER-01 的 model 前置条件已满足。后续角色目录发布还需通过对应 codec 与实例接纳验证。

| 任务 | 入口准入 | 预计交付 | 完成范围 |
|---|---|---|---|
| D2-SER-01（局部验收通过） | 负责人确认06H §2～4及准备限额，D1-02A 已验收，已明确授权编码 | MethodPlan/BeanIndex、PlanEntry、统一准备预算、属性描述和本地测试已交付 | 独立类型与元数据合同，真实值转换留03 |
| D2-SER-02（局部验收通过） | 负责人确认06H §5/7 局部预算、载体及所有权方案，已明确授权编码 | StructureLimits、Operation、限长输入输出、实际容量许可及配额失败测试已交付 | 独立载体与预算，实例接纳留相应任务 |
| D2-SER-03 | 01/02 通过，固定生产实验版、确认值/词法及 Reader 方案 | Jackson Core 请求/返回值完整读写机制、类型矩阵、库暂存补证 | 核心内部默认业务体局部验收通过；真实实例资源与全模块验收仍依后续门槛 |
| D2-SER-04 | 03 通过；D1-03/04/05 适用合同已就绪 | BodyCodec 全六向、受控 ErrorBody、组件装配/替换测试 | 中立替换合同及组件失败，实际网络仍留05 |
| D2-SER-05 | 04 通过；实际 D2 帧与 V3/G1/G3 适用合同已证，D3/D4 所需责任清楚 | 真实载体与资源接纳映射、容量/恢复/终态协作测试 | D2 协议及序列化相关真实局部验收，系统端到端另按计划 |

## 2. D2-SER-01 可信方法计划与类型准备

**依据与边界**　RPC-02/04、SVC-02/06/07、NFR-17，ACC-02/03/04 子集；06H §2～5.1、7.1、9及06B/06F。仅依赖 D1-02 现成 model、JDK 和原测试依赖。

**交付与操作**

1. 在 codec 内建立 PrepareLimits、PlanPreparer、MethodPlan、PlanEntry、PlanFailure、BeanIndex/BeanAccess 及必要有限类型分类、替换与投影。沿现有目录、Class 身份、完整 TypeShape；按单方法事务共享索引、整体一次冻结。
2. 实现统一准备计量及明确诊断。实际候选比较/散列、冻结和闭包数据结构的工作点须覆盖设计口径。使用 D1-02A 已补强的可信目录，复核目录与 codec 准备预算的组合，以及合法目录在计划准备阶段的累计计量。
3. 不在准备期调用 DTO 业务访问器；采用公开 MethodHandle，验证固定元数和实际可访问性。明确普通类准入和可见冲突元数据诊断。

**最小验收**

| 用例 | 通过标准 |
|---|---|
| 单/多视图、父顺序、协变、raw/typed、真实重载、桥接 | 使用同目录真实签名，各入口计划一致；合法不同键独立 |
| DTO 公共继承、泛型、递归、静态成员/owner、访问及注解 | 完整形状正确，属性名称/次序/槽准确；歧义、非公开、资源类及未证明形状按已批准约定处理。Q1～Q4 正反例保留 |
| 不同 ClassLoader、命名模块导出/定向导出 | 名称相同仍隔离计划，按确定公共访问合同处理；不深反射 |
| 普通递归、增长/指数增长；深、宽、大量属性 | 按统一预算检查逻辑展开，恰好成功/少一拒绝；256属性/4096形状候选在实际覆盖点测量，不以小夹具代替 |
| 混合接口及整体故障 | 单方法失败仅丢该暂存，其他 Ready 复用完备闭包；目录预算/内部异常不返回部分索引；全部不支持按已确认失败时点 |
| 并行读取、独立目录 | 冻结元数据不串用，不存在全局业务实例缓存 |

命令为 mvn -pl span-rpc-core -am clean test 及相关 V2-02/03/04/Q 探针；根工程 clean verify。输出实际用例、失败位置、准备工作和实现诊断。核心代码只提交本任务，不引 Jackson、不修改帧或代理。不通过的合法声明保留反例，回到06H评审，不能临时放开/缩减类型合同。

### 2.1 实施与验收记录

2026-12-22，负责人明确授权 D2-SER-01，输入基线 [71b7b5a](https://github.com/fcj0633/span-rpc/commit/71b7b5a892e2c17f41dbe827991edc6ba7fb9a6f)，master 工作树干净，Oracle JDK21.0.10、Maven 3.9.14。按06H §2～4、5、7.1和06B/06F执行已确认的类型候选。新增 core 的 codec 包，依赖现有 MethodCatalog/ServiceMethod/TypeShape 及 JDK。

- PlanPreparer 一次准备共享 PrepareBudget，MethodMerge 逐槽选取实际完整声明，ShapeResolver 负责有限泛型替换、祖先环境及协变投影。ValueTypes 分类先于普通 Bean 准入，并核对固定恢复类对真实擦除槽的兼容性。
- BeanPreparer 使用公开有效访问器、声明位置桥接证明、可见注解冲突检查及 publicLookup 固定元数句柄。BeanAccess、PropertySlot、BeanIndex、MethodPlan 为冻结只读元数据，准备不调用业务访问器或构造器。
- 每个方法独立暂存闭包；明确 Unsupported 丢弃其新增 Bean 元数据，失败尝试继续占用统一预算。成功方法共享完整闭包，整体失败（PREPARE_LIMIT/INTERNAL/NO_READY）无返回的部分计划。结构键表以预检后 hash 分桶，每个实际形状比较先扣双方逻辑树；冻结后仅保留不可变桶，不持有预算。
- PrepareLimits 默认 64/4096/256/65536。当前递归实现接受深度1～64的小限额测试输入，其他计数可用零测试拒绝。StructureLimits 仅交付约定的不可变值合同供静态属性名称校验（含零文本边界），单次 Operation、输入输出及实例配置仍分别在02及D1-04完成。

| 局部验收 | 操作、实际结果及证据 | 结论 |
|---|---|---|
| SER01-A01 多视图及真实键 | PlanPreparerTest 验证 Split 双父顺序、raw/typed DTO及数组、协变投影、上下界、Collection/Object/Number宽返回、独立真实重载和桥接别名；不变性、raw覆盖、unchecked、唯一不支持窄返回受控拒绝。全部八种基本/包装类型、String、Enum、数组、八种集合声明准备成功，非法 Map 键、方法变量、Void、通配符独立拒绝 | 通过 |
| SER01-A02 DTO 属性及递归 | BeanPreparationTest 验证12种正常继承/桥接/默认访问器组合，实际句柄构造/读写正确，明确属性歧义、泛型遮蔽、raw父类、非静态owner、资源族、公开实例字段、record、私有构造和可见 Transient 拒绝。URL/id 精确顺序及查找、静态字符限额3通过/2及0拒绝，准备调用计数0。Node、自/互递归及交替实参闭包具备完整回指；线性及指数增长在默认预算下整体 PREPARE_LIMIT | 通过 |
| SER01-A03 类加载及模块 | PreparationBoundaryTest 真实编译并加载同名类，两独立加载器的 Bean 形状不等、计划和外来 Method 不串用；隔离依赖中本地模拟 Jackson 注解及直接组合标记可见时拒绝，缺失注解依赖时允许对应普通 Bean，重现 Q2 的可见性限制。真实 JPMS 模块无条件导出包准备成功，定向导出及未导出包均 ACCESS 拒绝；真实缺失 getter 类型依赖在已有成功方法后触发 INTERNAL，未返回部分目录 | 通过 |
| SER01-A04 累计及组合预算 | 同目录测量 Mixed、WideFirst、DTO Api，实际工作711/1409/3591（一次最终 core 测试），以测得值恰好通过且剩余0、少1整体拒绝。形状深度4通过/3拒绝，失败形状计数1拒绝/2通过；真实 TypeVariable 同 hash 不同键的两次结构比较均计量。实际编译256属性 Bean 消费9318工作单位通过，257属性拒绝。真实12层二叉泛型闭包4095个 Bean 形状加1个 String，在测试 work=100000000 时消费40313943、maxShapes=4096通过/4095拒绝；默认65536先触发工作拒绝。工作量随实际排序比较次数可能小幅变化，恰好/少1以同一目录测量值为准 | 通过 |
| SER01-A05 事务及并发 | 混合接口失败方法新增的 Broken、Orphan、Cell<String> 均未进入已冻结 BeanIndex；成功 Cell<Long> 计划共享唯一索引，void、多参数、变参正确，原目录真实键逐项保留。全部不支持 NO_READY，整体故障后合法目录重新准备成功，400次四线程并行只读正常和不支持查找通过；独立准备索引不共享且冻结集合不可修改 | 通过 |
| SER01-A06 回归及构建 | Core 与根工程 52项 JUnit（原37项及新增15项），0失败/0错误/0跳过；V2-02 P/G/B/C/T/H/R、V2-03 M1～M12、V2-04 R1～R5、Q1～Q7 脚本全部退出0。根工程4模块 SUCCESS，原两个空 JAR 警告保留 | 通过 |

生产测试位于 span-rpc-core/src/test/java/edu/swu/fcj/spanrpc/codec 的 PlanPreparerTest、BeanPreparationTest、PreparationBoundaryTest。最后一组使用 JDK JavaCompiler 实际编译属性数、泛型闭包、隔离类加载及命名模块 fixture；不引生产第三方依赖。历史 Q3 相等、Q5 逻辑 EOF、Q6 库诊断以及 R2～R5 的结果仍属独立实验，生产业务值转换由03继续验证。

实际执行 mvn -B -ntp -pl span-rpc-core -am clean test、mvn -B -ntp clean verify，以及 docs/05-testing/experiments/serialization 下 dto-property-binding、method-plan-resolution、resource-budgets-and-codec-replacement、contract-review-boundaries 的 run.ps1。

局部验收通过。4096 是不同尝试形状的独立上限，默认工作65536对复杂闭包通常更早生效，高工作测试值仅用于隔离形状上限的真实测试。model 与 codec 各自显式工作上限65536，组合计量上界131072；实际 JDK 反射内部分配、字符串及整数键集合操作、真实实例元数据保有量和 CPU/堆包络仍需相应阶段验证。未执行生产 JSON、Operation、真实传输、全实例容量、完整 ACC/PERF 或 JMH；V2/REV-074/075、AR-01～03仍按原门槛。下一任务 D2-SER-02 依已确认的06H §5/7及独立授权实施。

## 3. D2-SER-02 单次预算与受限载体

**依据与边界**　PRO-06、RES-02～04、RPC-04、NFR-18，ACC-06/19 子集；06H §5.1/5.2/7 及06G §5～7。JDK-only 局部机制，与 PlanPreparer 可分开完成。真实实例接纳及时间/终态尚未放行时使用有限本地测试配额与可控停止信号。

**交付与操作**

- StructureLimits 不可变，Operation 单次独占，D/E/N/文本/数字、祖先身份、checkpoint，以及有界失败诊断。
- 受限输入只读当前体段，有界 OutputStream 实现初始容量与几何增长、复制前边界及容量检查、有效段封存。最小局部配额合同快速接纳且唯一归还，不建立通用池化系统。
- 明确借用流与所有者关闭责任；局部工作任务异常、停止、后继满时不返半成品。

| 用例 | 通过标准 |
|---|---|
| 组合逻辑预算、Map/byte[]、祖先 | 恰好与少一值/深度/元素、预检不重复扣减、共享无环值重新计量、循环清理 |
| 输入切片、B 字节、批量写入、整数边界 | 偏移范围有效，无越界读取，超长块在复制前拒绝 |
| 输出增长及零/小/大容量 | 小消息按实际容量持有，新旧数组接纳12288/12287对照；增长与分配失败恢复真实配额，不默认复制 trim |
| 禁止提前发布、封存/关闭异常 | 仅完整关闭成功的结果可交接，错误/停止后无部分内容 |
| 反复拒绝、并发配额及局部停止/交接 | 取得/归还一次，已领取停止在退出前持有，后继满由前序清理；增长与取消组合的实际资源证据 |

运行模块测试、R3/R4、根工程 clean verify。不得把本地测试账本、模拟槽数或32KiB模拟工作区作为生产实例保护结论。真实 Executor/ByteBuf、D1-05 时间及终态由04/05对接。

### 3.1 实施与验收记录

2026-12-22，负责人明确授权 D2-SER-02，输入基线 [d645f8a](https://github.com/fcj0633/span-rpc/commit/d645f8a751dc0a7d3f41fcbd150a6ebc76be5c32)，master 工作树干净，Oracle JDK21.0.10、Maven 3.9.14。沿用01的 StructureLimits 值合同，按06H §5.1/5.2/7 和06G §5～7 新增 JDK-only 局部生产机制。

- Operation 单方向独占消费 D/E/N/C/L，子值预检不扣 N，已消费 N 不退。编码仅使用当前祖先 IdentityHashMap，与用户 equals/hashCode 无关。CodecFailure 以固定原因、六个方向和至多16层本地索引诊断表达失败；StopCheck 接入可信外部推进许可。首个失败后禁止继续推进，finally 仍可恢复已进入深度、路径和祖先；成功交付前核对作用域全部恢复。
- BoundedInput 只借用已接纳 backing 的业务段，物理 EOF 与 remaining 可复查，借用流 close 不释放外层 backing；核心 close 清除当前段引用。BoundedSink.encode 由核心工作者调用，写入回调负责正常完成适配器自身 flush/close，成功返回并通过 Operation 完成检查后才建立唯一 SealedBody。异常、停止、超限或未恢复作用域时释放当前持有容量且不返回结果。
- ByteCapacity 提供快速接纳及唯一 Reservation；OwnedBytes 将实际数组与许可关联。初始容量 min(B,4096)，增长 next=min(B,max(required,2L×cap))，先取得完整新许可，检查停止，再分配及复制有效 used。成功交换后旧引用先清除再归还旧许可；分配或停止失败回滚已经取得的新许可，外层清理旧容量。SealedBody 保留实际 capacity 及有效 length，当前持有者只在真实使用期间借用只读视图，close 竞争仅一个胜者摘除所有权，实际归还在短同步区之外完成。归还异常报告 INTERNAL 并保留提供者实际残余账目，避免盲目重复归还。测试使用有限本地账本及受控停止信号，真实接纳协调仍由后续任务实现。

| 局部验收 | 操作、实际结果及证据 | 结论 |
|---|---|---|
| SER02-A01 组合结构预算 | OperationTest 使用参数向量→两对 Map→3字节数组，读写方向 D=3/E=3/N=9 恰好通过，D=2/E=2/N=8 分别拒绝，未消耗的预检不扣值。零文本/数字/元素边界、Integer.MAX_VALUE 剩余值、负数输入、当前祖先身份循环/共享无环值重复计量、停止后计数不退、16层有限诊断及作用域恢复均通过 | 通过 |
| SER02-A02 受限输入及物理边界 | CarrierTest 真实8字节 backing，offset2/length4，精确读取10/20/30/40，周围字节不可取得；零长、EOF、批量写入越界、Long.MAX_VALUE skip、Integer.MAX_VALUE 偏移及增长算术边界通过。借用 close 及核心段 close 后原8字节账仍由外层持有，实际释放后归零。停止后不再推进读取 | 通过 |
| SER02-A03 输出及增长 | 75字节有效输出保留4096字节容量；1MiB 满载保留1048576，增长峰1572864；4096→8192 实际重叠12288通过，12287拒绝且分配次数仅1、峰4096。真实内容完整，封存只读、无 trim，零容量无需正数许可，超长写块先拒绝且即使回调捕获 LIMIT 也不能返回结果 | 通过 |
| SER02-A04 异常及封存 | 初始/增长分配故障与注入 OutOfMemoryError 后实际已取得许可归零，致命错误继续传播；取得许可后停止拒绝分配，适配器 flush/close 抛错、停止、作用域未恢复均无封存结果。旧许可释放及封存后释放失败保持提供者残余，禁止重复归还；主要 IO 原因保留并附固定清理诊断，模拟私有异常文本未进入对外异常消息 | 通过 |
| SER02-A05 并发及真实局部归属 | CarrierConcurrencyTest 阻滞扩容时停止仍持有12288，工作者退出后二者实际归零；2个阻塞工作者8192满载拒绝第三项，停止者退出及另一封存持有者实际关闭后恢复。后继队列满时前序释放自身，已转移者保持容量。并发 close 只调用供应者归还一次，阻塞的归还完成前仍占4096。实际封存体400次交接/取消竞争（最终根工程验证385/15，以调度为准）全部归零，四线程400对失败/正常转换累计800次许可均归还，实测峰16384 | 通过 |
| SER02-A06 回归构建 | Core 和根工程71项 JUnit（原52项、新增19项），0失败/0错误/0跳过；V2-04 run.ps1 全部退出0，R3/R4 原判据及R1/R2/R5复验通过；根工程4模块 SUCCESS，原两个空 JAR 警告保留 | 通过 |

生产测试位于 span-rpc-core/src/test/java/edu/swu/fcj/spanrpc/codec 的 OperationTest、CarrierTest 和 CarrierConcurrencyTest。实际执行 mvn -B -ntp -pl span-rpc-core -am clean test、mvn -B -ntp clean verify 及 docs/05-testing/experiments/serialization/resource-budgets-and-codec-replacement/run.ps1。局部队列、配额、分配异常及停止控制均为明确测试输入，所有读写及增长/清理使用实际生产载体。

局部验收通过。D2-SER-03 已具备可信类型及单次转换/载体前置机制，仍需按其任务在引入 Jackson Core 当日核对候选版本和安全公告、验证共同值合同及固定库/恢复值包络。实际 BodyCodec 六向装配、协议分支、队列与 ByteBuf、真实时间/终态、实例总体容量、完整 ACC/PERF 继续按原门槛；本次未执行上述生产集成或 JMH。

## 4. D2-SER-03 默认 JSON Codec 业务值

**依据与边界**　PRO-06/07、RPC-03～05、NFR-01/18，ACC-03/04/06/19 的模块局部场景。01/02已通过，负责人批准06H §2～3、5～7的值/结构与版本候选。D1-03 未就绪时先完成内部业务值六向中的参数/正常值四向机制，不以占位 ErrorBody 或假协议标完整 BodyCodec。

**交付与操作**

1. 仅此任务开始引入已确认的 jackson-core 固定版（实施当日再次核对依赖发布/安全公告）；无 Databind/annotations 生产依赖。按06H §6.1工厂设置及首版严格 Reader，关闭借用底层流自动关闭。
2. 共享一个可信 shape 的递归值入口，按已确认类别实现精确数值、字符串、枚举、普通/泛型数组、Base64、List/Set/Map、DTO、参数向量及正常结果。先做标量及精确向量，再做容器及 DTO，同一任务中完成组合保护闭环。不得只在结束时检查大小、二次访问 getter 或借用无界对象树。
3. 运行06D型矩阵、06B属性矩阵、06E输入表示及06G异常/资源验证。增加最大文本/字段名、刚超限文本、嵌套/装箱/分段/Base64、重复故障、并发共享工厂的生产实现层容量观察。固定实现源码加运行证据提出 S_library、R_values 的保守分项包络及保护方式；若不能证明，调整实现或限额候选并重新评审。不能选择一个未经验证的常数。

| 用例 | 通过标准 |
|---|---|
| 全 8 基本及包装、极值、有限浮点、负零、String/char、Enum | 逐位/值/类型核对；非规范、越界、非法 UTF-8、null primitive、错误包装、未知常量明确拒绝 |
| 数组、Base64、8集合声明、Map特殊键、DTO 继承/泛型 | 声明数组类、逐项类型与数量正确；null/empty不同，重复、奇数项、错子值与非规范 Base64 拒绝 |
| 真实方法计划的零参、多参、变参、协变返回、Unsupported | 有序请求向量及合法 VALUE 对应本地声明；错误数量不恢复额外值；void 仅控制分支 |
| DTO 属性、对象循环、访问异常、Q3/Q5/Q6 | 每个出现位置只访问一次，缺失/未知/重复拒绝；Set 恢复重复失败、无尾随根或半成品；模拟敏感标记不得经异常/日志对外转发 |
| 组合限额及实际内存路径 | D/E/N/B、文本、分配/关闭恰好及少一；有界读取/写入，记录构造/分配、暂存及故障恢复实际证据 |
| 并发及共享只读工厂 | 正常与故障独立，操作状态不串用；已知资源实际回收后正常请求恢复 |

执行 mvn -pl span-rpc-core -am clean verify、依赖树、既有 V2-01～04与Q 实验及生产模块测试。历史 JMH 不作为本任务验收，若必要性能实验另预定参数和对照。真实实例容量及 ByteBuf 仍待集成，禁止提前开放默认角色运行或以测试配额替代生产配额。

### 4.1 实施与验收记录

2026-12-22，负责人明确授权实施，输入基线 [ae7b3ac](https://github.com/fcj0633/span-rpc/commit/ae7b3acd97d78089e1b38f8ccb2b9d898e598253)，Java 21.0.10、Maven 3.9.14。使用上一阶段的真实 MethodPlan、BeanIndex、Operation、BoundedInput 和 BoundedSink。生产增量集中于 codec/json：JsonValueCodec 提供四向入口及共享配置，JsonScalars/JsonBinary 实现精确标量，JsonValueReader/JsonValueWriter 按可信形状流式恢复/写入。复用原有类型分类与安全异常清理逻辑。

版本复核：固定 Jackson Core 2.21.10（[2.21 LTS](https://github.com/FasterXML/jackson/wiki/Jackson-Release-2.21)、[补丁发布](https://github.com/FasterXML/jackson/wiki/Jackson-Release-2.21.10)），核对官方 [安全公告](https://github.com/FasterXML/jackson-core/security/advisories)，包括长字段名称散列碰撞 [CVE-2026-142547](https://github.com/FasterXML/jackson-core/security/advisories/GHSA-qfgh-52x5-cx93)，Reader 名称限制、非法 token 和数字正则修复均已包含。实际依赖树确认生产仅 Core，Databind 仍仅实验测试使用。工厂通过严格 REPORT Reader、拒绝 BOM、禁用名称驻留/规范化、自动关闭借用载体及跨操作 recycler 复用实现既定路径。源码审查与实测补证见 [06G §6.3](../../03-design/06G-序列化资源保护与替换机制设计.md#63-d2-ser-03-固定生产路径的分项包络与证据)。

| 用例 | 实际操作及证据 | 结果 |
|---|---|---|
| SER03-A01 标量与输入 | JsonScalarTest：八类基本/包装、整数极值、300对有限随机浮点位模式/负零、全部 UTF-16 码元、Enum；非法数值、未知枚举、原始代理、过长/截断 UTF-8、BOM/UTF-16/32、1/2/3/7字节短读 | 通过 |
| SER03-A02 容器 | JsonContainerTest：普通/泛型/多维数组、4096字节 Base64、规范填充及尾位、八种集合声明、Map 键和值及重复/奇数项、null/empty、节点与元素预算 | 通过 |
| SER03-A03 方法计划 | JsonBeanTest、JsonContainerTest：真实准备的有序参数、零参/多参/变参、协变/桥接、准确返回类型、Unsupported 准备失败，void 不允许进入 VALUE，槽数及尾随根拒绝 | 通过 |
| SER03-A04 DTO 与失败 | JsonBeanTest：继承泛型、实际类、递归、getter 每次出现一次、完整属性后构造、自然顺序 setter、缺失/重复/未知、循环、访问器敏感异常、Set 等价重复、失败不交付 | 通过 |
| SER03-A05 组合与分配 | JsonCodecResourceTest：D/E/N/C/L/B 边界及少一，深度32/31和64/65，最大65536码元及超一、名称与分段数组、Base64、1 MiB 体段及少一、实际增长重叠、停止和关闭异常；收集库租/还及 JVM 单次分配观察 | 通过 |
| SER03-A06 并发 | 四线程400对正常/故障转换及停止测试，工厂共享、每次 Operation 独立，全部实际 recycler 及容量许可归还 | 通过 |

功能与资源用例新增20项。执行 `mvn -B -ntp -pl span-rpc-core -am clean verify`、`mvn -B -ntp clean verify`，91项测试全部通过（0失败、0错误、0跳过）；依赖树核对通过。实验复验：jackson-type-adaptation 5项 JUnit、json-type-contract-and-limits A/B/C/S/A/K、dto-property-binding P/G/B/C/T/H/R、method-plan-resolution M1～M12、resource-budgets-and-codec-replacement R1～R5、contract-review-boundaries Q1～Q7、utf8-and-byte-array-representation U/B、format-and-mapping-comparison 默认功能检查均通过。实验适配 POM 显式补 Core 编译依赖，以保持复用真实主源码的实验可构建。

真实体段1048576字节在恰好限额下成功、少一拒绝，增长旧新容量峰1572864字节。65536个中文码元生成196610字节，输出峰393216。最大体段路径 recycler 初始租用峰16000字节，单一归还数组最大131072字节；长文本及名称路径观察到60726字节。四线程400对故障/正常及停止的 recycler 回收1202/1202，容量测试401次许可归还后在全额基线恢复。曾观察生成器内部写入失败后重新调用底层 flush，使库的缓冲归还步骤被跳过；关闭 FLUSH_PASSED_TO_STREAM 后复验租还归零，核心继续负责底层载体封存及关闭。固定源码的 S_library/R_values 分项上界和真实路径证据已补入06G §6.3，用参数化容量及数量界覆盖暂存与恢复；运行时布局、真实实例槽位及可信 DTO 浅对象大小需由 D1-04/G3 代入。

**退出结论**　D2-SER-03 生产业务值四向局部验收通过。新的生产适配器内递归深度限定0～64（默认32），词法长度之外对目标数字转换固定≤32字符，覆盖全部已确认规范数值。实际实例接纳、ByteBuf、真实时间/终态、ERROR、完整六向 BodyCodec、受信替代件与端到端 ACC/PERF 继续按原门槛，历史 JMH 未重跑。D2-SER-04 尚需 D1-03/04/05 的适用合同和前置实现；优先开展 D1-03 错误模型设计及对应任务准入。

## 5. D2-SER-04 错误体、替换合同及角色装配验证

**依据与边界**　EXT-01、ERR-01～04、PRO-05～08、TIME/LIFE 适用合同，ACC-04/06/22 子集；06H §5.2/5.3/6.2/7.3。03通过，D1-03错误分类/受控错误字段（[生产模型已通过局部验收](D1-03-错误语义与执行证据.md#5-实施与验收记录)）、D1-04配置快照（[生产模型已通过局部验收](D1-04-基础配置及校验.md#5-实施与验收记录)）及 D1-05 stop 语义（[生产模型已通过局部验收](D1-05-时间预算与生命周期基础.md#5-实施与验收记录)）均已就绪，负责人已授权本任务。实际帧与终态仍由后续独立任务。

**交付**　完成中立 BodyCodec 六入口、错误体无业务计划路径、P0 默认装配及符合合同的测试替代件。核心查根/槽数、B、封存、异常映射及初始化/关闭责任。无 SPI、无真实第二套编码、无动态回退。业务错误、转换失败、资源接纳失败、生命周期及 STOPPED 分开表达，可靠执行证据依 D1-03，错误体失败不可递归生成。

**验收**　正常默认和替代实现使用同一入口；替代件初始化及运行抛错、错实际根、非法参数向量、超长/空输出、未消费输入、关闭失败及并发停止/满容量均按合同；根未成功不可交付；错误体独立且超限拒绝；外层 EOF 无法强制深层语义的 Q5/R2 反例保留，诚实实现必须完成逻辑单根与共同值测试。组件共享外部资源仅解除使用关系，框架自有组件在真实责任结束后释放。运行根工程 clean verify 及依赖树，确认核心中立边界与无 Spring 依赖。正式 ACC-22 的另外两类组件随各模块验证。

### 5.1 实施与验收记录

2026-12-23，负责人明确授权 D2-SER-04，输入基线 [562615b](https://github.com/fcj0633/span-rpc/commit/562615bfd8e540d1e1b958c5449b1d4055b32a62)，master 工作树干净，Oracle JDK 21.0.10、Maven 3.9.14。依据 06H §5.2/5.3/7.3、06G §8、03 §5 和 D1-03/04/05 已实际验收模型。新增 core codec 包 BodyCodec、CodecAssembly，扩展 JsonValueCodec 与 RemoteErrorCode。BodyCodec 六向共用 Operation；CodecAssembly 固定 SerializationConfig，独立准备可信目录，校验本装配的真实方法身份、槽数、根及受限载体，借用组件并统一检查停止。由权威 RemoteErrorCode + ExecutionEvidence 构造固定发送模板；读 ErrorBody 后交给实际关联者映射，转换内部失败仍保留原因/方向，STOPPED 不自行推定超时或未执行。

| 验收项 | 实际操作及证据 | 结果 |
|---|---|---|
| SER04-A01 六向及共同合同 | CodecAssemblyTest，使用 ClientConfig.prepareReference 和 ServerConfig.prepareExposure 各自可信目录，默认与委托型替代件交叉读写、一方自身六向、DTO/集合/空参数/null、固定配置 C64 与 C65 拒绝、不同目录/装配身份拒绝 | 通过；核心共享入口与计划，未引入第二编码 |
| SER04-A02 受控 ERROR | JsonErrorCodecTest：全部11固定模板精确 B/少一、最小 D1/E2/N3/C64/L32、未知合法标识、839 B字面/1927 B转义边界、严格 UTF-8、非法字段/根/尾随、超长和组合限额；替代件错误编码失败仅调用一次 | 通过；输出容量归零，未知码保持 UNKNOWN，描述不参与映射 |
| SER04-A03 独立边界 | CodecAssemblyTest：错误根/恢复类、primitive null/void、不匹配向量、未消费/空/超长输入、空输出、未恢复作用域、错误方向、运行异常；输出容量不足；物理读尽伪合法反例 | 通过；局部失败不交付、不回退、正常后续转换成功；故意读尽返回合法根的替代件仍可骗过物理边界，需共同合同测试 |
| SER04-A04 初始化/关闭与组件归属 | CodecAssemblyTest：初始化取得部分资源后抛错、回滚失败、LifecycleModel 确立 START_FAILED；两装配共享外部组件、关闭失败及重复关闭；致命 Error 传播，已取得容量归零；借用流 close 不转移容量 | 通过；自有组件初始化/关闭一次，外部拥有者独立关闭，无法确认的清理保留残余1 |
| SER04-A05 时间、并发及实际责任 | CodecAssemblyTest：组件执行中 Deadline 到期、关闭与满容量竞争、4线程400对停止/正常操作；正在使用时关闭，实际责任2（使用1+组件1），期限到形成固定角色报告，真实退出后关系和字节容量归零，原报告仍2 | 通过；关闭后不能新取得组件使用关系，未退出不提前关闭，实际清理异常保留固定本地诊断 |
| SER04-A06 回归与独立性 | 新增 CodecAssemblyTest 10项、JsonErrorCodecTest 4项；核心及根工程测试、依赖树及关联实验复验 | 通过；根工程151项，0失败/0错误/0跳过，BUILD SUCCESS，10组关联实验复验退出码0 |

执行 `mvn -B -ntp clean verify org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree` 成功，151项 core 测试，唯一生产序列化依赖仍为 Jackson Core 2.21.10，无 Spring 或新生产依赖。首次核心测试150项通过；新增跨角色及致命故障测试时出现本地测试变量重名编译问题，修正后根工程完整运行151项通过。

顺序复验十组既有 run.ps1 均退出码0：R1～R5 资源预算与替换、Q1～Q7 综合合同边界、E1～E3 错误与执行证据、C1～C4 配置、T1～T4 生命周期，以及 JSON 类型与限制、DTO 属性绑定、方法计划、UTF-8/byte[]、格式映射功能实验。保留 Q5 物理 EOF 反例及 E3 实际入口间隙证据。历史 JMH 测量维持原记录。

局部组件生命周期由 CodecAssembly 维护实际使用计数及唯一摘除关系，组件初始化、执行、释放及外部等待均在短同步区外；close() 由角色控制执行路径发起，可能执行阻塞的组件 close，真实有界等待依 G2/G3/V5。closeFailure() 记录安全 Failure，cleanupSnapshot() 为当前局部责任而非固定角色报告，角色按 D1-05 截止和实际所有权形成 CleanupReport。初始化失败的内部 InitializationFailure 含 Failure 与清理报告，部分清理失败须由调用方保留原自有组件责任，不能当作清理成功。共享组件由外部已有拥有者初始化及关闭，本装配只持使用关系。CodecAssembly 不负责真实任务槽、队列、ByteBuf、网络提交及终态协调；替代件为受信同进程代码，实际值及内部资源保护仍依共同合同。

D2-SER-04 仅局部验收，V2、REV-074/075、AR-01～03、OPEN-01/03/09/10/11/12/14 不提前关闭。D2-SER-05 仍需 D2 帧设计、V3 与 G1/G3 相关合同；真实角色启动/关闭及业务进入按 G2，ACC-22 注册中心和负载均衡替代件另按各模块，系统 ACC/PERF 与历史 JMH 未执行。

## 6. D2-SER-05 协议和实例资源集成

**依据与边界**　PRO-01～08、RES-01～05、TIME/LIFE、ERR-01～04，ACC-03/04/05/06/19/22/24 的 D2 适用子集；需要 D2 帧详细设计、V3、G1/G3 的接纳释放合同及 D3/D4 所需依赖。[06I](../../03-design/06I-RPC帧与路由协议设计.md)、[07](../../03-design/07-Netty网络通信设计.md)候选及13项V3局部实验已形成，依[D2-NET任务组](D2-NET-网络与协议实施任务组.md)取得实际协议、组帧、写责任及适用共享合同后进入05。该任务不提前实现客户端选择、重试或服务端业务进入协调。

**交付**　将业务体段接入真实协议，准确 M/B 和各头字段剩余长度的校验；P0 编码与状态分支、受控 ERROR、安全关联、合法未匹配与匹配错误处理。将有界载体、实际 backing capacity、增长/协议副本、输入切片、待解码/待写、恢复交付、目录元数据与有限执行槽纳入实例统一责任保护。确定经验证的 S_library、R_values 及目录数量约束后，再由 D1-04 配置给出实例默认值/范围。与实际 Netty 写完成、取消、部分帧、队列移除及生命周期交接集成。必要的 char[] 优化在已有连续切片及真实接纳证据完成后单独比较，不把优化作为首版交付门槛。

**退出判据**　小容量实测完整/部分帧、真实 backing/slice、成长与协议副本、慢写、队列实占、取消/终态前后阶段及重复释放，关闭后实际回收与故障恢复。发送前失败不得进入业务，业务后响应失败不能推断未执行（业务真实计数在 D3/D4/D5 集成）；无界错误生成、超限帧、尾随根、未知/未匹配处理、正常后续调用进展按 ACC 适用场景。完整系统运行、长期容量恢复及必要性能数据在 D7；P1 CBOR 全类型及 ACC-29/PERF-05 后续。真实跨模块合同未证时，该任务保持明确阻塞。

2026-12-24 [角色容量表与联合故障验证](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#7-角色容量表与联合故障验证)覆盖了单次饱和中的预留关闭、已领取但未恢复的调用、工作/值/交付槽、真实目录借用及 Codec 关闭残余。本阶段保持阻塞。仍需证明完整生产控制来源的接纳余量与实际实例工作、值和目录包络。

2026-12-26 [每 EventLoop 控制额度与边界容量](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#8-每个-eventloop-的控制额度与边界容量)取得真实多关闭、服务端待注册、到期和结果交付的联合证据，并核对代表性帧、恢复值、目录与数组内容包络。真实角色的全来源控制上界、支持类型布局及准备暂存组合仍待证，维持当前准入。

2026-12-26 [单 worker 集中注册与角色容量复核](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#9-单-worker-集中注册与角色容量复核)实测集中注册和跨线程通知可使关闭批被拒，直接停机出现注销任务拒绝和 8,216 B 残余。分批等待实际归还对照通过。DTO 浅布局及目录准备取得样本，完整控制进展和实例硬上限仍待证，D2-SER-05 保持阻塞。

2026-12-26 [07A 专项评审](../../03-design/07A-G1-G3共享合同收敛与准入评审.md)形成候选算法和适用前置，按[验证任务](D1.5-G1-G3-共享合同收敛验证任务.md)补齐证据。D2-SER-05 维持待准入。

2026-12-26 [G1/G3 三项验证](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#10-共享合同三项验证)完成当前分项取证，控制派生任务全来源及角色组合包络仍待补，联合验证门槛及 D2-SER-05 准入维持。

2026-12-27 [迟到清理与角色容量边界](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#11-期限后清理与双角色容量边界)已有实测，适用全来源上界和实际实例预算仍需取证，D2-SER-05 待准入。

2026-12-27 [重叠控制与角色配置容量取证](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#12-重叠控制与角色配置容量取证)确认多来源受控重叠和角色槽位组合，生产全来源上界与实例字节包络仍待证，D2-SER-05 待准入。

2026-12-27 [生产来源与并行恢复实测](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#13-生产来源核对故障接续与并行恢复)补充集中竞争、退出和并行准备证据。已登记连接异常退出的责任、全路径控制上界和实例存活预算待闭合，D2-SER-05 维持待准入。

2026-12-27 [双期限、异常退出与目录深层观察](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#14-双期限回灌异常退出与目录深层观察)测得双期限回灌、异常退出残余及目录图分项。已登记连接异常退出的物理归还、完整实例预算待证，D2-SER-05 维持待准入。

2026-12-28 [显式 Socket 责任与目录换代重叠](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#15-显式-socket-责任与目录换代重叠)记录原始句柄的安全关闭与幂等归还对照，补双角色共享和准备重叠分项。生产在途责任、全来源上界及完整实例预算待证，D2-SER-05 维持待准入。

2026-12-28 [终止后缓冲摘取与角色预算](../../05-testing/experiments/transport/netty-framing-and-ownership/README.md#16-终止后部分帧与出站摘取及角色预算)已实测部分帧及真实出站引用释放、通知失败、条件队列上界和跨线程分项。完整结算路径与实例存活预算未闭合，D2-SER-05 维持待准入。

2026-12-28 [共享合同研究收口](D1.5-G1-G3-共享合同收敛验证任务.md#本轮研究收口)。1A 的隔离证据可用，1B 与 1C 本轮未通过，D2-SER-05 维持待准入。已有证据转入回归，按具体生产形态的变化再核对对应缺口。

## 7. 每项任务交付方式

每项实施前核对对应已评审设计/证据及明确授权；生产修改仅限该项文件、依赖和测试，采用 Java21，保留既有模型行为。记录实际命令、版本、正反例、边界、异常、并发适用场景及证据、未执行项和阻塞。按 AGENTS.md 一次逻辑任务一次中文提交，推送并核对远端 SHA；下一任务依实际通过的前置启动。D2-SER-01/02/03/04 已通过生产局部验收（§2.1/3.1/4.1/5.1），后续任务按各自门槛推进。
