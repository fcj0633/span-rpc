# JSON 类型合同与资源限制实验

**实验编号** D1-V2（A/B/C 组）

**关联任务与设计** [D1-V2 序列化验证](../../../../04-development/tasks/D1-V2-序列化验证.md) · [RPC 协议与序列化设计](../../../../03-design/06-RPC协议与序列化设计.md) · [总体技术路线评审](../../../../03-design/06A-序列化总体技术路线评审.md)

验证基于可信声明的 JSON 转换、普通 Databind 绑定反例，以及深度、数量和输出等过程保护。

固定样例已实测，仍需完整类型图、替换件、累计缓冲与交接验证。

| 文件 | 用途 |
|---|---|
| [Probe.java](Probe.java) | A 组，真实方法目录、标量、容器、非法输入、限额与并发样例 |
| [BindingProbe.java](BindingProbe.java) | B 组，Databind 直接绑定及预检反例 |
| [BoundaryProbe.java](BoundaryProbe.java) | C 组，多视图、泛型、浮点与组合边界 |
| [路线评审对照.md](路线评审对照.md) | JShell 输入及 Core、Databind 路线对照结果 |
| [ScalarContainerProbe.java](ScalarContainerProbe.java) | S/A/K 专题，基础值、数组、容器规则与分支/边界测试 |
| [run.ps1](run.ps1) | 复跑类型适配、A/B/C 及 S/A/K 专题 |

2026-12-14，基线 [4ff3e57](https://github.com/fcj0633/span-rpc/commit/4ff3e57f94558274e2f6e4d23dc7a2ab6d0153ff)，需求 1.10。按[实验任务](../../../../04-development/tasks/D1-V2-序列化验证.md)补跑 V2-01，为 V2-02～04 取样，向 [V2-05 候选设计](../../../../03-design/06-RPC协议与序列化设计.md)提供证据。本目录的 A/B/C 是局部实验编号。没有注册服务或调用业务，不代表完整 V2、ACC 或 PERF 通过。

## 1. 如何复现

Windows 11 amd64，Oracle JDK 21.0.10+8-LTS-217，javac 21.0.10，Maven 3.9.14，PowerShell，UTF-8。使用 [V2-01 的实验 POM](../jackson-type-adaptation/pom.xml)解析 test 依赖。实测 jackson-databind 和 jackson-core 均为 2.21.10，jackson-annotations 2.21，JUnit Jupiter 5.13.4。根 reactor 不包含本目录。

```powershell
java -version
javac -version
mvn -version
& ./docs/05-testing/experiments/serialization/json-type-contract-and-limits/run.ps1
```

[脚本](run.ps1)先跑 V2-01 的 clean test 和依赖树，再导出测试 classpath，用 javac --release 21 编译真实 core 源码及三个独立探针，逐一以 -Xmx64m 运行。输出在各自 target/ 下。堆参数只限定本次实验环境。第一次运行需要 Maven 可访问仓库或已有缓存。异常或断言失败时脚本报错。

先导时使用本地 2.22.2，见任务 §1。同步已有 V2-01 后统一重测 2.21.10，以下数字只来自后者。B1 首次编译找不到 readerForSetOf，改为 constructCollectionType + readerFor 后重新执行。A4 初版将孤立高代理放入对象字段名，解析失败，保留此反例并增加数组对照，见 §3。

## 2. 判据及实测

| 研究 / 入口 | 输入、预期及实际 |
|---|---|
| V2-01 / [原实验](../jackson-type-adaptation/README.md) | 原 5 测试全部通过，0 失败、错误、跳过。泛型数组、Box、静态嵌套类可按目标恢复。动态写 Admin 有 permission，按 User 声明写只剩 id 和 name。此项通过指反例成立 |
| V2-02 / [A2、A3](Probe.java) | 16 个标量样本和 null 逐类比较成功，覆盖八种基本类型对应的装箱值、负零、极值、枚举、字符串。int[] 两端点往返，`Map<String,Set<Integer>>` 固定样例按目标恢复。拒绝整型越界、小数转 int、字符串转数值、基本类型 null、浮点上溢/下溢/非规范小数、未知枚举、重复键/元素、奇数项、null 键、缺属性、额外字段、类型提示、子类、截断、尾随根和错误 UTF-8。默认生成器将 NaN 写为字符串 "NaN" |
| V2-02 / [B1](BindingProbe.java) | 关闭注解、标量强转和浮点转整数，开启 primitive null、未知字段、尾随和 creator 缺属性失败。普通 Bean 读 {} 后 int 仍为 0，Set 读 [1,1] 只剩一个 1，读三元素 List 后再检查已构造三个 Bean。先检查 getter 得到 ok，再由 Writer 输出 longer。只能排除这套直接绑定方式，未排除专用 Jackson 模块 |
| V2-02 / [C2](BoundaryProbe.java) | Random(21) 分别取 10000 个 float 和 double 原始位。19,963 个有限数以对应包装类 toString 写入 JSON 数字，按同一声明解析并回写核对词法，原始位全部相同。37 个非有限样本排除在此统计外。样本不证明全部位模式 |
| V2-03 / A1、C1 | `Base<T>.echo(T)` 键仍是 Object，实际目录解析参数及返回为 `List<Bean>`。按该固定形状构造 Bean 并读回 id 两端点。Long/String 重载可区分，未知擦除键未命中，void 仅核对声明。继承属性 T 在父类边绑定为 List<Bean>，反射写读得 id=42。交换父接口顺序后 raw/typed 参数共用条目，有唯一明确参数视图。协变 get 的代表为 Extra。raw/typed 返回共存，代表为 List<Bean>。没有实现通用视图合并 |
| V2-04 / A4 | 深度 3 通过、4 读写拒绝。Bean 列表上限 1 时仅构造 1 个，值数上限 5 时仅构造 2 个。循环拒绝，共享子列表可重访。名称与字符串限 64，本次 64 接受，65/4096 被库拒绝。长度精确性仍由应用复查。见 §3 |
| V2-04 / C3 | 单行 4096 个整数，计矩阵和行共 4098 个值。四行分别为 4096、4096、4096、4091，合计 16379 个整数、16384 个值。各自末行加 1，编码和解码都停在上限，恢复合法输入成功。只测计数顺序，未构造整个目标矩阵 |
| V2-04 / A5 | 4 个平台线程经屏障同时起跑，各执行 100 对缺字段拒绝和合法 Bean 往返。共享工厂与目录，400 对都符合预期。没有共享 parser、generator、计数器或输出 |

## 3. 改变推荐方案的两个边界

**缓冲写入。** [Probe.limits](Probe.java) 的 Sink 在复制前比较剩余容量。JSON 字符串 `"中文"` 正好 8 字节，限 8 成功，限 7 时 writeString 返回且 Sink 仍为 0，直到 close 才拒绝 8 字节。再让 1000 个 64 字符字符串写到 9000 字节 Sink，实测已接收 7974 字节，拒绝下一块 7973 字节，完成 238 个字符串。块长随实现变化。失败后要丢弃整份暂存，不能将已写前缀提交网络。

**String 键。** 使用严格 UTF-8 Reader 和本次 JsonFactory 配置时，`{"\ud800":1}` 在解析字段名时抛 JsonParseException，原因是缺少低代理。改用交替字符串键和值的数组，`["\ud800",[1],"@type",[]]` 恢复成功。深度 32 下，分别用 65536 个中文码元、32768 个补充字符、单独高代理和低代理作字符串值，两次写入同一数组再读回均相等。单独代理走 JSON 转义，非法 UTF-8 字节仍拒绝。此结论只针对固定版本和读写路径，不能推断所有 JSON 消费者都能处理。

## 4. 证据范围

实验代码按固定类型及特定输入断言，多处直接使用已知长度、内存数组或简化对象。不能复制为生产解码器。还未联合验证完整 DTO 类型图、通用方法计划、所有方向一致性、替换件、总缓冲容量、异常交接、并发取消与真实释放。下一轮输入及门槛见[任务 §5](../../../../04-development/tasks/D1-V2-序列化验证.md)。

2026-12-19 [路线评审对照](路线评审对照.md)补充了直接写与手工预读、总 token 和每容器计数、逐项绑定与嵌套绑定的差异。B1 的重复读取发生在手工校验和 Writer 两个步骤中。

## 5. S/A/K 基础值、数组与容器合同

2026-12-21，基线 [10edf0d](https://github.com/fcj0633/span-rpc/commit/10edf0d815a85d120848ee2d2965c4fe0ebbf2cc)。[实验前判据 §13](../../../../04-development/tasks/D1-V2-序列化验证.md#13-v2-02-基础值及容器合同执行前)，[候选详细设计 06D](../../../../03-design/06D-基础类型与容器绑定设计.md)。使用 [ScalarContainerProbe.java](ScalarContainerProbe.java)，真实 MethodCatalog / TypeShape、Jackson Core/Databind 2.21.10，Java 21.0.10、Maven 3.9.14、Windows 11，脚本使用 -Xmx64m。S 为基础值、A 为本轮数组与调用分支、K 为容器，原 A1～A5 组编号保留。

```text
S Databind byte255=-1 int1.5=1 float1e0=1.0 primitiveNull=0 char=a
S Core getByteValue(255)=-1
S primitive/wrapper samples=72; char=65536; finite extremes/-0 exact; nonfinite and noncanonical rejected
A all primitive arrays; ragged, generic and covariant arrays; 129 segments target=1, E/N short target=0; zero/null/varargs distinct
K Databind duplicate set/map: [a] / {k=1}
K Databind defaults: ArrayList/HashSet/LinkedHashMap
K standard concrete declarations=5 and interfaces=3; 10 unsupported types; identity duplicates rejected, array identity and signed zero preserved; limits verified
K parallel=4x100 invalid/valid pairs
```

### 5.1 基础值（S）

| 操作 | 实际结果 |
|---|---|
| 8 种 primitive 及对应包装类，极值、零、负零、最小非零及最小正规浮点等 | 72 个双向样本的 Java 类型与值均相等。Long 9007199254740993 保留；原 C2 的 19963 个有限浮点位模式继续通过 |
| 各 primitive null、包装 null、错 Java 实际类型、字符串转数值 | primitive null 及错型拒绝，包装 null 正常 |
| byte/short/int/long 超出目标有符号范围，浮点 token 给整数 | 双向类型检查及读取范围拒绝。Byte 128、255 明确拒绝 |
| Databind 默认及 Core 便利方法 | Databind 读 byte 255 得 -1，int 1.5 得 1，int null 得 0，float 1e0 得 1.0，char "a" 得 a。Core JsonParser.getByteValue(255) 也得 -1。需由共同合同约束 signed byte，不能以库便利方法的成功作为合法判据 |
| Float/Double 读取 1、1.00、1e0、-0、上下溢和多余精度文本；写 NaN、±Infinity | 候选拒绝。BigDecimal 比较 1e0 与 1.0 数值相等，说明规范文本策略会拒绝部分数学等价输入 |
| char 16 组各 4096 元素及目标范围外值 | 全部 65536 码元双向保留，负值和 65536 拒绝 |
| String | 控制字符、中文、补充字符、孤立高低代理往返；ASCII 65536 等于边界成功，65537 双向拒绝。一个补充字符占两码元，限额 2 成功、1 拒绝 |
| 枚举 | 带专属类且 toString 返回 alias 的 ONE 写为 "ONE" 并恢复；未知名称、alias、序号及不同枚举拒绝，引用 null 合法 |

### 5.2 数组与调用分支（A）

| 操作 | 实际结果 |
|---|---|
| 八种 primitive 数组、八种包装数组、String/enum 数组、多维不等长数组 | 与声明的实际 Class 和各项内容相符；引用分量可为 null |
| byte[] 数字数组 | 全部 256 个有符号字节往返正确 |
| List<Long>[] 与 ArrayList<Long>[] | 实际 ArrayList[] 输入分别恢复为 List[]、ArrayList[]，元素为 Long。Object[]、内层 String 污染、int[] 与 long[] 错配拒绝 |
| 声明 Bean[]、实际 Extra[] | null-only 数组恢复为 Bean[]，真实非空 Extra 按 DTO 实际类规则拒绝 |
| 129 元素数组、分段最多 128 | E=129、N=130 时一次目标数组分配并恢复；E=128 或 N=129 在读取 128 个标量后失败，目标数组计数为零；写端短限额也失败 |
| int[][]、D=1 的非空行 | 深度保护拒绝 |
| 真实方法目录的零参、nullable(String)、String... | 分别得到 []、[null]、[[]]；变参保留数组，参数数不合及 primitive null 拒绝 |
| void / Void.class / VALUE null | void 形状与 Void.class 区分，固定 VOID 业务区约定只接受空内容，Void.class 准入失败；VALUE 的 null 与空输入区分 |

该 VOID 测试为候选分支判据，未包含帧或响应状态位。数组临时槽用分段引用，目标数组在闭合后按实际数量分配；未测实例资源与装箱峰值。

### 5.3 容器（K）

| 操作 | 实际结果 |
|---|---|
| List、ArrayList | ArrayList 恢复，保留顺序、重复及 null |
| Set、HashSet、LinkedHashSet | LinkedHashSet 恢复，合法元素内容保留 |
| Map、HashMap、LinkedHashMap | LinkedHashMap 恢复，声明返回类型均可接纳相应类；保留键值关系 |
| 对照 Databind | List/Set/Map 默认分别恢复 ArrayList/HashSet/LinkedHashMap；重复 ["a","a"] 被合并，重复 k 键前值 null 后值 1 被覆盖 |
| 10 个不支持的声明 | LinkedList、TreeSet、TreeMap、SortedSet、Collection、CustomList、raw、wildcard、非 String key、Number 元素，双向在处理 null 前拒绝 |
| Map 特殊键 | 普通 @type 键、孤立代理码元、前值 null 与重复 List 值正确恢复 |
| Map 非法情况 | null 键、非字符串键、奇数项、对象形态、重复转义键均拒绝。重复键在恢复其错误值前拒绝 |
| String 等价重复 | IdentityHashMap 的重复等价键、身份 Set 的重复等价元素在写端拒绝；重复输入、重复 null 在读端拒绝 |
| Set<Double>、Set<int[]> | ±0.0 均保留且可共存，重复负零拒绝。不同引用但相同内容的两个数组保持两个成员 |
| 无环共享和循环 List | 共享子 List 按值重复恢复。实际祖先回指在进一步遍历前拒绝，操作结束路径为空 |
| Map 样例 ["a",null,"b",[]] | D=2,E=2,N=5 恰好通过。E=1 或 N=4 双向失败，限制条目数时只读第一个键 |
| List<Bean> 两个元素、E=1 | 在构造第二个 Bean 前失败，已构造数 1 |
| 并发 | 4 个线程各 100 对重复键失败和带独立数值的成功输入，全部符合预期 |

实现仅为固定探针，构造三种集合，不承诺自定义集合、排序比较器、引用身份、线程安全及任意 DTO 用户相等函数。普通值语义和具体类支持边界见 06D 待评审。输入为有限字符样例、严格 UTF-8 Reader；未验证严格字节快速路径或 Base64。输出有界 Sink 为试验小容量，暂存真实容量、Netty 交接及整体性能仍待证。

### 5.4 复现与回归

从仓库根目录运行 [run.ps1](run.ps1)，新增 ScalarContainerProbe，与旧 A/B/C 一起执行。之后追加自定义集合拒绝、方法返回 Class 校验及 Core/Databind 默认路径对照并重新编译运行该探针。复跑 DTO 的 P/G/B/C/T/H/R 及 T 新元数据路径，原 V2-01 的 5 项、根工程 mvn -B -ntp clean verify 32 项均通过，保留两个空 JAR 警告。未执行真实 RPC、正式 ACC/PERF 或新的性能测量。
