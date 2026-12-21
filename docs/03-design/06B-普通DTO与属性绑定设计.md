# 06B 普通 DTO 与属性绑定设计

2026-12-19 · DESIGN-PRO / D1-V2 / V2-02 · Java 21 · 需求 1.10 · 基线 [d0f401e](https://github.com/fcj0633/span-rpc/commit/d0f401e916833746a7227d6b07ab937329c5d092)

**总体路线已确认，以下 DTO 细则为候选，待评审。** 沿用 [06 §3](06-RPC协议与序列化设计.md) 的 TypeShape、轻量 MethodPlan、BeanIndex，优先 Jackson Core。本文细化普通 DTO，其他标量、Map 表示、集合、同键方法合并和总容量仍按各自任务推进。未引入生产依赖。

行为依据为 [RPC-02～05 及 §4](../01-requirements/functional/02-远程方法调用.md)、[PRO-05～08](../01-requirements/functional/03-网络通信与协议.md)、SVC-07、ERR-01～04、EXT-01、NFR-01/05/17～19/22～23，[ACC-03/04/06/19/22](../01-requirements/需求验收标准.md) 的局部判据。涉及 OPEN-01/03/09/11。[实验报告](../05-testing/experiments/serialization/dto-property-binding/README.md)区分实测和仍待证明的部分。

## 1. 一份普通 DTO 的合同

推荐用**明确声明、可公开构造、每项业务数据都能成对读写的普通 JavaBean**。线上只传属性名与值。属性的目标类型取自双方本地的兼容声明，线上没有类名、访问器名、构造器参数或属性序号。

以 `Item` 为例，公开无参构造，私有 int id 和 String name，各有一对公开访问器。若服务返回 Item，下面两份数据的含义不同。

| 返回数据片段 | 处理 |
|---|---|
| `{"name":null,"id":7}` | 合法。先收齐两个槽，再按 id、name 赋值。null 是 name 的显式值 |
| `{"id":7}` | 候选规则拒绝。没有证据表明未出现的属性应取 null、构造器默认值还是其他数据 |
| `{"id":null,"name":"A"}` | 拒绝，基本类型不能写入 null |
| `{"id":7,"\u0069d":8,"name":"A"}` | 解码字段名后两个 id 对应同槽，拒绝重复 |
| `{"id":7,"name":"A","@type":"X"}` | 拒绝未知属性。任何外部字符串都不能决定恢复类 |
| `null` | 在允许引用空值的槽位合法，直接返回 null，不构造 Item |

严格字段集合让双端版本不兼容尽早显现。代价是直接增删属性可能导致旧端失败，需根据共享接口和服务版本协调发布。当前不提供默认值迁移、自动忽略新字段或 schema 协商。

## 2. 参考机制与取舍

| 路径 | 实现证据 | 收益、风险与取舍 |
|---|---|---|
| JDK JavaBeans 自省 | [OpenJDK 21.0.10 PropertyInfo](https://github.com/openjdk/jdk21u/blob/jdk-21.0.10-ga/src/java.desktop/share/classes/com/sun/beans/introspect/PropertyInfo.java#L70-L102) 从多个读写方法择优，[Introspector.decapitalize](https://github.com/openjdk/jdk21u/blob/jdk-21.0.10-ga/src/java.desktop/share/classes/java/beans/Introspector.java#L287-L298) 保留双大写开头 | 命名容易解释。但只查看最终 PropertyDescriptor 可能看不到原始歧义。测试对照用 Introspector，生产候选只复用其命名语义，避免依赖 BeanInfo 和 java.desktop 自省缓存 |
| Jackson Databind | [POJOPropertyBuilder](https://github.com/FasterXML/jackson-databind/blob/jackson-databind-2.21.10/src/main/java/com/fasterxml/jackson/databind/introspect/POJOPropertyBuilder.java#L391-L431) 有 getter 选择优先级，[JsonIgnore](https://github.com/FasterXML/jackson-annotations/blob/jackson-annotations-2.21/src/main/java/com/fasterxml/jackson/annotation/JsonIgnore.java) 可改变映射 | 自动绑定方便，默认名称和冲突决策可能不同。保留作对照，选择 Core 后必须自己说明哪些属性可传 |
| Spring Framework 6.2.12 | [GenericTypeAwarePropertyDescriptor](https://github.com/spring-projects/spring-framework/blob/v6.2.12/spring-beans/src/main/java/org/springframework/beans/GenericTypeAwarePropertyDescriptor.java#L70-L136) 处理桥接、歧义写方法和所在类的泛型上下文 | 借鉴先处理实际声明及上下文的思路。无需 Spring 依赖或通用 BeanWrapper |
| Gson 2.13.2 | [ReflectiveTypeAdapterFactory](https://github.com/google/gson/blob/gson-parent-2.13.2/gson/src/main/java/com/google/gson/internal/bind/ReflectiveTypeAdapterFactory.java#L278-L390) 沿类层次准备字段并检查名称冲突 | 预备元数据和查重值得复用。直接字段绑定绕过 setter，涉及私有访问、隐藏字段与属性两套语义，暂不采纳 |
| 显式扫描公共方法 | [Class.getMethods](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/Class.html#getMethods()) 返回顺序不固定，[Method.isBridge](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/reflect/Method.html#isBridge()) 可辨别编译器桥接 | **推荐**。候选集合、泛型形状和冲突均可检查。需承担 §4 的名称、继承、可访问性和边界测试 |

实验 P 的 Flags 同时有 isEnabled 返回 true 和 getEnabled 返回 false。JDK 选择 isEnabled，Jackson 默认输出 false。getURL 在 JDK 中是 URL，Jackson 默认写 url。即使两种选择都有各自依据，若让编码库决定，同一 Java 接口更换编码可能更改值或属性名。因此建议名称由共同合同决定，歧义在准备期明确拒绝。

进一步结合 H/R 组核对三种机制的边界。

- JLS 21 §8.4.8 定义继承、覆盖和返回类型替代规则，Class.getMethods() 基于有效公开成员提供候选集合。对已经编译完成的普通具体类，框架可以利用 JDK 的成员选择，不必重新模拟全部 Java 覆盖规则。[JLS 21](https://docs.oracle.com/javase/specs/jls/se21/html/jls-8.html#jls-8.4.8) · [Class.getMethods](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/Class.html#getMethods())
- Spring 6.2.12 在 GenericTypeAwarePropertyDescriptor 中按实际 Bean 类解析访问器类型，在 BridgeMethodResolver 中从桥接声明类出发并找父声明，还专门提供可见性桥判断。该实现覆盖不同编译器及一般框架场景，可以借鉴上下文与候选筛选方式。Spring 也允许在部分匹配情形使用较宽松的选择或继续使用原方法，SpanRPC 的普通 DTO 需要更明确的唯一属性与完整类型约束。[GenericTypeAwarePropertyDescriptor](https://github.com/spring-projects/spring-framework/blob/v6.2.12/spring-beans/src/main/java/org/springframework/beans/GenericTypeAwarePropertyDescriptor.java) · [BridgeMethodResolver](https://github.com/spring-projects/spring-framework/blob/v6.2.12/spring-core/src/main/java/org/springframework/core/BridgeMethodResolver.java)
- Jackson Databind 2.21.10 的 ClassStack 保存类型解析过程中的类栈，支持记录并补全 ResolvedRecursiveType 回指。可以借鉴有限元数据回指的方式。SpanRPC 的 DTO 属性闭包具有具体泛型实参及方法级支持约束，直接按原始 Class 截断会错误合并 Alternating<String,Long> 与 Alternating<Long,String>。[ClassStack](https://github.com/FasterXML/jackson-databind/blob/jackson-databind-2.21.10/src/main/java/com/fasterxml/jackson/databind/type/ClassStack.java) · [TypeFactory](https://github.com/FasterXML/jackson-databind/blob/jackson-databind-2.21.10/src/main/java/com/fasterxml/jackson/databind/type/TypeFactory.java)

本轮实际比较 JDK Introspector 与 Jackson 属性描述、候选访问器及桥接字节码。Spring 为固定版本源码研究，未引入其依赖或实际运行。H 组的 WrongSplit、Overloaded、VisibilityOverload、LateVisibility 在普通属性发现中可能仍呈现读写属性，说明描述存在并不等于满足 RPC 的严格属性合同。

## 3. 支持范围和受信边界

下表只适用于普通 DTO。标量、枚举、数组和容器先走其专门分支。某类未命中专门分支时不能把所有剩余类直接当 Bean。

| 对象特征 | 首批建议 | 原因或替代做法 |
|---|---|---|
| 公共具体顶层类、公共静态成员类 | 支持，嵌套外层也须公开，构造器及有效读写方法均须可公开访问 | 不依赖外部实例，不取得私有访问权限。final 类可以使用 |
| 公开无参构造，至少一个完整属性 | 要求满足 | 不选带参构造、不使用参数名、构造器注解或绕过构造的分配 |
| 公共父类的继承属性、公共接口默认访问器、静态嵌套 Bean、形状完整的泛型属性 | 建议支持，递归校验全部可达属性 | `Parent<String>` 与 `Parent<Long>` 不得误用同一份属性绑定 |
| Node 类型递归，值为有限无环图 | 支持并遵守结构限额 | 类型图可回指，值图沿当前路径检查身份，不保持引用同一性 |
| 实际对象为声明类的子类或代理 | 候选先拒绝，即使没有明显新增字段 | 最容易防止静态写出时丢数据。比只拒绝有损子类更严格，需要负责人确认。若声明本身是已准入的具体子类，则按该声明处理完整继承属性 |
| record、非静态成员、匿名/局部/隐藏类、抽象类、接口、无公开无参构造 | 不进入首批普通 Bean 路径 | 对应构造、外部 owner 或多态规则不同。可用普通传输对象显式转换 |
| 公开实例字段、只读/只写、同名冲突、链式 setter、索引属性 | 保守建议拒绝整个 DTO，即使公开字段恰有同名访问器也待确认 | 字段与方法可能不是同一份状态。只忽略某个候选会隐藏业务数据。静态常量和非公开实现字段不参与映射 |
| raw、未绑定变量、通配符、上下文冲突、非 String Map 键 | 不生成可用属性计划 | 不把不确定位置转换成 Object。类型资格在准备时检查，不能因本次传入 null 而绕过 |
| Throwable、Class、反射、可执行对象、流、文件、连接、线程和平台内部类型 | 不准通过普通 Bean 分支 | RPC-04 的数据对象边界优先。日期时间等不承诺类型不得偶然落入通用绑定 |

**本地信任前提。** 入口只能来自本地暴露或引用的可信声明及其经验证的属性闭包。禁止从网络选择类型、扫描 classpath 自动登记、深反射或通过构造器猜测类的用途。只允许应用明确作为数据载体使用的类。类中混有资源、秘密、业务副作用或依赖身份的状态时，应另建只含可传输属性的 DTO。对任意第三方业务类，反射无法证明它是纯数据类。准备期必须先按既定类型分类排除禁用族，具体资源类、框架代理及任意执行对象如何可靠识别仍需负例和边界评审，不能以“存在 getter”作为安全证明。

**注解风险。** 实验 Alias 的 getSecret 带 @JsonIgnore，Databind 不写该属性，JDK 自省仍返回 secret。Core 自身不会兑现 Databind 的属性注解。推荐专用 DTO，明确全部合格属性都会传输，禁止依靠其他库的忽略、别名、多态、transient 或私有字段可见性实现保密。对能识别的冲突元数据，建议在准备时拒绝并报告属性位置，不自行实现注解解释器。注解依赖缺失、继承与组合注解可能无法完整识别，不能把扫描当作防泄露措施。具体冲突检测集合与是否要求显式选入见 §8。

## 4. 属性解析算法

### 4.1 从完整形状开始

[InterfaceTypeResolver](../../span-rpc-core/src/main/java/edu/swu/fcj/spanrpc/model/InterfaceTypeResolver.java) 是 model 包内的服务接口解析器，已经为 ServiceMethod 提供根形状。DTO 还涉及具体类、父类和接口。建议在编解码准备内部保留一个有限的反射 Type 替换与上下文遍历机制，沿用 TypeShape。[06F §4.4](06F-方法级多视图与计划准备设计.md) 的协变投影可复用其中的类型替换、深度及工作计量。已验收的服务目录继续负责接口根声明和桥接，无需增加公开 TypeFactory。

1. 从 MethodPlan 的候选根进入。按 §4.5 先检查深度和工作量，再进行结构比较、散列或者展开。Named(C) 不能留下未绑定类变量。Parameterized(C, owner, args) 校验实参个数、所属类及 owner。公共静态成员类的 owner 用于校验声明身份，不向它借用外部实例的变量。非静态成员类按 §3 拒绝。
2. 用本地临时表 `Map<Class<?>, Map<TypeVariable<?>, TypeShape>>` 表示**当前根形状**下各祖先的绑定。TypeVariable 按声明身份及相等语义使用，方法自己的 T 与类的同名 T 独立。对相同 Class 的两个完整根（例如 Diamond<String> 和 Diamond<Long>）分别准备。
3. 从根沿 generic superclass 和 generic interfaces 边遍历。先在当前环境中递归替换边的实参，再以父声明变量建立绑定。数组递归替换组件，参数化类型处理 owner 和各实参，未解析变量保留 Variable，通配符保留 Wildcard 供诊断。按 Class 身份登记祖先，遇重复路径时比较环境，等价则停止该分支，有冲突则失败。到 Object 停止。所有替换及结构比较受 §4.5 限制。
4. 取每个 getter / setter 自身的 declaringClass 环境分别解析返回值及唯一参数，随后比较完整 TypeShape。这里必须相等，包括实际 Class、实参、owner、数组层数和 primitive 区别。不得用擦除可赋值关系放宽配对，也不得以原始反射 Type 判定差异。含方法级变量或其他未解析形状的真实属性不进入可用计划。
5. 完整属性形状进入 §4.5 的闭包验证。临时的祖先绑定、原始 Method 和桥接证据随准备结束释放；冻结索引只保留 §4.4 数据。

例如 Split extends ReadBase<Long>，继承的 getter 来自 ReadBase<T>，子类 setter 接收 Long。原始 T 和 Long 不相等，但绑定后的形状都是 Long。反过来 setter 接收 String 时失败。[H 组](../05-testing/experiments/serialization/dto-property-binding/README.md#6-h--继承泛型及桥接)实测此差异，并验证接口默认访问器的菱形路径、List<Long[]>、同一泛型原始类的两个实参、方法变量及 raw。DTO 的默认访问器属于本地对象映射，与 SVC-07 对远程接口默认业务方法的限制分别处理。

在准备过程中不调用业务访问器。公开方法句柄可以调用擦除后的 setter，并不能保证嵌套泛型数据正确，子值仍需按计划恢复及验证。

### 4.2 属性候选与名称

先收集，再比较。按方法名、声明类二进制名、擦除参数及返回名稳定排序仅用于生成可复现诊断。选择结果不依赖反射顺序。

| 方法形状 | 映射 |
|---|---|
| public 实例、零参、非 void 的 getX | 读属性 |
| public 实例、零参、返回 primitive boolean 的 isX | 读属性。Boolean 包装类使用 getX |
| public 实例、一个参数、返回 void 的 setX | 写属性 |
| Object.getClass、静态方法、无对应前缀的业务方法 | 不作为属性，绝不调用 |
| 同一后缀出现多个真正不同的 getter/setter、仅有链式 setter、索引式读写或不完整的属性对 | 准备失败。不能凭声明顺序或对端值选择重载 |
| bridge / synthetic | 不直接当作独立属性。保留证据，按 §4.3 识别缺口 |

前缀区分大小写，后缀非空。get/set 按上述参数个数收集。is 后缀建议仅在首字符大写时进入布尔候选检查，避免把 island() 当作 land。对成对索引访问 getX(int) 或 setX(int,V) 视为不支持的索引候选。无关辅助方法不参与。已构成候选但返回 void 的 getter、返回非 void 的单参 setter、Boolean isX 不静默消失。有方法级未绑定类型变量的属性报不支持。对可能误识别为候选的 get/set 前缀辅助方法，建议将业务逻辑移出 DTO，具体兼容范围待评审。

属性名按 JavaBeans decapitalize 语义计算。后缀前两个 char 都是大写时保持原样，否则只对首 char 做 Character.toLowerCase，不按区域设置整体转小写。`getURL → URL`，`getUserId → userId`，`getX` 与 `getx` 都会得到 x。后一种碰撞直接拒绝。按精确属性名索引，不做别名、大小写容错、Unicode 规范化或嵌套路径解释。准备时检查名称能以当前编码无损写读且在限值内。

### 4.3 有效方法、桥接与访问权限

#### 4.3.1 优先使用 JDK 的公开有效方法

对可信且符合 §3 的具体 DTO，使用 getMethods() 提取公共实例访问器。由 JDK 处理通常的继承和覆盖。过滤 Object 方法、静态方法及无关方法，按 §4.2 分组，Method.equals 相同条目可去重。真实候选中出现多读或多写时拒绝，不另写一个通用 Java 方法覆盖引擎。排序仅用于可复现的诊断、遍历及资源检查。若具体类的合法普通属性仍无法唯一确定，保留反例并复核规则。

真实 getter 与 setter 可以来自不同父类或接口。普通 DTO 的两个方向统一使用自身完整上下文，从候选方法准备公开句柄。对声明为抽象、非公开或最终不可访问的方法，需要验证具体有效入口，不能根据私有实现猜测方法。公共接口默认访问器可以作为真正的本地入口。属性不得包含方法级泛型变量。

#### 4.3.2 桥接只在存在时验证

Java 编译器可能因泛型覆盖、协变返回或访问可见性生成桥接。不能将所有 bridge/synthetic 方法简单跳过，也无需在每个普通 Bean 上构建完整覆盖关系图。建议以 H 组通过的有限证明为起点。

1. 从 getMethods() 分离真实属性候选、桥接和其他 synthetic 方法。属性候选中的 synthetic 非 bridge 无法建立明确证据时拒绝。每个桥接单独处理。
2. **使用桥接声明类的上下文。** 若桥接声明类本身有类型变量，以它们的 Variable 形状作为符号实参，建立该类及祖先绑定，不能使用最终 Bean 的已绑定实参提前合并方法。收集该类祖先中公共实例真实方法，要求方法名、擦除参数列表及擦除返回值均匹配桥接的 JVM 描述。
3. 在桥接声明类的 getMethods() 真实候选中筛选相同 Java 名称和参数数，检查擦除参数及返回类型方向。setter 对每个匹配祖先的完整参数形状要求相等。getter 允许相同形状或可证明的协变，例如 Long 与 Number、String[] 与 Object、List<Long> 向 Collection<Long> 投影。投影复用 §4.1 的祖先环境，参数化类型比较实际泛型参数与 owner，数组按组件处理。原始泛型、无法解析的变量和未证明的投影不得按擦除可赋值猜测。完全相同的符号变量可以用于桥接证明，最终属性仍须完整。
4. 只有存在祖先且候选唯一，并对全部匹配祖先满足上述条件时，才将桥接作为别名排除。桥接声明的目标可能继承自另一个公开父类。回到最终 DTO，核对同名同方向的唯一真实有效候选与该目标的声明继承关系及上下文类型兼容性。若真实重载仍有多个，拒绝。此步骤仅证明桥接可从属性候选排除，不据此调用 bridge。
5. 可见性桥没有唯一真实目标时，按候选规则报告属性位置并拒绝该 DTO。它可能是合法可调用的入口，放宽需要绑定原始非公开声明的具体类型、验证公开转发及元数据，属于额外的支持范围，见 §8。

H 组发现的关键反例为 LateVisibility<U extends CharSequence> 继承非公开 HiddenGeneric<String> 的 setValue(T)，同时声明 setValue(U)。当服务声明 LateVisibility<String> 时，两种 setter 在最终根中都解析为 String，但桥接字节码实际调用 HiddenGeneric.setValue(Object)。只有在桥接声明类中保留 U 和 String 的差异，才能避免把可见性桥错误归到另一个 setter。另一个 VisibilityOverload 的 Object 桥与 String 重载也验证了此风险。

协变证明仅限处理桥接别名，真实 getter 与 setter 仍按 §4.1 比较完整形状。当前实验取固定样例，不能覆盖所有合法编译器桥接形式。对泛型方法覆盖、需擦除迁移的泛型父声明或超出候选证明的可见性桥，提交明确诊断与样例供评审。

#### 4.3.3 访问方式

推荐 MethodHandles.publicLookup().unreflectConstructor / unreflect，在准备阶段验证能否公开访问，句柄固定元数（asFixedArity）。普通反射也能实现该功能，选择句柄主要为了冻结访问能力及统一入口，尚无性能优越性的实测结论。H 组验证含 String... 的 setter 以 String[] 作为单个属性参数，并观察可见性桥本身经 publicLookup 调用成功。公开访问能力和属性准入需要分别验证。禁止 setAccessible 或私人 Lookup 补救。强模块定向导出、不同类加载器及不可见注解依赖仍需复核。

### 4.4 BeanIndex 的最小内容

| 位置 | 候选数据与不变量 |
|---|---|
| BeanIndex | 在已绑定服务目录中按完整 TypeShape 查 BeanAccess。冻结后只读，索引不存在视为计划错误。网络不能补注册类型 |
| BeanAccess | 具体 Class、零参构造句柄、按 String.compareTo 自然序排列的属性槽、名称到槽位索引。槽号仅用于本地数组，线上没有编号 |
| 属性槽 | 属性名、解析后的 TypeShape、唯一 getter 和 setter 句柄。不暴露可更改访问状态的反射对象，不保存业务实例 |
| 单次操作 | 当前路径、剩余深度和值预算、已见槽位、值数组、暂存和停止信号。每次独立创建，不放入共享 BeanIndex |

准备阶段没有业务对象，禁止调用构造器、getter、setter 测试可用性。只验证签名和访问能力。H/R 组与原固定对象实验均只覆盖隔离样例，运行时元数据仍保持上表最小内容。

### 4.5 有限类型闭包及准备事务

#### 4.5.1 区分三类递归

| 声明或值 | 机制 |
|---|---|
| Node.next:Node、A→B→A | 同一完整形状重现，是有限类型图中的回边。允许准备，不递归复制 BeanAccess |
| Alternating<T,U>.next:Alternating<U,T> | 原始类相同但完整形状可能不同。分别保存两个实参实例，直至完整形状再次出现 |
| Grow<T>.next:Grow<List<T>>、DoubleGrow<T>.next:DoubleGrow<Duo<T,T>> | 完整形状持续增加。达到准备期限额时报告资源错误 |
| 实际值为祖先回指 | 在写入当前路径再次遇到同一对象身份时拒绝。合法共享对象可按值重复传输 |

类型依赖的边由属性槽 TypeShape、数组组件和容器实参自然表示。运行时只存 BeanAccess 表，通过完整形状回指，避免全量整数类型表和专门的递归占位类型。

#### 4.5.2 推荐以单个方法为准备事务

上一候选使用全服务类型依赖图及反向失败传播。它可以集中传播坏节点，但需要维护反向边、失败状态以及循环中的传递闭包。当前方法和 DTO 规模较小，且线上的路由本来以方法为单位。推荐先对每个 MethodPlan 的全部参数和返回根检查闭包，只有整个方法通过才合并局部 BeanAccess。已成功方法的完整闭包可以复用。

准备状态全部为本地临时变量。

| 状态 | 含义 |
|---|---|
| completedBeans | 已成功方法的完整可达 BeanAccess 汇总，内部临时状态，准备结束前不对外发布 |
| visited | 当前方法已展开的完整 TypeShape，含容器及标量 |
| stagedBeans | 当前方法待提交的 BeanAccess，属性以 TypeShape 回指 |
| pending | 当前方法待处理的参数、返回及子属性形状 |
| attemptedShapes / work | 本次目录准备已尝试的不同完整形状及累计工作量，失败后也不退还 |

```text
按稳定方法键顺序准备（同键视图先由 V2-03 解析）：
    pending = 该方法所有参数形状及非 void 返回形状
    visited = 空集合
    stagedBeans = 空映射
    while pending 未空:
        shape = pending 移出一个
        校验逻辑形状深度、计量工作量，登记目录尝试形状
        若 visited 已含 shape：继续
        若 completedBeans 已含 shape：继续
        将 shape 加到 visited
        若标量：按类型合同校验后结束本节点
        若数组或容器：检查声明，追加组件/元素/键值形状
        若 DTO：校验准入，准备属性槽，再追加全部属性形状
                将访问元数据放入 stagedBeans
        否则：方法的类型合同失败
    若整个方法通过：completedBeans 合并 stagedBeans
                    暂存 Ready(参数/返回形状)
    若类型不支持：丢弃该方法的暂存元数据，记录本地原因
    若准备资源耗尽或内部异常：停止整个目录准备，不发布部分结果
所有方法依 V2-03 的混合接口规则处理完毕后：
    冻结一份 BeanIndex，构造不可变计划映射，一次发布
```

整个方法通过后，其每个 Bean 的可达闭包都包含在 completedBeans 中，下一方法碰到该 Bean 可跳过再次展开。单个失败方法触及的无效循环节点或未完成访问器不会污染其他方法；失败类型若再次出现可以重新检查，累计工作量限制防止重复准备失控。暂不增加全局负缓存、反向依赖图或强连通分量分析。[06F §5～6](06F-方法级多视图与计划准备设计.md) 已按 V2-03 的混合接口实验细化单方法失败、全不支持与整体失败候选，失败时点及统一资源预算仍待评审。

R 组验证了 BadA→BadB→BadA 包含不支持属性的情况。成功 Node 在坏方法之前或之后准备均只进入一次最终索引。以同一方法的多个根一起准备时，第二根失败会丢弃第一根的临时成功结果。这个实验证明事务隔离的可行性，尚未对两种图算法做等价性能比较。

#### 4.5.3 预算口径和检查顺序

保留 06 §4.2 的四项候选上限，明确它们的计量目的。

| 指标（候选） | 口径 |
|---|---|
| 每次目录准备最多 4096 种形状 | attemptedShapes 包含实际尝试的不同完整 TypeShape，含标量、数组、容器和 DTO。当前尝试属于失败方法的形状仍计入 |
| 每个 Bean 最多 256 个属性 | 以归一后的真实槽数计，申请槽数组和索引前检查；扫描候选本身计入工作量 |
| 形状深度 64 | 指 TypeShape 的数组、owner、参数化实参等结构路径，根深度为 1；与运行时数据嵌套 D 分开计 |
| 本次目录准备最多 65536 次显式工作 | 反射 Type 替换、已绑定形状展开检查、祖先边与方法候选检查、入表/验证等按实际访问扣减，所有方法合计，失败后不退还 |

对递归替换采用深度检查后的普通递归即可，最大调用深度有限；类型闭包用显式工作队列。特别要注意 TypeShape 记录的默认 equals/hashCode 会递归访问子形状。对新根及每次替换结果，在进行结构比较或作为散列键之前先扫描逻辑展开树，按出现次数计量。即使两个实参复用同一个 TypeShape 对象，也必须分别计数，不用身份去重减少预算。扫描过程中先检查深度和剩余工作量再访问子项。如果用缓存的形状再次做结构比较、查表或冻结，也须按已验证的有限形状计量相应工作或给出有限的组合界限。

这种设计处理的是框架准备阶段的逻辑工作和元数据数量。Class.getMethods / getDeclaredMethods 等 JVM 反射数组分配、HashMap 冲突比较的实际 CPU 以及 JDK 内部行为不能被此计数逐次拦截；输入来自可信本地类。[V2-04 R1](06G-序列化资源保护与替换机制设计.md) 已将本探针属性扫描的显式计量点与 V2-03 合并/闭包共同连接到累计预算，恰好及少一项通过观察判据。R 组用 64/65536 候选检查 Grow 与 DoubleGrow，另用小上限观察等于和少一项的拒绝时点；完整计量覆盖、属性上限 256、4096 个独立 Bean 的规模考察和整个服务的资源核算仍待证。不可将这些建议数值视为已定配置。

## 5. 对象绑定与失败时点

### 5.1 发送端

1. 每个值先经过 [06 §6](06-RPC协议与序列化设计.md) 的操作预算，允许引用 null 则直接写 null。非空对象按可信槽形状查索引，校验实际 Class，检查深度及祖先路径身份。失败不能进入 getter。
2. 以对象身份加入当前路径。进入 try/finally 后开始写对象，按准备顺序处理各槽。每次访问前检查停止信号与剩余预算。getter 只取一次值，校验与写入使用同一局部值。统一的子值入口扣减 N，避免父、子重复扣减。属性名不作为业务值计数。
3. 递归写完后关闭对象，finally 恢复路径及深度，不返还已用值预算。共享无环对象再次出现时重新计量。写完根、生成器成功关闭、调用方允许交接后才可发送。任何异常或终止均放弃本次暂存，不将前缀发给网络。

### 5.2 接收端

以一个 Bean 为单位先收槽、再构造。整段只在全部根和 EOF 校验成功后交给调用方。

```mermaid
flowchart TD
    A["本地类型计划及当前 token"] --> B{"允许的 null？"}
    B -->|是| N["返回空引用"]
    B -->|否| C["检查对象开始、深度、值数及槽数"]
    C --> D{"还有字段？"}
    D -->|有| E["按解码后的精确名称查槽并查重"]
    E --> F["按该槽 TypeShape 恢复值并标记"]
    F --> D
    D -->|正常结束| G["核对全部槽均出现"]
    G --> H["构造一次，按槽序逐项赋值"]
    H --> I["仅向上层返回局部对象"]
    E -->|未知或重复| X["丢弃本次结果"]
    G -->|缺项| X
    H -->|异常| X
```

- 确认当前 token 为对象开始。当前值已计入 N，先检查深度、属性数上限和剩余 N 至少能容纳各属性根。按可信槽数申请 Object[] 和位图，不能按线上长度、字段个数提示或哈希值直接分配。
- 读字段名后检查长度，按精确名称取槽。未知或重复立即拒绝，不先把对应子树读成 Object。确认下一 token 存在，递归恢复，写入槽并置位。显式 null 同样置位。截断、非法结束符、槽值类型不符直接失败。
- 正常对象结束时核对位图完整，构造前再次检查停止信号。无参构造一次，然后按固定槽序调用 setter，各一次。访问前后检查停止信号。异常立即停止后续写入，不发布半成品。诊断仅包含方向、阶段和受限的本地位置，不转发异常文本或用户输入。
- 子对象成功后可能仍有兄弟字段或后续根校验失败。已构造子对象与 setter 的副作用不能撤销。业务接口的实际方法只有在整个请求合法且通过独立业务接纳与生命周期检查后才可执行。响应失败不能据此推断远端未执行。

### 5.3 为什么选按对象暂存

| 策略 | 优点 | 风险与判断 |
|---|---|---|
| 见字段就执行 setter | 暂存引用少 | 字段顺序改变用户调用顺序，直到最后才发现缺项，失败时已执行更多用户代码 |
| **按当前对象暂存** | 读写顺序确定，当前对象结构不完整时可避免构造，保留 null 与缺项区别 | 额外占用槽数组和位图，不能回滚已完成子对象。每个活跃对象最多 P 个引用和 P 位标记，深度 D 时额外槽位至多 D × P，已恢复的对象、容器和字节缓冲另计 |
| 整条消息预检或中间树 | 可进一步延迟构造 | 两遍一致性或额外中间表示成本，仍无法回滚用户方法异常。当前需求没有要求所有不合法输入都做到零构造 |

用户 DTO 的约定应包括访问无副作用、getter 稳定、setter 不丢信息、顺序无依赖、无隐藏的网络或阻塞行为。执行这些操作不能持有框架协调锁，使用有界工作资源。调用被终止后不得推进或提交，仍在用户方法中的任务按真实占用计量。不能通过反射或单次读回证明任意用户代码符合约定。

## 6. 失败如何定位

| 场景 | 处置 |
|---|---|
| 准备时形状不完整、属性歧义、公开访问失败 | 记录本地方法、方向、受限属性路径和原因。传播到受影响计划，不能静默删属性。明确类型不支持与内部访问准备异常的区别、混合接口失败时点见 [06F §5](06F-方法级多视图与计划准备设计.md) 的待审候选 |
| 请求写入类型不合、getter 异常 | 丢弃暂存，不提交发送。按阶段区分参数与转换错误 |
| 请求恢复非法数据、构造或赋值失败 | 整体拒绝，不调用目标方法。受控错误仅在安全可关联、可编码、可发送时产生一次 |
| 业务后返回对象写入失败或客户端恢复失败 | 按响应阶段报告，不能伪造成功、默认值或未执行。关联安全时局部结束，禁止按繁忙错误重试 |
| 取消、超时或关闭 | 停止后续转换，已有终态不变。真实释放由持有者完成，详见 06 §6～7 |

## 7. 从实验到下一轮验证

[实验 P/G/B/C](../05-testing/experiments/serialization/dto-property-binding/README.md)取得元数据、访问及拒绝时点的局部证据。P 有 14 类正反例和顺序置换，G 用真实目录输入，B 单独验证固定两槽，C 覆盖路径恢复及 4 × 100 对并发操作。

2026-12-20，[T 组](../05-testing/experiments/serialization/dto-property-binding/README.md#5-t--从方法目录到嵌套对象)将其中一条路径连通。两份独立目录分别解析本地入口和远端擦除键，按发现的属性处理 `Batch<Long> → List<Cell<Long>[]> → Cell<Long> → Long`。同一个 Cell 类的 String 与 Long 两种形状互不混用。少一个总值额度时，内层 Cell 已构造并赋值，外层 Batch 未构造，模拟业务调用次数为 0。因此要把“当前对象何时可构造”和“何时可将完整请求交给业务”分开验证。

[H/R 组](../05-testing/experiments/serialization/dto-property-binding/README.md#6-h--继承泛型及桥接)进一步验证访问器上下文和递归准备。H 有 12 个正例、7 个反例，每个按原顺序及逆序检查，公开句柄和变参数组在固定样例上可用。R 验证有限类型闭包、持续增长、失败隔离和递归值图，T 组用 H 元数据再次完成原嵌套样例。仍需核对以下范围。

| 剩余样例 | 判断条件 |
|---|---|
| 强模块封装、不同类加载器以及桥接复杂合法反例 | 不静默丢属性，无深反射绕过，无法明确的输入保留最小样例 |
| DTO 注解冲突、依赖缺失、异常访问器及截止竞争 | 明确可检测范围和用户责任，日志无值泄漏，终止后的发布与释放正确 |
| 256 属性、4096 形状规模、多个方法共享闭包及资源交接 | 实际预算和大小边界、峰值、失败后的容量恢复及所有者责任符合后续 V2-03/04 |
| 基础类型与集合、完整多视图、真实 RPC | 其他类型规则依对应 V2 计划，完整 ACC/PERF 留相应实现阶段 |

## 8. 本轮建议负责人确认的边界

2026-12-22 [06H §3/10](06H-序列化实施合同与准入评审.md) 已综合复核普通 DTO 的分类、访问、可见注解冲突及专用数据类约定，Q1～Q4 补充类加载器、缺失注解依赖、Set 自定义相等和资源类的实际反例。以下历史建议作为研究背景，以06H具体候选提交负责人确认。

1. **公开属性合同**。建议优先成对 JavaBean，排除公开实例字段混用、record、链式 setter、索引属性及非公开构造。放宽时应分别定义字段冲突、构造及可访问性规则。
2. **歧义与兼容性**。建议双 getter、重载 setter、孤立可见性桥、未知/重复/缺少属性均拒绝，保留显式引用 null。若允许部分缺项或双 getter，需指定唯一选择和版本兼容规则。
3. **实际子类**。建议先按具体声明类精确相等，包含无新增字段的代理也会受影响。若放宽，须先证明不会丢失状态或依赖多态恢复。
4. **注解与准入**。建议由服务作者使用专用 DTO 并确认全部属性可以传输。候选对可见的 JsonIgnore、JsonIgnoreProperties、JsonProperty、JsonTypeInfo、java.beans.Transient 等影响属性集合、名称、类型或忽略语义的标记直接报冲突，核查类层次、字段、访问器和参数。不能保证能看见已缺失依赖或任意框架元数据。若要框架额外保证显式许可，备选为按类型或属性显式选入，影响原生接入和配置，需先确认范围。

不把以上限制提前写入正式需求。涉及已承诺范围改变时由负责人先确认并同步需求、验收与决策。V2-02 的基础数值和容器细则、完整 V2-03/04、生产版本与实现仍待后续。

## 9. V2-02 深入评审及复杂度取舍（2026-12-20）

### 9.1 需要自研的能力与适当的限制

| 选择 | 开发复杂度、收益及代价 | 当前判断 |
|---|---|---|
| 直接使用 JDK Introspector 或 Databind Bean 描述 | 初始代码少，通常可以处理继承和默认访问器。H 组观察到不同库对不匹配类型、重载、可见性桥的选择仍可能给出读写属性；若再扫描全部方法恢复原始冲突及完整泛型，节省的工作有限 | 保留为对照，命名可遵循 JavaBeans；不承担唯一准入判定 |
| 实现完整的 Java 成员解析器、通用 BridgeMethodResolver | 可覆盖更多编译器、异常字节码和复杂泛型覆盖，但需要额外缓存、多层回退、覆盖优先级及测试矩阵。服务目录已有专门解析机制 | 普通 DTO 采用受限公开方法集合，只有实际桥接才证明来源和目标 |
| 有限属性扫描、完整类型上下文、公开访问句柄 | 必须维护父类和接口绑定及少量桥接证明。普通 Bean 没有桥接时直接分组、解析、配对，被验证的泛型 / 数组与协变场景可复用同一上下文计算 | 推荐，保留明确不支持的边界 |
| 全服务类型图、反向边、失败传播或强连通分量 | 每个形状可能只展开一次，负结果可集中传播，但增加状态与循环传播复杂度，需要处理半完成节点 | 保留为当服务规模或重复失败被实测证明成为瓶颈时的备选 |
| 每方法临时闭包 + 已完成 BeanIndex 复用 | 每方法访问其可达形状，已成功 Bean 闭包跳过，失败闭包可能重复扫描，累计工作预算提供有限上界。无额外反向边和失败传播图 | 推荐，以简单事务和集合处理回边 |
| 对整个消息建中间树，再统一回填 DTO | 可以推迟部分用户对象构造，但额外占用中间结构，仍无法撤销访问器或构造器副作用 | 保留 §5 的按当前对象暂存方式 |
| 支持任意注解、构造器、私有字段、记录及任意多态 | 会扩大对象模型、规则数量及库依赖，且与公开无参可读写 DTO 的最低约定有关 | 当前按 §3 / §8 范围评审，业务确有必要时单独研究 |

若普通 Bean 有 M 个有效公共方法、A 个属性、H 个可达祖先，通常一次公开方法扫描、属性分组及按名称排序，加上祖先上下文建立。没有桥接便无需反复扫描父方法。桥接证明成本随桥接数量和祖先候选增加；可在一次 Bean 准备内临时复用同一桥接声明类的符号环境。成功发布后，不再做反射扫描或重新绑定泛型。单次 DTO 值转换主要为槽位查找、子值处理及每属性一次访问。以上是职责与工作量分析，暂无不同完整实现的等价耗时或内存实测。

类型闭包选择基于方法事务边界、当前轻量架构和 R 组重复扫描观察（两次顺序下 5 / 6 次属性元数据准备）。该样例不足以证明全服务反向图一定更慢。若真实项目具有大量共享失败闭包，先评估局部负缓存或失败传播图的真实收益，再决定是否增加结构。

### 9.2 面向负责人评审的推荐

1. 支持公开具体普通 Bean、公开无参构造、准确配对的公开读写属性，以及可完全绑定的父类与默认接口访问器。支持有限的递归类型声明与实际无环值。getter/setter 在实际根中的完整形状必须相等，方法级未绑定变量和原始泛型不参与映射。
2. 桥接证明只覆盖能明确确定真实访问器的情况。保留可见性桥无法归并时拒绝的候选，特别是 H 组中可调用的 Visible 及存在真实重载的 VisibilityOverload。对公共 Bean 使用非公开父类的项目会受影响，是否以后直接支持经验证的可见性桥需要确认。
3. 保留现有 TypeShape、MethodPlan、BeanIndex。属性元数据使用完整形状作为键；候选用按方法暂存、成功闭包复用和最终一次冻结。统一准备期预算与运行期 D/E/N 等结构预算。预算耗尽的整体失败与混合接口的具体行为在 V2-03/04 继续验证。
4. 保留公开成对属性、严格缺项及重复规则、实际 DTO 类精确匹配和注解冲突的 §8 候选。后续重点验证会影响正常数据支持的注解、模块访问、类型/集合边界以及异常映射，不使可选框架功能成为首版前置。

本轮研究完善了普通 DTO 继承与递归候选算法，H/R/T 的隔离证据不关闭 V2 整体。待负责人确认 DTO 范围与上述取舍，继续基础类型及容器合同、严格 UTF-8 和 byte[] 表示对照、V2-03 多视图及 V2-04 过程保护。生产接口、版本、限额和正式开发任务仍待相应阶段。
