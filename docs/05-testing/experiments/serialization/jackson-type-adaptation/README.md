# TypeShape 与 Jackson 类型适配实验

**实验编号** V2-01

**关联任务与设计** [D1-V2 序列化验证](../../../../04-development/tasks/D1-V2-序列化验证.md) · [RPC 协议与序列化设计](../../../../03-design/06-RPC协议与序列化设计.md)

验证可信 Java 声明到 Jackson JavaType 的适配能力，重点核对泛型、数组和内部类声明。

反射探针已执行，原 5 项 JUnit 测试补跑通过，类型准入和对象绑定仍需结合后续研究。

| 文件 | 用途 |
|---|---|
| [ReflectionProbe.java](ReflectionProbe.java) | 用 JDK 反射验证泛型声明及 owner 差异 |
| [pom.xml](pom.xml) | 固定实验依赖，并编译实际 core 源码 |
| [src/test/java/edu/swu/fcj/spanrpc/experiment/v2/TypeAdapterProbeTest.java](src/test/java/edu/swu/fcj/spanrpc/experiment/v2/TypeAdapterProbeTest.java) | Jackson 类型适配、泛型数组、子类字段丢失等 JUnit 用例 |

日期：2026-12-14；基线 [5390fdc](https://github.com/fcj0633/span-rpc/commit/5390fdcd1ab809a5a0c3eb4942a07d3c040633fd)、Java 21、需求 1.10。状态：源码/规范研究完成；JDK 反射反例已实测；Jackson 转换实验已在后续环境补跑，5 项通过（见 §9）。本任务只研究可信类型到实际编码器类型的连接，不是 V2 全部验证，不修改生产代码或依赖。

## 1. 问题与现有工程

[RPC-04 数据类型合同](../../../../01-requirements/functional/02-远程方法调用.md)要求以明确声明恢复数据、禁止静默丢失/截断和外部任意类加载。现有 MethodCatalog 先建立真实擦除键与本地 Method 索引；ServiceMethod 保留 canonicalView 与全部 views；DeclarationView 提供解析后的 parameterTypes/returnType。TypeShape 是五种结构：Named、Parameterized（rawClass、owner、arguments）、Array、Variable、Wildcard。InterfaceTypeResolver 已沿接口继承边按 TypeVariable 身份绑定，保留未绑定变量。不得再次从原始 Method 的 Class 或 Type 重新猜测根接口的泛型。

例：Base<T>.find() 返回 Map<String,List<T[]>>，UserService extends Base<User>。Method.getReturnType() 只给 Map，getGenericReturnType() 仍有 T；现有目录给出 Map<String,List<User[]>> 的结构。它应成为适配输入，不传递到网络。方法签名仍用擦除名定位，类型计划只用于数据恢复。

## 2. Jackson 的三个层次

jackson-core 负责 JSON token 读写；jackson-databind 基于可信 Java 目标类型进行绑定；annotations 提供可影响属性与多态的元数据。ObjectMapper 统一配置，TypeFactory 构造 JavaType，ObjectReader/Writer 绑定目标及配置。JavaType 保存 Jackson 需要的原始类及绑定/容器内容信息，不是 SpanRPC 类型准入合同，更不是通用 Java 反射 Type 的无损替代。

固定研究候选为 Jackson 2.21.10，使用 BOM 统一版本（annotations 的版本体系不同，不能机械拼接 patch）。官方 2.21 为 LTS，至少维护到 2028-01-31；2.21.10 发布于 2026-12-12。2.x 与 3.x 包及坐标不同，本轮选择仍维护的 2.x 以降低学习和适配成本，而非声称其性能最优。最终依赖由 V2-05 结合安全更新和运行证据确定。

## 3. 源码研究：从结构到 JavaType

已通过固定标签 jackson-databind-2.21.10 阅读 TypeFactory、ObjectReader、ObjectWriter 源码。下列为实现路径分析，不冒充实际 Jackson 运行结果。

| TypeShape | 适配路径 | 前置/风险 |
|---|---|---|
| Named | constructType(Class) | 先验证非 raw 泛型；Object、Class、Socket 等不因 Jackson 可表示就获得 RPC 支持 |
| Array | constructArrayType(递归组件 JavaType) | 保留基本类型/嵌套/泛型数组内容，不能只用 array Class |
| Parameterized List/Set | constructCollectionType(声明集合类, 递归元素 JavaType) | P0 已承诺明确元素集合语义，不承诺任意具体实现类 |
| Parameterized Map | constructMapType(Map.class, String JavaType, 值 JavaType) | 键必须 String，值递归校验 |
| Parameterized DTO | constructParametricType(rawClass, JavaType...) | 可表示普通静态泛型 DTO；实际属性继承与绑定须 V2-02 验证 |
| Variable/Wildcard | 不直接适配 | 未绑定、通配符无 P0 承诺；不降级 Object 或上界 |
| void | 无数据转换计划 | RPC 层明确成功状态；Void.class 不自动等同 void |

源码细节：constructParametricType 使用 TypeBindings.create 绑定 rawClass 的直接参数，再由 _fromClass 构造；constructArrayType(JavaType) 保留元素类型；constructCollectionType/constructMapType 使用绑定建立相应容器类型。_fromVariable 可能按名称查绑定或退到 bounds；_fromWildcard 选上界。因此把任意反射 Type 直接交给 Jackson 会让部分不完整声明被宽松解释。SpanRPC 必须先做结构/类型准入。

### 3.1 重要反例：owner 不能无条件忽略

Outer<String>.Inner<Integer> 与 Outer<Long>.Inner<Integer> 是不同的 ParameterizedType。两者 rawClass 均为 Inner.class，直接 arguments 均为 Integer，但外部 T 的实际类型不同。TypeFactory.constructParametricType(rawClass, args) 没有 owner 参数；_fromParamType 也未读取 getOwnerType()，直接按 rawType 与 actualTypeArguments 建绑定。因此该路径不能声称无损表达这类外部泛型；非静态成员还需要外围实例，恢复约定与普通无参 JavaBean 不同。

候选决策：保留 TypeShape.owner；静态嵌套类的 owner 不提供外部实例泛型，确认 Class 关系后可以不参与 Jackson 直接参数绑定；非静态成员类型暂不进入本轮普通 DTO 适配候选，明确拒绝并记录原因，等待 V2-02 按正式 DTO 约定确认，不悄悄丢失 owner。此处不是批准改变正式支持范围。

### 3.2 泛型数组必须递归

List<User>[] 的数组 Class 仅保留 List[]，元素 User 丢失。应先构造 List<User> JavaType，再 constructArrayType。Map<String,List<User[]>> 由内到外构建 User、User[]、List<User[]>、Map。对类型化恢复，应核对实际数组 Class、每一级元素及 DTO 字段，而不只比较 JSON 字符串。

## 4. 实际 JDK 反射实验

本轮在 Linux 容器 OpenJDK 21.0.12.1 下运行独立 ReflectionProbe（源码见本目录）。迁移后的命令使用 target/reflection，PowerShell 中可用 `New-Item -ItemType Directory -Force -Path target/reflection` 创建该目录。

```bash
cd docs/05-testing/experiments/serialization/jackson-type-adaptation
mkdir -p target/reflection
javac --release 21 -d target/reflection ReflectionProbe.java
java -cp target/reflection ReflectionProbe
```

实际退出码 0，关键输出：

```text
base edge=ReflectionProbe$Base<ReflectionProbe$User>
nested raw=java.util.Map declaration=java.util.Map<java.lang.String, java.util.List<T[]>>
  owner=null args=[class java.lang.String, java.util.List<T[]>]
box raw=ReflectionProbe$Box declaration=ReflectionProbe$Box<T>
  owner=class ReflectionProbe args=[T]
first raw=ReflectionProbe$Outer$Inner declaration=ReflectionProbe$Outer<java.lang.String>$Inner<java.lang.Integer>
  owner=ReflectionProbe$Outer<java.lang.String> args=[class java.lang.Integer]
second raw=ReflectionProbe$Outer$Inner declaration=ReflectionProbe$Outer<java.lang.Long>$Inner<java.lang.Integer>
  owner=ReflectionProbe$Outer<java.lang.Long> args=[class java.lang.Integer]
staticNested raw=ReflectionProbe$Outer$Nested declaration=ReflectionProbe$Outer$Nested<ReflectionProbe$User>
  owner=class ReflectionProbe$Outer args=[class ReflectionProbe$User]
wildcard raw=java.util.List declaration=java.util.List<?>
  owner=null args=[?]
raw raw=java.util.List declaration=java.util.List
owner collision if ignored: confirmed
```

实验仅验证 Java 声明的真实差异，Jackson 行为依据上述源码，未运行 Jackson。

## 5. 方案比较与候选接口

A 直接 constructType(Method.getGenericReturnType())：省代码但缺少根服务接口上下文且允许库自行退化变量，不采用。
B TypeShape -> 中立类型准入/必要 TypePlan -> 递归 JavaType：复用现有模型、边界清晰、易测试；推荐。
C 重建 ParameterizedType/GenericArrayType 后交给 constructType：需要自制反射 Type 实现、owner 仍可能丢失；无必要。
D 全部自写对象绑定：复杂度高，仅在 V2-04 证明库保护能力不足时局部考虑。

推荐 Jackson 适配层仅接收可信、已通过类型准入的结构/计划，递归构造 JavaType；不从网络类名、字符串 canonical type 或运行时 Object 决定目标。TypePlan 不重建 Java 类型系统：初步只保存支持分类、可信 TypeShape、必要 DTO/集合元数据；是否需要专门类由后续实验决定。JavaType、ObjectReader/Writer 不进入 model 包。适配器在服务暴露/引用准备阶段运行；先完整准备再发布。Mapper 配置先完成后复用，Reader/Writer 为不可变配置对象；源码 ObjectWriter 构造时对非 Object 根类型使用 static typing。因此 writerFor(User.class) 不能当作子类字段不会丢失的证明。需在编码前按可信声明验证实际对象图，包括集合元素及 DTO 嵌套值；V2-02/04 研究具体机制。编解码器与缓存由实例/方法计划拥有，不引入全局 Class 缓存；操作级 parser/generator/budget 不共享。void 通过结果状态表达，不使用普通 null 替代成功/失败。

## 6. Jackson 最小可复现实验（初始记录，补跑见 §9）

本目录单独 Maven POM 继承根工程 JDK/构建约束，BOM 固定 2.21.10，使用 build-helper 3.6.2 将真实 core 源码作为实验输入，JUnit 只在实验内使用。根 reactor 不包含实验模块，生产 POM 与源码不改；不需要先 install SpanRPC。实验代码是最小结构适配原型，不是 TypePlan 或最终序列化器，不能复制到生产宣称全部类型安全。

从仓库根执行：
```bash
java -version
mvn -version
mvn -f docs/05-testing/experiments/serialization/jackson-type-adaptation/pom.xml clean test
mvn -f docs/05-testing/experiments/serialization/jackson-type-adaptation/pom.xml dependency:tree
```

| 实验 | 判据 | 状态 |
|---|---|---|
| A01 原始声明 vs 实际目录 | Base<T> 的 List<T> 经目录得到 User；raw List 恢复 Map 元素作对照 | 补跑通过，见 §9 |
| A02 嵌套及泛型数组 | Map<String,List<User[]>>、List<User>[] 恢复后逐级检查类型及值 | 补跑通过，见 §9 |
| A03 普通泛型 DTO | Box<User> 的 value 真正为 User，而非 Map；Reader/Writer 可重复使用 | 补跑通过，见 §9 |
| A04 变量/owner/raw | 原型拒绝 raw、Wildcard、Variable、非静态成员、非 String Map 键；静态嵌套 DTO 仍可表达 | 补跑通过，见 §9 |
| A05 编码风险 | writerFor(User) 对子类附加字段的真实输出；确认需要独立值校验，不以静态 Writer 保证完整性 | 补跑通过，见 §9 |

初始环境阻塞：java/javac 均可用；mvn -version 返回 command not found；curl 访问 repo.maven.apache.org 返回 Could not resolve host；未找到预装 Jackson JAR。未能解析依赖、编译或运行上述 JUnit，不填写通过数据。待有 JDK21/Maven3.9.x 及正常 Maven 仓库的开发环境执行；如果 2.21.10 BOM 或插件无法解析，先记录并核对真实版本，不静默替换。需记录实际版本、依赖树、测试结果、失败和修正。不要以此 JDK 反射实验替代 Jackson 测试。

## 7. 后续与准入（初始判断）

当前可确定：保留现有 TypeShape/ServiceMethod，采用递归适配，先拒绝不完整声明，不通过 Jackson 自行决定 P0 类型；不新增生产依赖。待 A01~05 运行验证后再正式确定适配实现。下一研究 V2-02 聚焦严格基础类型与 JavaBean DTO 合同（包括泛型属性、继承、子类、注解、数值和 null），V2-03 核对同键全部视图及方法级计划，V2-04 验证过程资源限值，V2-05 汇总。V2-01 不是完整类型支持、错误语义、性能或安全验证，不放行完整 V2/D2 编解码合同。不能因 Jackson 能恢复某类型就新增需求，也不能因候选不足而静默缩减正式支持范围。

## 8. 核对来源

- [Jackson 2.21 发布与维护](https://github.com/FasterXML/jackson/wiki/Jackson-Release-2.21)
- [固定标签 TypeFactory](https://github.com/FasterXML/jackson-databind/blob/jackson-databind-2.21.10/src/main/java/com/fasterxml/jackson/databind/type/TypeFactory.java)，constructArrayType、constructCollectionType、constructMapType、constructParametricType、_fromParamType、_fromVariable、_fromWildcard
- [固定标签 ObjectReader](https://github.com/FasterXML/jackson-databind/blob/jackson-databind-2.21.10/src/main/java/com/fasterxml/jackson/databind/ObjectReader.java) / [ObjectWriter](https://github.com/FasterXML/jackson-databind/blob/jackson-databind-2.21.10/src/main/java/com/fasterxml/jackson/databind/ObjectWriter.java)
- [TypeFactory API 2.21.1](https://javadoc.io/static/com.fasterxml.jackson.core/jackson-databind/2.21.1/com/fasterxml/jackson/databind/type/TypeFactory.html)（辅助文档；版本细节以固定标签源码为准）
- [Build Helper add-source](https://www.mojohaus.org/build-helper-maven-plugin/add-source-mojo.html)

## 9. 2026-12-14 补跑

在 Windows 11、Oracle JDK 21.0.10、Maven 3.9.14 复用原 POM 和测试源码，运行 `mvn -B -ntp -f docs/05-testing/experiments/serialization/jackson-type-adaptation/pom.xml clean test org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree`。实际 core/databind 2.21.10、annotations 2.21、JUnit Jupiter 5.13.4。BUILD SUCCESS，5 tests，0 failures/errors/skipped。A01～A04 符合上表，A05 观测到动态结果含 permission，按声明类写出只含 id、name，验证了字段丢失风险。原环境阻塞解除。

结合[后续同版本对照实验](../json-type-contract-and-limits/README.md)，保留本研究的可信类型准入与递归绑定结论。普通 Reader/Writer 不单独承担 RPC 类型及过程保护，[06 设计 §2](../../../../03-design/06-RPC协议与序列化设计.md)改为推荐中立计划驱动流式读写，待确认。
