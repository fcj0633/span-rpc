# 序列化格式与对象映射对照实验

**实验编号** V2-FORMAT

**关联任务与设计** [D1-V2 序列化验证](../../../../04-development/tasks/D1-V2-序列化验证.md) · [格式与对象映射专项评审](../../../../03-design/06C-序列化格式与对象映射专项评审.md)

比较 Jackson JSON、CBOR、Kryo 的格式表示、绑定策略、资源保护差异与局部性能。

专项研究与固定样例基准已完成，等价保护、实际 RPC 和第二种编码的完整合同仍待验证。

| 文件 | 用途 |
|---|---|
| [Comparisons.java](Comparisons.java) | 格式与绑定行为对照、边界和并发探针 |
| [FormatBench.java](FormatBench.java) | JMH 编码与解码基准 |
| [ReadControl.java](ReadControl.java) | JMH 输入路径及 Databind 对照 |
| [measurements.csv](measurements.csv) | 历史 JMH 测量数据 |
| [observations.txt](observations.txt) | 历史功能观察输出 |
| [pom.xml](pom.xml) | 独立实验及 JMH 依赖 |
| [run.ps1](run.ps1) | 运行功能检查，可选 JMH 测量 |

2026-12-19，基线 [757ab75](https://github.com/fcj0633/span-rpc/commit/757ab758a53d1bf1207c121a6d74c39051979ed0)。[专项评审](../../../../03-design/06C-序列化格式与对象映射专项评审.md)解释取舍，[任务 §9](../../../../04-development/tasks/D1-V2-序列化验证.md)记录输入和测量计划。所有数据均为固定测试样例，未接入生产工程。比较候选实现的局部行为，不作为 ACC 或 PERF-05 通过证据。

## 1. 复现条件

Windows 11 amd64，Intel Core i5-13500HX（20 个逻辑处理器），Oracle JDK 21.0.10+8-LTS-217，Maven 3.9.14，PowerShell，JMH 1.37。Jackson Core、Databind、CBOR 2.21.10，annotations 2.21，Kryo 5.6.2（reflectasm 1.11.9、objenesis 3.4、minlog 1.3.1）。[独立 POM](pom.xml) 仅供 Maven 导出实验 classpath，所有依赖是 test 作用域，不在根 reactor。CBOR 实验 classpath 可见 Databind，实际手工流式路径未调用 ObjectMapper。正式依赖体积和打包冲突未评估。

在仓库根执行以下任一命令，第一次需访问 Maven 仓库或已有缓存。

```powershell
& ./docs/05-testing/experiments/serialization/format-and-mapping-comparison/run.ps1
& ./docs/05-testing/experiments/serialization/format-and-mapping-comparison/run.ps1 -Benchmark
```

[脚本](run.ps1)第一种运行测试向量，第二种先做相同检查再跑两组 JMH。javac --release 21，功能测试 -Xmx128m。每个 JMH 参数组合单线程、2 个独立 HotSpot JVM、-Xms256m -Xmx256m，每个 JVM 预热 4 × 300 ms、测量 5 × 300 ms，AverageTime，GC profiler，返回结果防止死代码消除。首次开发时 Comparisons 误读私有字段和漏引 CBORFactory，改用 getter 并补 import 后编译通过。先分别执行基准及追加对照、再汇总脚本，已复跑默认检查和核对 JMH 注册项。重编译时出现同名基准条目覆盖提示，注册列表仍为 encode、decode、read 三项。

本次[功能输出](observations.txt)及[26 组测量，含每轮耗时与分配](measurements.csv)已归档。复跑生成 target/results.json、controls.json、jmh.txt、read-control.txt 及 measurements.csv，不覆盖归档。CSV 中 f0、f1 是 JVM fork，后缀 0～4 为测量轮次。汇总保留均值和 [JMH 默认误差](https://github.com/openjdk/jmh/blob/1.37/jmh-core/src/main/java/org/openjdk/jmh/results/Result.java#L116-L140)（99.9% 置信区间半宽）。[gc.alloc.rate.norm](https://github.com/openjdk/jmh/blob/1.37/jmh-core/src/main/java/org/openjdk/jmh/profile/GCProfiler.java#L144-L161) 估算每次操作分配的字节，不代表峰值、持有量或消息长度。

## 2. 对照设计

[FormatBench](FormatBench.java) 使用 long id 和可空 String name 的公开 User。单个根为 User(1001,"Alice")，千项为 ArrayList，索引 i 从 0 到 999，id 为 1001+i，name 为 user- 加十进制 i。每个组合初始化后用独立接收实例恢复并逐项比较内容。没有随机更换负载，比较固定对象热路径。编码包括拷贝出精确 byte[]，各路线预先分配并重用 1 MiB 输出空间，解码从已有 byte[] 开始。构造工厂、注册、元数据准备及首次申请输出区未计入单次开销。

| 路径 | 实际工作与不对称之处 |
|---|---|
| JSON、CBOR | 同一套手写两槽访问、字段名、重复/缺项和数值检查。已知长度的数组和对象，读时逐项检查数量，根结束校验。JSON 按 06 候选使用 UTF-8 严格 Reader，CBOR 直接读取字节。未运行完整 MethodPlan、BeanIndex、N 计数或任意 DTO 绑定 |
| FIELD、BEAN | Kryo 显式注册，关闭引用，maxDepth=32，已知根类型，分别用默认字段或 User 的 BeanSerializer。接收方检查尾随、列表大小及实际元素类型，列表检查在读完之后。没有同等的字段名、先行数量和声明授权保护。自定义列表拦截实验不在 JMH 中 |
| read 对照 | [ReadControl](ReadControl.java) 重用相同的流式样例字节。STRICT_JSON、BYTES_JSON、BYTES_CBOR 使用同一 readUser，后两者直接读字节。BIND_JSON、BIND_CBOR 使用已准备的 ObjectReader，启用尾随检查，未补齐其余候选规则。作为归因对照，不等价于可替换实现 |

局限包括短时预热、每组仅两个 JVM、同一开发机未隔离其他负载、每次相同数据、只测合法输入热路径。未模拟网络、背压、缓冲交接、池争用、冷启动或完整 API。不同路径使用的输入、检查、容器预分配和缓冲复用不同。单次差异和相互重叠的误差区间不支持稳定排名。本表 1000 指每次完整列表，不能直接当作一个 DTO 的耗时。

## 3. 字节与局部测量

| 样例，单位 B | JSON | CBOR | FIELD | BEAN |
|---|---:|---:|---:|---:|
| 单 User | 26 | 18 | 7 | 8 |
| 1000 个 User | 29891 | 20893 | 9894 | 10894 |
| 4 项含 null、long 极值、中文、补充字符与空串 | 120 | 61 | 41 | 44 |
| Map 嵌套 List，含 null 元素、空表与 null 值 | 64 | 39 | 35 | 36 |
| 4096 字节，数字数组形式 | 14945 | 7427 | 未测 | 未测 |
| 同一 4096 字节，JSON Base64 或原生字节串 | 5466 | 4099 | 4098 | 4098 |

流式 Map 用交替键值数组，Kryo 使用注册的 LinkedHashMap 和 ArrayList。原始字节按照 (byte)i 循环，包含全部 256 个取值。Databind 另写同一千项列表得 JSON 29891、CBOR 21893 B，与显式给长度的 Core 路径有区别。表格是消息体，未加 RPC 头部、版本指纹、服务身份及传输分帧。

| 操作 | 路径 | 根规模 | µs/op ± 误差 | 分配 B/op |
|---|---|---:|---:|---:|
| decode | JSON | 1 | 1.098 ± 0.198 | 9304.0 |
| decode | CBOR | 1 | 0.307 ± 0.079 | 904.0 |
| decode | FIELD | 1 | 0.037 ± 0.007 | 200.0 |
| decode | BEAN | 1 | 0.049 ± 0.009 | 224.0 |
| decode | JSON | 1000 | 128.502 ± 25.248 | 192610.9 |
| decode | CBOR | 1000 | 174.382 ± 32.990 | 183852.0 |
| decode | FIELD | 1000 | 34.439 ± 6.822 | 76168.8 |
| decode | BEAN | 1000 | 41.237 ± 6.500 | 100168.9 |
| encode | JSON | 1 | 0.188 ± 0.025 | 344.0 |
| encode | CBOR | 1 | 0.209 ± 0.052 | 408.0 |
| encode | FIELD | 1 | 0.039 ± 0.008 | 24.0 |
| encode | BEAN | 1 | 0.045 ± 0.006 | 48.0 |
| encode | JSON | 1000 | 43.469 ± 7.565 | 30257.0 |
| encode | CBOR | 1000 | 29.160 ± 5.263 | 21336.7 |
| encode | FIELD | 1000 | 26.964 ± 4.813 | 9912.6 |
| encode | BEAN | 1000 | 30.589 ± 3.757 | 34912.7 |
| read | STRICT_JSON | 1 | 1.090 ± 0.105 | 9304.0 |
| read | BYTES_JSON | 1 | 0.307 ± 0.035 | 832.0 |
| read | BYTES_CBOR | 1 | 0.331 ± 0.098 | 904.0 |
| read | BIND_JSON | 1 | 0.243 ± 0.023 | 808.0 |
| read | BIND_CBOR | 1 | 0.303 ± 0.014 | 904.0 |
| read | STRICT_JSON | 1000 | 137.405 ± 55.200 | 192611.2 |
| read | BYTES_JSON | 1000 | 124.209 ± 35.531 | 192614.8 |
| read | BYTES_CBOR | 1000 | 189.903 ± 53.939 | 183823.2 |
| read | BIND_JSON | 1000 | 130.341 ± 17.829 | 111795.0 |
| read | BIND_CBOR | 1000 | 163.530 ± 17.086 | 111898.1 |

## 4. 边界、反例及失败恢复

[Comparisons](Comparisons.java) 的固定样例与观察如下。每个断言只对其所覆盖的路径成立，程序的 accepted 仅表示指定操作返回。

- **输入输出**。四条路径均正确恢复上述边界值和空集合。截断一字节、追加一个零字节、列表上限从 4 降到 3 均被库或外层拒绝，随后合法输入成功。单 User 输出限额等于实际长度可用，少一个字节均失败。JSON 和 CBOR 32 层读写成功，33 层均抛 StreamConstraintsException。Kryo 关闭引用后，自引用列表在设置深度上限的样例中抛 KryoException，随后合法对象可用。不据此认定完整循环检测。
- **读取路径**。UTF-8 均通过，额外提供带 BOM 的 UTF-16 时严格 Reader 抛 MalformedInputException，直接 byte[] 路径接受。单对象差距不能全算给格式。CBOR Map 的数字键 1 和文本键 "1" 在 currentName() 观察到相同文本。这个样例不代表普通字符串键会冲突。
- **字符与数字**。单独高代理 U+D800 在 JSON 值和两种 Kryo 样例往返，CBOR 写入抛 JsonGenerationException。double 的 -0.0、最小正值与最大有限值四路原始位相同。默认 JSON 写正负无穷及自构造 NaN 后读为字符串。CBOR 此组保留全部位，Kryo 此组保留无穷但改变 NaN 负载。未覆盖 float 全体和所有 NaN，未决定正式特殊值范围。
- **对象语义**。已知根、无类标签，发送端显式选择 Renamed(id,role)，接收端按 User(id,name) 恢复。严格具名读取拒绝未知属性，两种 Kryo 路径都得到 name=admin。它模拟不兼容声明，不是一次合法的版本升级。State 只为 name 提供访问器，内部还有测试字段 internalNote。FIELD 连同内部字段恢复且 getter/setter 各 0 次，BEAN 和两种 Databind 忽略内部字段且各 1 次。两种普通 Databind 缺 id 均得到 0。
- **构造计数**。用两个已注册的 Counter 元素（同一对象写两次，关闭引用）。外层上限 1 或声明只许 User 时，普通 Kryo 在外层拒绝前均已构造 2 个 Counter。两端为该类型配置相应字段或 Bean 绑定。改用仅针对 ArrayList.create 的大小拦截，两项拒绝时构造 0 个，单项再试构造 1 个。没有验证所有嵌套容器、非预期类的提前拒绝或任意类型加载。
- **长度观察**。Kryo 编码 33 字节后只保留长度前缀，Input 子类观察到 readBytes(33) 随后失败。分配顺序另查固定版本源码，实验未尝试大分配。仅限输入帧长度无法证明内部数组分配也符合预算。
- **并发**。四条路径各 4 个线程，线程内独享转换实例及缓冲，各做 100 对截断拒绝和合法往返。共 1600 对符合预期。没有跨线程共享 Kryo 或验证对象池。

未执行全量安全验收、完整 DTO/泛型图、实际 MethodCatalog 集成、独立消费者和提供者互通、长时故障、不同实现版本组合、端到端吞吐和延迟。此报告不增加 P0 前置要求。
