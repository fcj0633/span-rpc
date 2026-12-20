# Java 21 服务方法目录反射实验

**实验编号** SVC-REFLECT-01

**关联任务与设计** [D1-02 可信方法目录与声明类型](../../../../04-development/tasks/D1-02-可信方法目录与声明类型.md) · [服务身份与方法模型](../../../../03-design/02-服务身份与方法模型.md)

确认公开方法发现、继承及泛型绑定、桥接归一与反射访问行为，为可信方法目录提供依据。

历史反射实验已完成，适用边界见第 4 节。

| 文件 | 用途 |
|---|---|
| [probe/Fixtures.java](probe/Fixtures.java) | 接口继承、泛型和方法访问实验所用类型 |
| [consumer/Probe.java](consumer/Probe.java) | 公开成员、代理分派及访问行为 |
| [consumer/Extra.java](consumer/Extra.java) | 补充继承、泛型和同键视图样例 |
| [consumer/BridgeExtra.java](consumer/BridgeExtra.java) | 多层继承的桥接入口 |
| [consumer/ResolutionProbe.java](consumer/ResolutionProbe.java) | 声明类型解析和桥接目标匹配 |
| [consumer/GenericBridge.java](consumer/GenericBridge.java) | 泛型方法覆盖与擦除匹配反例 |
| [consumer/OverrideProbe.java](consumer/OverrideProbe.java) | 补充验证覆盖及桥接匹配 |

日期：2026-12-13。输入[D1-01 6aa5bb4](https://github.com/fcj0633/span-rpc/commit/6aa5bb49b6113ddd0986f7e8a64f401e698e0592)。问题：当前详细设计留下有效成员、桥接、协变返回、继承泛型、访问能力不确定性，需要先确定机制。独立实验，不依赖SpanRPC生产类、Maven、JSON库或网络；不属于V2完整类型恢复或ACC验收。

## 1. 规范与技术事实

| 机制 | Java21依据 | 对设计的影响 |
|---|---|---|
| 接口继承与覆盖 | [JLS 9.4.1](https://docs.oracle.com/javase/specs/jls/se21/html/jls-9.html#jls-9.4.1) | 继承范围受覆盖影响，不能把所有祖先抽象方法视为有效业务方法 |
| 类型擦除 | [JLS 4.6](https://docs.oracle.com/javase/specs/jls/se21/html/jls-4.html#jls-4.6) | 方法查找使用实际声明的擦除类型；上下文泛型另行解析 |
| 反射 | [Class.getMethods](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/Class.html#getMethods())、[Method](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/reflect/Method.html) | 有效公开成员包含继承，可能含bridge；同键返回协变和多声明必须归并，不依赖数组顺序 |
| 动态代理 | [Proxy](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/reflect/Proxy.html)、[InvocationHandler](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/reflect/InvocationHandler.html) | handler接收本地Method，不应假设它一定是最初源代码的静态接口声明 |
| 访问控制 | [AccessibleObject](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/reflect/AccessibleObject.html) | 只为已授权真实Method准备访问；模块限制不能强制绕过 |

## 2. 环境与复现

实际运行于Linux容器，OpenJDK 21.0.12.1（javac 21.0.12.1，2026-08-18发行构建），普通classpath。以下源码与实际实验一致。命令从本目录执行，迁移后的构建输出放在 target/classes。在 PowerShell 中可用 `New-Item -ItemType Directory -Force -Path target/classes` 创建目录，后续 javac 和 java 命令相同。

```bash
java -version
javac -version
mkdir -p target/classes
javac --release 21 -d target/classes probe/Fixtures.java consumer/Probe.java
java -cp target/classes consumer.Probe
javac --release 21 -d target/classes consumer/Extra.java
java -cp target/classes consumer.Extra
javac --release 21 -d target/classes consumer/BridgeExtra.java
java -cp target/classes consumer.BridgeExtra
javac --release 21 -cp target/classes -d target/classes consumer/ResolutionProbe.java
java -cp target/classes consumer.ResolutionProbe
```

实际所有javac及java命令均正常完成；ResolutionProbe的桥接唯一候选断言均未触发。该原型用字符串表示形状，只用于验证问题和最小匹配思路；生产设计使用TypeShape结构相等，不能复制字符串匹配代码当生产实现。以下选录实际输出与分析，不声称是完整日志或测试覆盖率。

## 3. 观察结果

| 场景 | 真实输出/观察 | 排除的错误方案 |
|---|---|---|
| Inherited extends Base<String> | Base.set原始Object，generic=T；get原始Object，generic=T | 直接使用Method的Class作为具体恢复类型 |
| Specialized extends Base<String>并覆盖set(String)、另有set(Integer) | getMethods含真实String、Integer和synthetic/default bridge Object；通过Base引用时handler收到Specialized.set(Object) bridge=true | 按MethodDescriptor局部校验直接拒绝合法父视图，或按Object可赋值性猜测重载 |
| Child覆盖父n为Integer、blocked为default | n真实Integer及bridge Number；blocked普通default；Parent.allowed继承保留 | 递归收集父抽象复活blocked；过滤所有default不区分bridge |
| Diamond extends A(Number), B(Integer) | 两个真实n()；handler两种父视图均收到B.n Integer | Map.put按反射顺序决定代表 |
| Merged extends GenericA<String>, ConcreteB | 两个真实put，擦除Object与String，handler分别收到各自声明 | 根据解析后的String合并网络键 |
| DefaultSpecialized | 普通default put(String)及bridge put(Object)，通过父视图handler收到bridge | 因桥接存在而远程执行普通default |
| OverString extends Over<String>，父有f(T)及f(String) | 两个真实f，擦除Object与String，解析后均String；javac接受接口声明 | 按上下文参数类型合并所有重载 |
| R3、Both、AB、VarArr | 同擦除键的不同泛型视图、raw/typed、具体返回及变参标志并存 | 不保留全部有效声明，只按第一个Method恢复类型 |
| ReAbstract | 子真实Integer抽象、协变bridge Number，父普通default被覆盖 | 永久禁用曾出现default的签名 |
| PublicChild继承包可见Hidden | canAccess=false，直接invoke抛IllegalAccessException；trySetAccessible=true，invoke返回ok | 认为public方法必然可直接跨包调用，或直接拒绝非public声明接口 |
| Deep extends Layer<String> | 解析read()返回List<String> | 只解析一层父接口 |
| D/H/L多层特化 | D的Object bridge→String；H的Object bridge→CharSequence声明（root绑定String）；L两种返回bridge→同一个String真实方法 | 只按方法名或运行时参数做桥接匹配 |

实际Probe部分输出：

```text
handler Specialized.set[class java.lang.String] -> void bridge=false default=false
handler Specialized.set[class java.lang.Object] -> void bridge=true default=true
handler Specialized.set[class java.lang.Integer] -> void bridge=false default=false
handler Child.blocked[] -> void bridge=false default=true
handler GenericA.put[class java.lang.Object] -> void bridge=false default=false
handler ConcreteB.put[class java.lang.String] -> void bridge=false default=false
handler DefaultSpecialized.put[class java.lang.Object] -> void bridge=true default=true
access declaring=Hidden canAccess=false
direct invocation=IllegalAccessException
trySetAccessible=true result=ok
```

ResolutionProbe完整实际输出：

```text
Inherited get[] => [] -> java.lang.String
Inherited set[class java.lang.Object] => [java.lang.String] -> void
Inherited nested[interface java.util.Map] => [java.util.Map<java.lang.String,java.util.List<java.lang.String>>] -> java.util.List<java.lang.String[]>
Deep read[] => [] -> java.util.List<java.lang.String>
OverString f[class java.lang.Object] => [java.lang.String] -> void
OverString f[class java.lang.String] => [java.lang.String] -> void
Merged put[class java.lang.Object] => [java.lang.String] -> void
Merged put[class java.lang.String] => [java.lang.String] -> void
Specialized bridge=get[] targets=[get[]/String default=false]
Specialized bridge=set[class java.lang.Object] targets=[set[class java.lang.String]/void default=false]
Child bridge=n[] targets=[n[]/Integer default=false]
DefaultSpecialized bridge=put[class java.lang.Object] targets=[put[class java.lang.String]/void default=true]
ReAbstract bridge=n[] targets=[n[]/Integer default=false]
D bridge=m[class java.lang.Object] targets=[m[class java.lang.String]/String default=false]
H bridge=m[class java.lang.Object] targets=[m[interface java.lang.CharSequence]/CharSequence default=false]
L bridge=get[] targets=[get[]/String default=false]
L bridge=get[] targets=[get[]/String default=false]
```

## 4. 设计取舍与证据边界

采用真实擦除签名索引与独立本地Method映射，保留真实不同擦除键；同键选择最具体返回并保留各声明视图；通过接口继承上下文绑定TypeVariable，桥接匹配基于可信原始声明与精确解析形状，非远程输入。普通default始终不能作为业务目标。访问准备仅针对已授权真实方法。正式算法与类接口见[02详细设计](../../../../03-design/02-服务身份与方法模型.md)，实施见[D1-02任务](../../../../04-development/tasks/D1-02-可信方法目录与声明类型.md)。

局限：这是Java21规范+具体javac/Proxy行为及最小解析/桥接原型的验证，不是生产目录完整实现、全部编译器/字节码情况证明或JVM版本兼容承诺。尚未运行生产D1-02测试、V2序列化、网络或并发验证。复杂合法继承若出现反例，必须先修正设计，不默认拒绝受正式需求支持的方法。V2必须进一步验证全部类型视图、数值/DTO/结构保护，D5需验证原生Proxy适用限制；不扩大或缩小正式功能。

## 5. 补充反例：精确类型形状相等不足以识别合法覆盖

初版研究原型仅比较上下文形状。进一步按照JLS 8.4.2/8.4.4检查合法覆盖，构造了GenericBridge三种声明，实际编译通过；旧原型均输出targets=[]并触发唯一性断言（实验主动捕获并记录）。不能据此拒绝整个合法接口，尤其不能影响其中其他合规业务方法。

| 声明 | 旧算法失败原因 | 修正 |
|---|---|---|
| Parent<T>的<U> T m(U)由Child的<V> String m(V)覆盖 | U/V属于不同Method，真实TypeVariable不同 | 按方法类型参数声明位置归一，比较对应bounds及参数 |
| 参数化List<T>由raw List方法覆盖且返回协变 | Parameterized与Named不相等 | 按方向比较候选声明与原声明在上下文中的擦除签名 |
| T绑定String，同时方法级<U>变为<V> | 接口绑定正确但方法变量身份不同 | 先解析接口上下文，再归一方法变量 |

真实执行（同一环境）：

```bash
javac --release 21 -cp target/classes -d target/classes consumer/GenericBridge.java
java -cp target/classes consumer.GenericBridge
javac --release 21 -cp target/classes -d target/classes consumer/OverrideProbe.java
java -cp target/classes consumer.OverrideProbe
```

前一个实验的旧匹配失败已确认；后一个实验对新旧共七个桥接入口匹配均得到一个真实候选，断言通过。实际输出：

```text
C bridge=m[class java.lang.Object] candidates=[public abstract <V> java.lang.String consumer.GenericBridge$C.m(V)]
RawC bridge=m[interface java.util.List] candidates=[public abstract java.lang.String consumer.GenericBridge$RawC.m(java.util.List)]
C2 bridge=m[class java.lang.Object, class java.lang.Object] candidates=[public abstract <V> java.lang.String consumer.GenericBridge$C2.m(java.lang.String,V)]
Specialized bridge=get[] candidates=[public abstract java.lang.String probe.Fixtures$Specialized.get()]
Specialized bridge=set[class java.lang.Object] candidates=[public abstract void probe.Fixtures$Specialized.set(java.lang.String)]
DefaultSpecialized bridge=put[class java.lang.Object] candidates=[public default void probe.Fixtures$DefaultSpecialized.put(java.lang.String)]
H bridge=m[class java.lang.Object] candidates=[public abstract T consumer.BridgeExtra$G.m(T)]
```

上列实际打印为七行（七个入口）；三个新增反例及四个原用例入口均成功。OverrideProbe为限定fixture的字符串原型，不等同完整JLS算法；正式设计采用TypeShape结构、方法变量比较槽位、bounds及上下文擦除，明确失败分支。raw及未绑定泛型仍不意味着V2承诺支持；普通default源候选只用来阻断远程映射。研究证据的用途是排除错误机制，不能冒充生产测试。
