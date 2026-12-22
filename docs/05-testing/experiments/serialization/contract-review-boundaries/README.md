# V2-05 共同合同复核边界实验

关联 [06H 综合设计](../../../../03-design/06H-序列化实施合同与准入评审.md)、[D1-V2 §17](../../../../04-development/tasks/D1-V2-序列化验证.md#17-v2-05-综合复核与开发准入)。输入 648f810bdf62091c56a5aa4b04d2e840861c4c8d。对应 RPC-02/04、PRO-05/06、NFR-01/17/18、EXT-01，ACC-02/03/04/06/22 的局部边界。Java 21、Maven 3.9.14、既有 Jackson 2.21.10 实验 classpath。

## 1. 文件与运行

- ReviewFixture.java：同名服务接口、有 JsonIgnore 的 Bean，以及16级重复实参泛型接口。
- ReviewProbe.java：真实 MethodCatalog、隔离类加载器、访问句柄、自定义 equals、资源对象和输入预读反例。
- run.ps1：使用 V2-01 依赖和实际 core 源码编译，运行断言。

```powershell
& docs/05-testing/experiments/serialization/contract-review-boundaries/run.ps1
```

## 2. 操作、预期与实际结果

| 编号 | 操作及判据 | 实际结果与影响 |
|---|---|---|
| Q1 | 用独立 URLClassLoader 加载同名接口及 Bean，分别构建真实目录，检查签名、TypeShape 与本地 Method 映射 | 同名及同 wire key，完整 TypeShape 不等，另一目录的 Method 无法解析。必须按本地 Class 和目录实例隔离，不按名称共享元数据 |
| Q2 | 独立加载器只包含编译后的样例，父加载器使用 platform，不提供 Jackson 注解依赖；观察 getter 的运行时注解及公开访问 | 有依赖时注解数1，缺依赖时注解数0，getter/setter 仍可访问。反射扫描无法保证发现缺失依赖中的忽略语义 |
| Q3 | 两个源 DTO 的 equals/hashCode 使用相同传输属性及不同私有 hidden 状态；分别按单个传输属性写出并恢复进普通 Set；默认身份相等对照 | 源 Set 有两个成员，输出两项同属性对象，第二次恢复 add false，受控拒绝；默认身份比较的独立恢复对象保留两个成员。禁止静默合并、不得要求编码器重建对象或二次 getter 以推测对端相等 |
| Q4 | 具有公开无参、getter/setter 的 AutoCloseable 类 | 属性形状条件满足，同时属于资源类候选；对象用途分类仍需要明确合同 |
| Q5 | Reader 解析两个相邻 JSON 根，检查第一次根闭合后底层输入可用字节及 parser.nextToken | 底层字节已经耗尽，下一 token 仍是 START_ARRAY。核心流耗尽校验不能代替 parser 逻辑单根判据 |
| Q6 | 禁用 INCLUDE_SOURCE_IN_LOCATION、maxRawContentLength(0)、maxErrorTokenLength(64)，解析带模拟敏感标记的长非法 token | 错误文本仍包含非法 token 的前缀（含模拟标记），长度小于原输入。库诊断限额与框架安全错误映射分别处理，禁止转发原异常文本 |
| Q7 | 16层接口继承逐级将 T 替换为 Pair<T,T>，以实际 MethodCatalog.inspect 构建服务，之后计数结果形状逻辑展开和不同对象身份 | 目录正常建成，逻辑出现196606次，不同形状对象身份33个，已经超过拟定 codec 65536工作量。后置 PlanPreparer 不能约束此前的目录解析与递归比较，须补齐目录构建阶段预算 |

Q1～Q7 达到观察判据。注解扫描、资源类别及 equals 规则属于设计评审输入，具体兼容范围待负责人确认。Q1 使用不同本地类加载器，并不表示支持不同 Java 类型版本自动兼容。样例绑定只覆盖一个 String 属性，不是完整 DTO 实现。Q3 源对象不能满足推荐的基于传输状态稳定相等约定，框架必须拒绝重复恢复结果，而无法在准备期证明任意 equals/hashCode 语义。Q6 使用固定模拟标记，没有真实用户数据。Q7 的逻辑节点计数在 inspect 返回后执行，证明结构规模及预算前置缺口，不是 inspect 的确切 CPU/内存测量，也没有施加更大规模造成 OOM。未进行 JPMS 命名模块、真实 RPC、性能或正式 ACC 验收。

## 3. D1-02A 补强后的复验

2026-12-22，使用 Oracle JDK21.0.10、Jackson 2.21.10、原脚本（-Xmx64m）和实际补强后的 core 运行。上表保留首次实验历史证据。Q1～Q6 判据全部通过。Q7 当前预期为16层接口在 MethodCatalog.inspect 返回前拒绝，3层对照目录完整构建。

实际退出0，Q7 输出如下。

```text
Q7 deep directory rejected: Directory work limit exceeded
Q7 small directory built, shape logical occurrences=22, distinct object identities=7
```

目录前置工作量保护已取得生产局部证据。完整验收及剩余边界见 [D1-02A §5](../../../../04-development/tasks/D1-02A-可信方法目录有界准备补强.md#5-实施与验收记录)。
