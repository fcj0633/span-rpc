# 06E 严格 UTF-8 输入与字节数组表示专项设计

2026-12-21 · DESIGN-PRO / D1-V2 / V2-02 · Java 21 · 需求 1.10 · 基线 [96bd538](https://github.com/fcj0633/span-rpc/commit/96bd538d4ce312804b182aaa48dbea028f0c723c)

本文为候选方案评审，依据 [RPC-04 §4](../01-requirements/functional/02-远程方法调用.md)、[PRO-06～08](../01-requirements/functional/03-网络通信与协议.md)、NFR-01/18、ACC-03/04/06/19/29，关联 OPEN-01/03/09/11。接续 [06C 格式评审](06C-序列化格式与对象映射专项评审.md) 与 [06D 类型合同](06D-基础类型与容器绑定设计.md)，具体消息边界、类型计划、资源责任及错误语义按 [06](06-RPC协议与序列化设计.md)。Java 21、Jackson Core 2.21.10 作为实验基线。实验见 [专项报告](../05-testing/experiments/serialization/utf8-and-byte-array-representation/README.md)。所有外部取舍仍待负责人确认。

## 1. 输入字节与业务类型的关系

协议层校验消息头及长度，提供已经接纳的、边界准确的业务体切片。编解码器只读取该段，不根据业务数据猜测协议编码、目标 Java 类型或消息边界。对当前 JSON 候选，下列条件独立成立。

- 字节段长度经过 B 及运行实例资源接纳。只读当前切片，处理期间持有者保证字节稳定，释放不得早于解析与交接完成。
- 输入为 RFC 3629 合法 UTF-8，消息体起始禁止 BOM，拒绝过长编码、无效延续字节、直接编码代理码元、超 Unicode 上限和截断多字节序列。UTF-16/32 等自动识别不属于业务体合同。
- JSON 语法严格、一个完整根、最终 EOF；按可信计划精确比较名称/token/值范围，执行 D/E/N、长度与异常阶段检查。UTF-8 合法性不能代替 JSON 语法和声明类型校验。例如 NUL 字节本身是合法 UTF-8，但不能作为 JSON 根之间的空白。
- JSON 字符串的反斜杠 Unicode 转义属于语法层。合法的 ASCII 转义可以保留 Java String 的孤立代理码元，不能将其误判为原始非法 UTF-8。DTO 属性名按 06B 的准入和名称规则处理；Map 键仍走普通 String 值。孤立代理作为 JSON 字段名的反例在原实验已记录。

标准依据见 [RFC 3629 §4](https://www.rfc-editor.org/rfc/rfc3629#section-4)、[RFC 8259 §8](https://www.rfc-editor.org/rfc/rfc8259#section-8) 与 [Java 21 CharsetDecoder](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/charset/CharsetDecoder.html)。严格路径显式使用 REPORT，完整验证输入末尾并处理 decoder flush，避免字符替换。对起始三字节 EF BB BF 显式拒绝，字符串内部的普通 U+FEFF 按值合同处理。

## 2. UTF-8 输入路径候选

### 2.1 方案与实现边界

| 路径 | 实现与资源特征 | 当前风险及适用性 |
|---|---|---|
| 严格 Reader | UTF_8.newDecoder 配置 REPORT，InputStreamReader 读有限切片，Jackson ReaderBasedJsonParser。不额外生成完整字符输入，流式工作区需要真实预算 | 已有实现基础，适合通用受限流及大消息 |
| 严格完整 char[] | 已接纳 byte[] 切片用 JDK decoder 直接写入最多 len 个 char 的私有数组，检测错误、未耗尽及 flush，按实际字符数建立 parser | 额外最多 2×len 字节字符内容与对象开销，解析前已经完整验证。适于受控较小消息或预留足够资源时 |
| 预校验后直接字节 | JDK decoder 用小型可重复填充 CharBuffer 扫描全部输入，丢弃字符；关自动探测的 UTF8StreamJsonParser 再处理同一已封存切片 | 两遍输入；实际字节路径依赖字段名规范化，跨消息名称表需要纳入实例资源，需保持字节不变 |
| 字节自动探测 | Jackson byte[] 入口，可自动识别 BOM 及 UTF-16/32 | 实验放宽候选编码和非法 UTF-8；仅性能归因对照 |
| 只禁自动探测 | Jackson 强制 UTF8StreamJsonParser | 部分非法 UTF-8 原始字节仍被接受，不能满足严格合同 |
| 字节入口禁字段名规范化 | Jackson ByteSourceJsonBootstrapper 回退标准 UTF-8 Reader | 非严格替换行为与实际 parser 变化，不能视为严格 Reader |
| 严格预校验 + DataInput | 字节预校验后 DataInput parser，绕过普通 bootstrap 入口 | 本轮出现部分标量根 EOF 与控制空白行为差异，不能直接替换 |

在 Jackson Core 2.21.10 中，[ByteSourceJsonBootstrapper.constructParser](https://github.com/FasterXML/jackson-core/blob/jackson-core-2.21.10/src/main/java/com/fasterxml/jackson/core/json/ByteSourceJsonBootstrapper.java) 的 UTF8StreamJsonParser 条件包含 CANONICALIZE_FIELD_NAMES。关闭该项会使用 ReaderBasedJsonParser，不能仅从入口签名推断解析实现。

共享直接字节工厂即使关闭 INTERN_FIELD_NAMES，仍可跨解析器复用规范化的字段名。本轮观察未知字段在解析器关闭后再次解析得到同一 String 引用。[ByteQuadsCanonicalizer](https://github.com/FasterXML/jackson-core/blob/jackson-core-2.21.10/src/main/java/com/fasterxml/jackson/core/sym/ByteQuadsCanonicalizer.java) 中存在名称表复用阈值（6000 条）及容量控制，但条目数上限不同于总字符字节上限。跨消息累积、长名及多个并发 parser 的占用需 V2-04 证明。不能将关闭 INTERN_FIELD_NAMES 等同关闭跨消息规范化。在当前设计要求尽量避免不可信名称滞留的前提下，直接字节路径只能视为对照及待进一步验证的备选。

### 2.2 严格 JDK 路径的算法候选

严格 Reader 继续作为通用基线。对已接纳的连续字节切片，完整字符数组方案可采用以下有限步骤。

1. 在分配前验证 offset/length 使用相减判据、length ≤ B，拒绝起始 UTF-8 BOM。
2. 若选择完整字符输入，先取得 char[] 的实际容量责任，最多 length 个 UTF-16 码元。合法 UTF-8 的 UTF-16 输出码元数不超过输入字节数。分配前用 long 计量 2 × length 加必要对象及解析临时空间。不能从远端长度提示推断额外内存。
3. 使用 CharsetDecoder.decode(ByteBuffer.wrap(bytes, offset, length), CharBuffer.wrap(chars), true)，遇 error 拒绝；检查全部输入耗尽和 underflow，调用 flush 并核对结果。按 CharBuffer.position() 限定实际字符区。
4. JsonFactory 禁自动探测、字段规范化及 intern，创建当前数组的 parser。正常及异常均关闭 parser，数组不跨操作缓存。输出根必须完整并读取 EOF，随后经过停止检查及协调层提交。
5. 若使用 Reader 流式路径，按相同的切片、UTF-8 decoder 与 BOM 检查创建 InputStreamReader。无需全量 char[]，处理途中仍按协议体、解析器与结构预算受限。相同访问器及 token 处理函数读取各路径。

预校验直接字节路径使用相同 decoder 在 256 char 暂存内反复 decode，overflow 后 clear，最终检查 underflow 和 flush，然后对同一切片创建强制 UTF-8 的 byte parser。其额外校验开销有限，但现阶段仍需解决名称缓存资源合同。完整 char[] 和严格 Reader 均可保持无字段名规范化的现有设计。

## 3. byte[] 表示候选

### 3.1 共同数据语义

byte[] 是声明明确的基本类型数组，保持每个 Java 有符号字节、顺序、长度与空值区别。其他数组、List<Byte> 及 Byte[] 继续按 06D 处理。选择不同格式时不改变结构计量。

| 数据 | 数字数组 | RFC 4648 Base64 |
|---|---|---|
| null | null | null |
| 空数组 | [] | "" |
| 单个 byte 值 65 | [65] | "QQ==" |
| [-1, 0, 127] | [-1,0,127] | "/wB/" |

Base64 字符串表示由可信槽声明的 byte[] 分支识别。不得从输入 JSON 字符串自动推断二进制类型。建议选择唯一 byte[] 表示后按版本一致处理，禁止为了兼容而默认同时接受两种表示。两端需共享兼容协议。该改动属于 JSON 候选表示变更，须负责人确认。

### 3.2 数字数组与 Base64 的实现复杂度

| 方案 | 优点 | 代价 |
|---|---|---|
| 有符号数字数组 | 与普通数组一致，内容直观；无特殊词法 | 每字节一个 JSON 数字，体积较大、逐 token 处理；解码须先有限分段再申请最终数组 |
| 标准带填充 Base64 + JDK 文本 | JDK 编解码、额外规则有限，体积更小 | 写时有 Base64 文本暂存，读时 JSON 字符物化、String 与 JDK 解码临时 ASCII 副本 |
| Jackson writeBinary + 严格字符/ASCII 缓冲 | 生成器直接输出无换行的 Base64，读端使用 getTextCharacters 及精确长度预检，减少字符串副本 | 需明确字符区 offset、len、临时 ASCII/目标数组，代码略多 |
| Jackson getBinaryValue / readBinaryValue | 方便，流式写入受限 Sink 可减少完整输出暂存 | 默认路径接受非规范尾位或部分空白，直接接收不能满足本轮规范表示；若额外重写字符验证与流式解码，复杂度增加 |

标准依据为 [RFC 4648 §3.2～3.5、§4](https://www.rfc-editor.org/rfc/rfc4648) 与 [Java 21 Base64.Decoder](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/Base64.Decoder.html)。本轮实测 JDK 默认解码接受缺失填充及非零尾位，Jackson 默认也接受部分非零尾位及转义换行。规范解码必须由框架保证。Base64 在 RPC 中只承担 byte[] 的格式表示职责，字符验证可使用少量固定规则，编解码本身继续使用成熟库。

### 3.3 建议的严格 Base64 规则及先行保护

使用 RFC 4648 标准字母表 A-Z、a-z、0-9、+、/；有余数时必须使用正确的 = 填充，不自动补齐或允许 URL-safe/MIME 空白。JSON 字符串解码后的文本才是校验对象，因此 "QQ==" 与 "QQ==" 语义相同。不要求限制普通 JSON 转义词法。

编码前按 06 §6 扣减数组根及深度，再以实际 byte[] 长度 n 检查 E 和剩余 N，随后扣减 n。n 为合法整数时，Base64 文本长度 L = 4 × ceil(n/3)，计算使用 long。实际业务体字节还需遵守 B，生成器由受限 Sink 负责输出保护。n=0 保留为空字符串，null 分支只计一个值。

解码流程如下。

1. 按声明识别 VALUE_NULL 或 VALUE_STRING，null 按引用空值规则处理。非空数组先检查逻辑深度 D，扣减数组根 N。令 A = min(E, remainingValues)。读取字符串 token 时 Jackson 在已接纳 B 与字符串约束内物化文本。先取解码后字符长度 L，检查 L ≤ 4 × ceil(A/3) 且满足格式字符串上限；禁止在验证前调用 getBinaryValue 或 Base64 decoder。
2. L=0 是空数组。非空 L 必须为 4 的倍数。检查尾部填充数 p ∈ {0,1,2}，前 L−p 个字符均属于标准字母表，其余均为 '='。p=2 时最后有效字符的低四位必须为 0；p=1 时低两位必须为 0。拒绝任何不合法字符或非规范尾位。
3. 计算 decodedLen = 3 × (L/4) − p，先验证非负、decodedLen ≤ A、可表示并且有资源责任。只在这之后申请目标 byte[] 或交给 JDK decoder。扣减 decodedLen 次逻辑元素/值预算。
4. 使用 JDK Base64 基本解码器恢复；可从已验证的 String 直接 decode，或将已验证字符区复制为 L 个 ASCII 字节后 decode 到确切大小的目标数组，核对实际长度。异常丢弃结果。整个消息根及 EOF 均成功、停止检查通过后才能交接。
5. Jackson writeBinary 使用 MIME_NO_LINEFEEDS（标准字母表、带填充、不换行），可避免生成完整 Base64 String。仍由自身先检查逻辑资源，底层 B Sink 保证真实字节上限。

在 E=4096 时，Base64 允许文本长度上限为 5464。4096、4097、4098 可以具有相同编码长度，因此必须进一步依据填充计算恢复长度才能正确拒绝。Base64 当前仍会在 JSON 字符串解析阶段使用受 B 和 maxStringLength 控制的临时字符缓冲；检查发生在生成二进制目标及额外 ASCII 缓冲之前。较长非法 Base64 的 JSON 字符缓冲不能声称零分配，需 V2-04 核算。改变 E 或其他限额时需联合验证，避免 Base64 文本限制与逻辑数组上限冲突。

数字数组备选在逐项恢复、限额判定之后使用至多 128 字节的分段暂存，闭合后按实际长度申请目标 byte[]。生产若保留数字数组，可沿用一般数组读写机制，不要求所有 primitive 都采用专门的手工数组逻辑。本次采用小型 byte 段作为成本较低的对照。

## 4. 正确性与实验边界

本次比较由严格 Reader 作为输入语义参照。固定 11 个合法、39 个非法字节/JSON 输入，涵盖字节错误、BOM、UTF-16/32、补充字符及转义、切片与尾随根。严格 Reader 的 1/2/3/7 字节分块对照通过。固定种子 2000 个随机短字节字符串对照中，CHARS 和 VALIDATED_BYTES 与 Reader 均无观察到差异。另用固定两属性对象校验声明槽、重复、缺项、未知字段及额外根等。任意输入的等价性证明、实际 DTO 类型合同和输入段生命周期保护仍依 V2-03/04 及传输设计。

byte[] 验证空、null、全部 256 个值、16/4096 项和各填充余数，比较两种 Base64 生成路径的输出一致性。验证坏填充、非规范尾位、非法字符、JSON 转义、物理输出字节差一以及嵌套 D/E/N 等于和少一项。无效 Base64 在分配目标恢复数组前失败，失败后另起操作可处理合法值。4×100 对并发操作通过。详细输入、计数及原始输出见实验报告。

历史性能实验已经说明格式对比与对象映射策略不对称。本轮性能比较使用相同固定对象恢复逻辑或等同逻辑数组预算，仅变更输入路径或 byte[] 表示。名称规范化存在的路径单列风险，即使合法样例结果一致也不直接认定满足生产合同。每操作分配数据不代表实际峰值或实例剩余资源。

## 5. 实测取舍与推荐方案

24 组主 JMH 和 6 组补充阈值测量已完成，均为 2 forks、4×300 ms 预热、5×300 ms 测量、单线程、256 MiB 堆。下表耗时单位 µs/op，分配为 GC 估算 B/op（四舍五入），完整数据含误差与每轮结果见[主数据](../05-testing/experiments/serialization/utf8-and-byte-array-representation/measurements.csv)、[阈值数据](../05-testing/experiments/serialization/utf8-and-byte-array-representation/threshold-measurements.csv)及实验报告。

| UTF-8 工作负载 | 业务 B | READER 耗时 / 分配 | CHARS 耗时 / 分配 | VALIDATED_BYTES 耗时 / 分配 |
|---|---:|---:|---:|---:|
| 单对象 ASCII | 26 | 1.95 / 17440 | 0.35 / 1064 | 0.31 / 1928 |
| 32 项 ASCII | 919 | 14.22 / 23120 | 6.32 / 8528 | 未测 |
| 128 项 ASCII | 3731 | 27.25 / 40905 | 24.39 / 31937 | 未测 |
| 128 项混合字符 | 5011 | 34.98 / 47105 | 34.39 / 40641 | 未测 |
| 1000 项 ASCII | 29891 | 146.24 / 201166 | 169.09 / 243710 | 295.33 / 88983 |
| 1000 项混合字符 | 39891 | 251.27 / 249226 | 336.66 / 311714 | 294.60 / 136987 |

小输入 CHARS 省去 InputStreamReader 路径的工作缓冲，显著减少单次分配；完整字符数组随 B 增大，两个大列表分配分别升高约 42.5 KB 和 62.5 KB，混合字符的耗时也明显增加。3731/5011 B 的两路径耗时差异与误差区间重叠，分配仍有一定收益；直接字节路径的缓存复用降低部分合法数据分配，但不能忽略跨消息名称滞留及两遍输入。ASCII 千项字节路径两个 fork 结果波动大，不能解释为稳定速度收益。

**UTF-8 推荐候选。** 保留严格 Reader 作为通用路径。对已经接纳、连续且稳定的小型字节段，增加同一 JsonFactory 的严格完整字符输入分支，候选内部上限 4096 B（包含等于），其完整字符数组最多 8192 B 内容；大于上限或非连续输入走原严格 Reader。小消息的附加字符容量接纳失败时，只有在开始转换前取得 Reader 所需资源且符合相同准入时才可选择 Reader，否则资源拒绝；解析失败后不改走另一条路径。V2-04 明确两路径接纳时点。两者共用同一 token / 对象绑定及异常逻辑。框架不为了达到阈值新建消息副本，不提前增加可配置策略或独立 UTF-8 算法。阈值基于保守资源界限与现有样例，未验证真实业务全局最优。4095/4096/4097 B 的路径选择及正反例已验证，byte[] 的两类表示亦与该候选路径联合进行固定样例正确性检查。

| byte[] 样例 | 表示 | 业务 B | 编码 µs/op / 分配 B/op | 解码 µs/op / 分配 B/op |
|---|---|---:|---:|---:|
| 16 | 数字 | 59 | 1.75 / 16560 | 2.33 / 17536 |
| 16 | B64_TEXT | 26 | 1.71 / 16560 | 2.24 / 17384 |
| 16 | B64_BUFFER | 26 | 1.65 / 16176 | 2.17 / 17348 |
| 4096 | 数字 | 14932 | 21.42 / 31432 | 110.25 / 27028 |
| 4096 | B64_TEXT | 5466 | 7.49 / 32880 | 30.46 / 58017 |
| 4096 | B64_BUFFER | 5466 | 7.56 / 21616 | 23.19 / 58009 |

4096 项 Base64 字节数降低约 63.4%，编码耗时均值降低约 65%，解码耗时均值降低约 72%～79%。但大 Base64 读端分配约 58 KB，高于数字约 27 KB。它包含 JSON 解码字符物化、Base64 预检所需缓冲及目标数组等工作，未测峰值。小数组的速度区间重叠，个别短小值的 Base64 表示也可能比数字更长（例如 [0]）。B64_BUFFER 的 Core writeBinary 使 4096 项编码分配明显减少，两个 Base64 读法的耗时区间有重叠且分配基本相同。

**byte[] 推荐候选。** JSON 首版采用标准带填充 Base64，适用明确的 byte[] 声明，发送使用 Jackson writeBinary(MIME_NO_LINEFEEDS)，接收先按 §3.3 精确检查解码后字符串，再用 JDK 基本 Base64 decoder。优先简单 String 校验方案，字符区/ASCII 缓冲方案作为实测备选，若实际性能有必要再优化。选用独立测量中的编码/解码机制，通信组合的性能仍待完整集成验证。原数字数组方案作为备选保留。其他数组与容器保持 06D 规则。两表示的共同 D/E/N 合同一致，严格拒绝非规范尾位及错误填充，目标二进制数组分配前验长度。选择仍待负责人确认后作为唯一的对外 JSON 表示。

## 6. 评审与剩余验证

2026-12-22 [06H §6.1](06H-序列化实施合同与准入评审.md) 综合复核建议首版使用严格 Reader，将本专题已验证的小 char[] 优化后移到真实连续稳定切片和所有权证据形成后的独立优化。现有 BodyCodec 的 InputStream 合同不能直接证明底层连续数组可借用；禁止仅为获得优化路径产生整段副本。Base64 推荐及历史 JMH 证据继续有效，以上实施顺序待确认。

- 确认严格 UTF-8、无 BOM 的当前候选及 4096 B 连续字节优化上限；大消息流式路径继续支持，不使小型优化扩大资源责任。
- 确认 byte[] Base64 表示、非规范字符与尾位拒绝及仅按声明使用。未决定 CBOR 原生字节串及字符串孤立代理跨格式问题。
- V2-04 [06G §6～7](06G-序列化资源保护与替换机制设计.md) 已取得局部证据：小切片额外 char[] 容量恰好接纳、少一字节在转换前改用 Reader、基础容量不足拒绝；Jackson 长文本归还容量68726 B，大于初次租用峰15998 B，不能仅凭 recycler 租用推出工作区上界。ByteBuf 直接/复合输入、真实传输及完整库暂存包络仍待生产验证。微基准每操作分配不等于存活峰值。
- 生产版本选择及调用接口、真实 RPC、ACC/PERF 仍依相应设计与验证门槛。此次不更改正式需求、不引入生产依赖。
