# 严格 UTF-8 输入与 byte[] 表示专项实验

**实验编号** V2-02 · 表示专项

**关联任务与设计** [D1-V2 §14](../../../../04-development/tasks/D1-V2-序列化验证.md#14-v2-02-严格-utf-8-与-byte-表示专项执行前) · [06E 专项设计](../../../../03-design/06E-UTF8输入与字节数组表示专项设计.md)

2026-12-21，输入 [96bd538](https://github.com/fcj0633/span-rpc/commit/96bd538d4ce312804b182aaa48dbea028f0c723c)。对照当前严格 Reader 和 byte[] 有符号数字数组，在共同类型、逻辑结构及字节保护候选下研究更低成本的输入和表示方式。

| 文件 | 作用 |
|---|---|
| [Utf8Paths.java](Utf8Paths.java) | UTF-8 各入口、实际 parser 类、错误字节与 JSON 值对照 |
| [ByteArrayPaths.java](ByteArrayPaths.java) | signed 数字与规范 Base64、计数和先行长度检查 |
| [Utf8Bench.java](Utf8Bench.java) | 固定对象与列表的输入路径基准 |
| [ByteArrayBench.java](ByteArrayBench.java) | 固定种子字节数组大小、编码与解码基准 |
| [pom.xml](pom.xml) | 独立实验依赖 |
| [run.ps1](run.ps1) | 功能测试、主基准及补充阈值验证 |
| [observations.txt](observations.txt) | 最终功能输出 |
| [measurements.csv](measurements.csv) | 主 24 组全部 JVM 和测量轮次 |
| [threshold-measurements.csv](threshold-measurements.csv) | 补充 6 组 UTF-8 阈值对照 |

## 1. 环境与复现

Windows 11、Intel Core i5-13500HX（20 个逻辑处理器）、Oracle JDK 21.0.10、Maven 3.9.14，Jackson Core 2.21.10，JMH 1.37，无生产依赖。独立脚本使用 javac --release 21。功能探针运行于 -Xmx64m，性能实验 2 独立 JVM、-Xms256m -Xmx256m、单线程、AverageTime，4×300 ms 预热、5×300 ms 测量、GC profiler。

```powershell
& ./docs/05-testing/experiments/serialization/utf8-and-byte-array-representation/run.ps1
& ./docs/05-testing/experiments/serialization/utf8-and-byte-array-representation/run.ps1 -Benchmark
& ./docs/05-testing/experiments/serialization/utf8-and-byte-array-representation/run.ps1 -Threshold
```

功能和基准依赖固定，脚本输出 target/ 下 observation、JMH JSON/文本及 CSV，标记为历史归档的数据不会被复跑覆盖。CSV 中 f0、f1 为两个独立 JVM，0～4 为测量轮次，us_op 为均值，error_us 为 JMH 默认误差，alloc_B_op 为 GC 归一化每次操作分配估计。

所有输入路径共用 Jackson 配置中的非回收池、长度/深度及严格 JSON 语法设置。READER、CHARS、NONCANON_BYTES、VALIDATED_DATA 关闭名称规范化；其余字节路径启用规范化且禁止 intern。RAW_BYTES 启用编码探测，FORCED_BYTES / VALIDATED_BYTES 禁止探测。先完成正确性再做测量。UTF-8 预验证暂存固定 256 个 char，完整字符方案最大 len 个 char，不使用全量 String；所有路径只接触已接纳切片。

## 2. UTF-8 实际观察

固定合法 11 例、非法 39 例。合法包含 ASCII、多字节文本、Unicode 边界、补充字符名称（原始及转义）、孤立代理码元的字符串值转义、数字/字符串/null 根、约定空白与跨暂存边界。孤立转义代理作为字段名的旧例按严格 Reader 失败保留，因为 Map 键按普通字符串值传输，真实 Java 属性名另由 06B 限定。非法包含 11 种多字节错误分别位于值和名称、过长 NUL、坏尾、BOM、UTF-16/32 有无 BOM、额外根、空/截断、控制字符、坏转义等。

| 路径 | 实际 parser | 相对严格 Reader 的固定样例差异 | 观察 |
|---|---|---:|---|
| READER | ReaderBasedJsonParser | 0 | 所有预期判据通过 |
| CHARS | ReaderBasedJsonParser | 0 | 严格 JDK 完整字符数组，保留同样的 token/值 |
| VALIDATED_BYTES | UTF8StreamJsonParser | 0 | JDK 预验证后，样例输入语义一致 |
| RAW_BYTES | UTF8StreamJsonParser（ASCII 样例） | 20 | 接受过长字节、超 Unicode、BOM、UTF-16/32 等错误候选 |
| FORCED_BYTES | UTF8StreamJsonParser | 11 | 禁自动探测仍接受过长、超范围等非法 UTF-8 |
| NONCANON_BYTES | ReaderBasedJsonParser | 23 | 字节入口禁名称规范化回退 Reader，接受非法字节的替换结果 |
| VALIDATED_DATA | UTF8DataInputJsonParser | 6 | 数字/null 根 EOF 失败，UTF-16/32 无 BOM 的 NUL 字节组合被当作合法空白接受 |

记录差异即接受/拒绝或已接受 token 的名称/值不同。接受非法示例不说明所有库配置均有缺陷，仅为固定版本及设置下的观察。严格 Reader 以 1/2/3/7 字节分块复跑全部结果；严格路径验证偏移切片，不读其外前后非法字节。固定种子 21 随机 2000 个长度 1～8 的原始字节字符串，CHARS 与 VALIDATED_BYTES 相对 READER 均为 0 差异。固定 DTO 的名称、值、重复、缺项、未知、数字及尾随根检查通过。

名称规范化风险以同一非 intern 字段名分别创建、解析至字段名并关闭两个独立 parser，再比较字段名引用。VALIDATED_BYTES 为 true，READER 为 false，说明直接字节共享工厂确实可能复用未经业务属性接受的名字。该测试用于证明跨操作滞留机制，未测实际最大符号表字节占用。

## 3. byte[] 观察

用同一声明值和 D/E/N，Base64 按解码后的 JSON 字符串检查 RFC 4648 标准字母表、正确填充、规范尾位、精确输出长度。B64_TEXT 使用 JDK encodeToString / 严格 String 检查后 JDK decode(String)。B64_BUFFER 使用 Jackson writeBinary(MIME_NO_LINEFEEDS) / 严格字符区检查后复制 ASCII 并调用 JDK decode(src,dst)。NUMBERS 使用有符号整数、精确范围、最多 128 字节一段暂存，完整闭合才申请目标数组。三个解码路径均使用严格 Reader。

| 检查 | 结果 |
|---|---|
| 0,1,2,3,16,256,4095,4096 项 | 全部往返；256 项覆盖每一个 signed byte；两种 Base64 编码输出一致 |
| 16 项固定种子 | 数字 59 B，Base64 26 B |
| 4096 项固定种子 | 数字 14932 B，Base64 5466 B |
| null、空数组、不同余数与 JSON 转义 | 共同语义保持，合法 JSON 转义后同一规范字符序列接受 |
| 填充不全/过多、URL-safe、空白、非法字符、QR==、QUJ= | 严格候选拒绝，目标数组计数 0 |
| [65] 对 Base64，"QQ==" 对数字数组 | 各自拒绝其他表示 |
| 128、255、-129、1.0 对 signed 数组 | 明确拒绝 |
| n=3 的嵌套数组 D=2/E=3/N=5 | 恰好成功，三个上限各少一项失败，无目标数组 |
| n=4097 而 E=4096 | 数字在 4096 项后失败；Base64 能通过编码字符长度初筛却由精确解码长度拒绝，目标数组 0 |
| n=4099 而 E=4096 | Base64 在编码字符长度检查时拒绝，目标数组 0 |
| 每种表示的有界 Sink | 恰好编码长度通过，少一字节失败 |
| 并发 | 4 线程各 100 对非法/合法 Base64 与 UTF-8 值，400 对通过 |

JDK 默认 Base64 解码 QQ、QR==、QUJ= 分别恢复 41、41、4142（十六进制）。Jackson getBinaryValue 与 readBinaryValue 拒绝缺填充 QQ，但接受非零尾位 QR==、QUJ=，也接受 JSON 转义换行的 QQ==。因此默认库路径不具备本候选的唯一字符表示和先行逻辑结构检查，严格前置验证仍有必要。

初次试跑将孤立转义代理字段名列入合法样例，严格 Reader 拒绝，与旧字段名反例一致；随后移入拒绝组并保留合法孤立代理字符串值测试。默认 Jackson 流式二进制对部分错误字符抛 IllegalArgumentException，已纳入对照的拒绝分类。严格候选先独立检查字符，使用 JDK decoder 恢复，不把这些默认异常或消息直接转交业务层。

## 4. 性能测量方法

UTF-8 的每种路径采用同一两属性对象、相同 id/name 值、字段重复/缺项及 token 检查。ONE 为一个 ASCII 对象，ASCII_BATCH 和 MIXED_BATCH 各 1000 项，名称分别为 user-i 和带中英文、补充字符的 用户-é-😀-i。阈值附加 32 项 ASCII、128 项 ASCII 和 128 项混合文本。根和每个对象计量相同的逻辑结构。各 JMH setup 逐项核对真实值。RAW_BYTES 与 VALIDATED_BYTES 单列缓存/合同差异，RAW_BYTES 只用来归因耗时。

byte[] 使用 Random(21) 固定输入，16 和 4096 项。每个线程预留 1 MiB 输出 Sink，重复使用，编码计入生成器、验证、封存复制等工作，解码从固定完整 byte[] 开始。相同读写逻辑 D/E/N 和有界输出，对比原始样例大小及每次转换的分配。实际 4095/4096/4097 B 的候选切换路径均验证正常值及非法原始字节拒绝，byte[] 各样例另按候选输入路径往返通过。追加测试不改变基准代码的既有数据路径。所有基准只覆盖热路径合法样例，未测连接、真实 RPC、网络缓冲、缓存竞争、用户 DTO 行为或非法流量延迟；性能数据不作为真实系统 PERF/ACC 通过。

## 5. 实测结果

主基准 24 组、补充阈值 6 组，共 30 个参数组合，每组两个 JVM、每个 JVM 五轮有效测量。以下耗时单位 µs/op，误差为 JMH 默认置信区间半宽，分配为 GC B/op 估算并四舍五入至整字节。完整每轮见 CSV。

### 5.1 UTF-8 读取

| 工作负载（业务字节） | 路径 | 耗时 ± 误差 | 分配 B/op |
|---|---|---:|---:|
| ONE (26 B) | READER | 1.95 ± 0.21 | 17440 |
| ONE (26 B) | CHARS | 0.35 ± 0.11 | 1064 |
| ONE (26 B) | VALIDATED_BYTES | 0.31 ± 0.03 | 1928 |
| ONE (26 B) | RAW_BYTES | 0.30 ± 0.10 | 1248 |
| SMALL_BATCH (919 B) | READER | 14.22 ± 7.28 | 23120 |
| SMALL_BATCH (919 B) | CHARS | 6.32 ± 0.83 | 8528 |
| MEDIUM_ASCII (3731 B) | READER | 27.25 ± 4.68 | 40905 |
| MEDIUM_ASCII (3731 B) | CHARS | 24.39 ± 3.09 | 31937 |
| MEDIUM_MIXED (5011 B) | READER | 34.98 ± 2.58 | 47105 |
| MEDIUM_MIXED (5011 B) | CHARS | 34.39 ± 2.63 | 40641 |
| ASCII_BATCH (29891 B) | READER | 146.24 ± 18.41 | 201166 |
| ASCII_BATCH (29891 B) | CHARS | 169.09 ± 38.96 | 243710 |
| ASCII_BATCH (29891 B) | VALIDATED_BYTES | 295.33 ± 241.36 | 88983 |
| ASCII_BATCH (29891 B) | RAW_BYTES | 298.84 ± 198.19 | 88309 |
| MIXED_BATCH (39891 B) | READER | 251.27 ± 45.66 | 249226 |
| MIXED_BATCH (39891 B) | CHARS | 336.66 ± 48.32 | 311714 |
| MIXED_BATCH (39891 B) | VALIDATED_BYTES | 294.60 ± 69.87 | 136987 |
| MIXED_BATCH (39891 B) | RAW_BYTES | 203.46 ± 65.04 | 136304 |

单对象及 919 B ASCII 列表中 CHARS 的均值和分配明显低于 READER。3731 B 处理分配仍较少，耗时误差范围有重叠；5011 B 混合字符样例耗时接近、分配也较少。两种千项负载 CHARS 分配更高，MIXED_BATCH 耗时明显上升。VALIDATED_BYTES 小对象耗时接近 CHARS，但存在名称规范化问题；DIRECT RAW 不满足编码合同。ASCII_BATCH 字节路径两 fork 波动较大，不能据均值判断稳定性能优势。阈值建议保守为 4096 B 的连续已接纳字节切片，候选分支在 4095/4096/4097 B 检查正确性，V2-04 核对其占用和真实收益后确定。阈值选择并非从测量推导全局最优点。

### 5.2 byte[] 转换

| 元素数量 | 路径 | 编码 B | 编码耗时 ± 误差 | 编码分配 B/op | 解码耗时 ± 误差 | 解码分配 B/op |
|---|---|---:|---:|---:|---:|---:|
| 16 | NUMBERS | 59 | 1.75 ± 0.25 | 16560 | 2.33 ± 0.47 | 17536 |
| 16 | B64_TEXT | 26 | 1.71 ± 0.23 | 16560 | 2.24 ± 0.60 | 17384 |
| 16 | B64_BUFFER | 26 | 1.65 ± 0.24 | 16176 | 2.17 ± 0.38 | 17348 |
| 4096 | NUMBERS | 14932 | 21.42 ± 1.44 | 31432 | 110.25 ± 26.49 | 27028 |
| 4096 | B64_TEXT | 5466 | 7.49 ± 0.48 | 32880 | 30.46 ± 11.02 | 58017 |
| 4096 | B64_BUFFER | 5466 | 7.56 ± 0.95 | 21616 | 23.19 ± 4.14 | 58009 |

4096 项 Base64 比数字减少 9466 B（63.39%），编码耗时均值约减少 65%，解码耗时均值降低 72%～79%；16 项的耗时误差范围重叠。B64_BUFFER 的编码分配约 21616 B，较 B64_TEXT 的 32880 B 低约 34%，直接 writeBinary 避免完整 Base64 文本。4096 项的两条 Base64 解码分配约 58 KB，高于数字数组约 27 KB，主要需要额外 JSON 字符物化及 ASCII/输出缓冲；这不是目标二进制数组提前创建的证据，也未细分堆栈分配。B64_TEXT 与 B64_BUFFER 解码的误差存在重叠，推荐优先简单的严格字符串验证加 JDK Decoder，编码采用 Core writeBinary。任意一种 Base64 读法均须先检查精确解码长度及规范尾位。独立编解码基准的结果可分别研判，未进行组合端到端性能实验。

## 6. 剩余事项

本轮实验范围为声明明确的固定对象、数组及输入切片，未接入服务方法目录全量计划、传输 ByteBuf、资源所有权、累积容量或业务调用。字符输入阈值、byte[] 表示及资源责任仍待评审。历史测量与样例在原工作区完成，未将相同标准扩展验证 CBOR。正式 ACC/PERF 后续按相应任务执行。

最终复跑独立脚本、V2-01 5 项、JSON A/B/C 与 S/A/K、DTO P/G/B/C/T/H/R 与 T 新路径以及根工程 mvn -B -ntp clean verify 32 项均通过；两个原有空 JAR 警告保留。JMH 重编译时有相同基准条目覆盖提示，主 24 组和补充 6 组均按预期参数生成。
