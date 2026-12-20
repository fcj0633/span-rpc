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
| [run.ps1](run.ps1) | 复跑类型适配测试和 A/B/C 组 |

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
