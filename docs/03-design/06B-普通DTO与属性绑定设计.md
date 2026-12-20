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

## 3. 支持范围和受信边界

下表只适用于普通 DTO。标量、枚举、数组和容器先走其专门分支。某类未命中专门分支时不能把所有剩余类直接当 Bean。

| 对象特征 | 首批建议 | 原因或替代做法 |
|---|---|---|
| 公共具体顶层类、公共静态成员类 | 支持，嵌套外层也须公开，构造器及有效读写方法均须可公开访问 | 不依赖外部实例，不取得私有访问权限。final 类可以使用 |
| 公开无参构造，至少一个完整属性 | 要求满足 | 不选带参构造、不使用参数名、构造器注解或绕过构造的分配 |
| 公共父类的继承属性、静态嵌套 Bean、形状完整的泛型属性 | 建议支持，递归校验全部可达属性 | `Parent<String>` 与 `Parent<Long>` 不得误用同一份属性绑定 |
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

[InterfaceTypeResolver](../../span-rpc-core/src/main/java/edu/swu/fcj/spanrpc/model/InterfaceTypeResolver.java) 是 model 包内的服务接口解析器，只接受接口。它已经为 ServiceMethod 提供根形状。DTO 可能是带实参的类，还要走 superclass 和接口两种边，不能把 Bean 类交给该接口解析器，也不能重新读取业务方法的原始 Type 覆盖根形状。

1. 从 MethodPlan 的候选根进入，先检查准备期预算再比较、散列或展开形状。Named(C) 不能留下未绑定类变量。Parameterized(C, owner, args) 校验实参数量和完整性，静态成员核验 owner 与声明类相符，非静态 owner 不能丢弃。
2. 按 C 的类型变量声明顺序和实参建立 `Map<TypeVariable<?>, TypeShape>`。键用 [TypeVariable.equals](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/reflect/TypeVariable.html) 的声明语义，不能仅用名字或对象引用相等。不得让方法自己的 T 捕获类的同名 T。
3. 对每条 generic superclass/interface 边，先在当前环境中替换实参，再按父声明变量建立环境。Class 数组及 GenericArrayType 递归转为 Array，参数化类型递归处理 owner 和实参。相同祖先经不同路径抵达时比较绑定，冲突即失败。到 Object 停止。未绑定变量、通配符保留诊断，不能按上界猜测。
4. 分别在 getter 与 setter 各自的声明类环境中解析返回类型和唯一参数。比较完整形状，包括 owner、泛型参数、数组层数和 primitive 区别。相等后继续递归检查 RPC 类型资格。类型相等本身不授予恢复权限。
5. 只有本地可达且完全准入的形状才进入冻结索引。准备失败传播和资源计数遵循 [06 §4.2](06-RPC协议与序列化设计.md)。同一个 DTO 属性类型以形状回指，不复制下游全部元数据。

以 `Middle<T> extends Parent<List<T[]>>` 为例，服务声明返回 `Middle<Long>`。沿父类边得到 Parent 的 T 绑定到 `List<Long[]>`，父类 getValue / setValue 都按此形状校验。实测对擦除后接收 Object 的 setter 直接传 String，方法句柄仍能成功调用。因此必须在进入 setter 前完成子值恢复和类型核验。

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

### 4.3 覆盖、桥接与访问权限

1. 以 getMethods() 可见公共实例方法为起点。保留真实声明与编译器生成方法两组证据。对同名同参数的真实声明，沿继承关系只保留被证明更具体的覆盖，先核验实际签名与类型环境。不同参数的真实 setter 重载仍视为歧义，即使其中一个参数看起来更匹配。两个父声明若不能证明对应同一有效访问方法则停止，不随意选第一个。
2. 对桥接候选，核对其声明类处的父方法、擦除参数、方向性覆盖和返回可赋值关系，再核验最终 Bean 上的真实目标。只在证明它指向唯一真实访问器且投影后的属性语义一致时作为别名排除。不能只按方法名合并。普通 `Derived extends Parent<String>` 有 String 对和编译器生成的 Object 桥接对，保留实际 String 对。D1-02 服务桥接只提供覆盖分析思路，不直接复制成类层次算法。
3. **可见性桥是特殊反例。** 公开 Visible 继承非公开 HiddenParent 的 getSecret/setSecret，javac 21 实测只在子类生成公开 synthetic bridge。简单跳过桥接将只剩 age，造成静默丢失。建议发现无法归入真实公开访问器的此类桥时拒绝 DTO 并定位属性。候选替代为使用可验证的公开转发入口，须先证明目标和具体泛型，没有证据前不得调用桥接或漏掉属性。
4. 候选归一后，对每个属性要求恰好一读一写，按 §4.1 比较完整形状。若只有一个真实访问器而另一侧为孤立桥接，同样失败。将 `class` 保留并排除 Object.getClass，不允许网络通过该名称进入类型系统。
5. 推荐 [MethodHandles.publicLookup()](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/invoke/MethodHandles.html#publicLookup()) 加 unreflectConstructor 和 unreflect 在准备阶段验证访问，按需转为固定元数的内部句柄。普通反射的公开访问也是备选。选择依据是提前发现访问失败，不主张性能优势。publicLookup 要求公共类型和无条件导出的包，强模块定向导出可能被拒绝。禁止 setAccessible 或私有 Lookup 补救。对数组或变参属性先固定参数个数，数组作为单个值，禁止远程摊平。强模块和变参访问尚未实测。

### 4.4 BeanIndex 的最小内容

| 位置 | 候选数据与不变量 |
|---|---|
| BeanIndex | 在已绑定服务目录中按完整 TypeShape 查 BeanAccess。冻结后只读，索引不存在视为计划错误。网络不能补注册类型 |
| BeanAccess | 具体 Class、零参构造句柄、按 String.compareTo 自然序排列的属性槽、名称到槽位索引。槽号仅用于本地数组，线上没有编号 |
| 属性槽 | 属性名、解析后的 TypeShape、唯一 getter 和 setter 句柄。不暴露可更改访问状态的反射对象，不保存业务实例 |
| 单次操作 | 当前路径、剩余深度和值预算、已见槽位、值数组、暂存和停止信号。每次独立创建，不放入共享 BeanIndex |

准备阶段没有业务对象，禁止调用构造器、getter、setter 测试可用性。只验证签名和访问能力。实验使用两个固定槽的句柄，尚未实现通用准备器。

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
| 准备时形状不完整、属性歧义、公开访问失败 | 记录本地方法、方向、受限属性路径和原因。传播到受影响计划，不能静默删属性。混合接口的暴露时机待 V2-03 |
| 请求写入类型不合、getter 异常 | 丢弃暂存，不提交发送。按阶段区分参数与转换错误 |
| 请求恢复非法数据、构造或赋值失败 | 整体拒绝，不调用目标方法。受控错误仅在安全可关联、可编码、可发送时产生一次 |
| 业务后返回对象写入失败或客户端恢复失败 | 按响应阶段报告，不能伪造成功、默认值或未执行。关联安全时局部结束，禁止按繁忙错误重试 |
| 取消、超时或关闭 | 停止后续转换，已有终态不变。真实释放由持有者完成，详见 06 §6～7 |

## 7. 从实验到下一轮验证

[实验 P/G/B/C](../05-testing/experiments/serialization/dto-property-binding/README.md)取得元数据、访问及拒绝时点的局部证据。P 有 14 类正反例和顺序置换，G 用真实目录输入，B 单独验证固定两槽，C 覆盖路径恢复及 4 × 100 对并发操作。

2026-12-20，[T 组](../05-testing/experiments/serialization/dto-property-binding/README.md#5-t--从方法目录到嵌套对象)将其中一条路径连通。两份独立目录分别解析本地入口和远端擦除键，按发现的属性处理 `Batch<Long> → List<Cell<Long>[]> → Cell<Long> → Long`。同一个 Cell 类的 String 与 Long 两种形状互不混用。少一个总值额度时，内层 Cell 已构造并赋值，外层 Batch 未构造，模拟业务调用次数为 0。因此要把“当前对象何时可构造”和“何时可将完整请求交给业务”分开验证。

下一轮优先补下表未覆盖的分支。T 组只支持固定样例的单视图和父类链，仍需核查接口多路径、访问器分别声明在不同类、原始反射类型不同但绑定后相同的属性，以及递归声明的预算。不得将实验中的直接反射类型比较当作正式拒绝条件。

| 后续样例 | 判断条件 |
|---|---|
| 同一目录含不同 Box 实参、多层继承、接口默认访问器、泛型数组和同名变量 | 发现、绑定、编解码连通，两端实际元素类型与声明相同，根方法和对应局部槽可追溯 |
| 不可见父类、泛型覆盖与真实重载并存、模块定向导出和不同类加载器 | 不静默丢属性，无深反射绕过。不能确定唯一目标时提交可复现反例 |
| Node、相互递归、膨胀泛型、深层错误、共享子对象 | 计划在上限内完成或受控停止。合法共享可重复写，无效请求的业务计数为零，当前对象与先前子对象的构造数分别记录 |
| 注解依赖缺失、业务秘密、异常 getter/setter、截止竞争 | 明确可检测范围和用户责任。日志无值泄漏，操作之间无状态污染，释放及恢复按真实占用验证 |

## 8. 本轮建议负责人确认的边界

1. **公开属性合同**。建议优先成对 JavaBean，排除公开实例字段混用、record、链式 setter、索引属性及非公开构造。放宽时应分别定义字段冲突、构造及可访问性规则。
2. **歧义与兼容性**。建议双 getter、重载 setter、孤立可见性桥、未知/重复/缺少属性均拒绝，保留显式引用 null。若允许部分缺项或双 getter，需指定唯一选择和版本兼容规则。
3. **实际子类**。建议先按具体声明类精确相等，包含无新增字段的代理也会受影响。若放宽，须先证明不会丢失状态或依赖多态恢复。
4. **注解与准入**。建议由服务作者使用专用 DTO 并确认全部属性可以传输。候选对可见的 JsonIgnore、JsonIgnoreProperties、JsonProperty、JsonTypeInfo、java.beans.Transient 等影响属性集合、名称、类型或忽略语义的标记直接报冲突，核查类层次、字段、访问器和参数。不能保证能看见已缺失依赖或任意框架元数据。若要框架额外保证显式许可，备选为按类型或属性显式选入，影响原生接入和配置，需先确认范围。

不把以上限制提前写入正式需求。涉及已承诺范围改变时由负责人先确认并同步需求、验收与决策。V2-02 的基础数值和容器细则、完整 V2-03/04、生产版本与实现仍待后续。
