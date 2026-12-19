# V2-02 普通 DTO 实验记录

2026-12-19，输入 [d0f401e](https://github.com/fcj0633/span-rpc/commit/d0f401e916833746a7227d6b07ab937329c5d092)。[实验前判据](../../../04-development/tasks/D1-V2-序列化验证.md)见 §7。[专项设计](../../../03-design/06B-普通DTO与属性绑定设计.md)给出建议与未决边界。两组 Java 文件只验证有限样例，不提供生产编解码器。

## 1. 环境与命令

Windows 11 amd64，Oracle JDK 21.0.10+8-LTS-217，Maven 3.9.14，PowerShell，普通 classpath，未启用 preview。复用 [V2-01 POM](../V2-01/pom.xml) 的测试 classpath。PropertyProbe 对照 Databind 2.21.10、annotations 2.21 及 JDK 自省。BindingProbe 的 JSON 路径只用 Core 2.21.10。脚本使用 javac --release 21、UTF-8、真实 core 源码和 -Xmx64m，编译产物均在本目录 target 下。

```powershell
java -version
mvn -version
& ./docs/05-testing/experiments/V2-02/run.ps1
```

[脚本](run.ps1)执行两组断言并以 javap 检查桥接方法。需要 Maven 缓存或可用仓库。异常、断言或命令失败均中止。下列是实测输出，JDK/Jackson 的选择供观察，P 组断言针对实验的受限规则。

```text
Jackson flags={"enabled":false} names={"url":"ok"}
Alias Jackson={"name":"shown"} JDK=[name=getName/String, secret=getSecret/String]
JDK Flags [enabled=isEnabled/boolean]
JDK Boxed [open=-/Boolean]
JDK Overload [code=getCode/String]
JDK Names [URL=getURL/String]
JDK Mismatch [ids=getIds/List]
JDK Derived [value=getValue/String]
JDK Visible [age=getAge/int, secret=getSecret/String]
Derived bridges=[getValue, setValue]
Visible bridges=[getSecret, setSecret]
P checked=14 x 2 orders
G access=List<Long[]> erased setter also accepted String
G distinct=3 nested=List<Long[]> shadow=unbound Link=back-edge Grow=4+new
B valid=CINin malformed-before-constructor=7 setter/trailing/limit=CIN getter=in ctor=B subtype=no-getter
C shared=3 cycle/depth cleanup OK, parallel=4x100 invalid/valid pairs
```

## 2. P · 属性发现

[PropertyProbe.discovery](PropertyProbe.java) 用 JDK Introspector.getBeanInfo(type, Object.class, IGNORE_ALL_BEANINFO) 对照 Jackson 默认写法。受限规则从 getMethods 收集公开候选。下列 14 个类按原顺序与完全逆序各检查一次，28 次结论符合预期。未遍历所有排列。

| 输入 | 受限规则实测 | 说明 |
|---|---|---|
| Names，Derived | 通过 | URL 保持大写。Derived 覆盖 `Parent<String>` 的访问器，保留真实 String 对 |
| Flags，Clash，Overload | 歧义 | 同时 isEnabled/getEnabled，getX/getx 同名，setCode(String/Object) 重载。JDK 分别可选 isEnabled、String setter，Jackson 用 Flags 中返回 false 的 getEnabled |
| Boxed，Fluent | 签名不符合 | Boolean isOpen 不等于 boolean isOpen，链式 setter 非 void |
| ReadOnly，WriteOnly | 缺少配对 | 单侧属性不自动忽略 |
| Mismatch | 读写类型不同 | JDK 描述可显示 List，但 getter 是 `List<Long>`，setter 是 `List<String>` |
| Fields，Point，PrivateCtor | 字段、record、无公开无参构造 | 各自独立拒绝 |
| Visible | 只有桥接入口的属性 | 编译器为非公开父类的公开方法生成可见性桥。只保留 age 会丢失 secret |

javap -p -c -v 观察到 Visible.getSecret/setSecret 都带 ACC_PUBLIC、ACC_BRIDGE、ACC_SYNTHETIC，调用指令指向 HiddenParent。Derived 另有实际的 String 访问器。实验按方法名区分这两种固定样例，不能作为任意桥接匹配算法。另做注解对照，Alias.getSecret 带 @JsonIgnore，Databind 输出只含 name，JDK 仍列出 secret。未用真实敏感信息。

## 3. G · 泛型与递归

从真实 MethodCatalog 中获取 Api 的返回 TypeShape。对 `Parent<String>`、`Parent<Long>`、`Middle<Long>` 分别绑定父类 getter/setter 并比较形状，三个键未冲突。`Middle<T>` 继承 `Parent<List<T[]>>`，最终得到 `List<Long[]>`。用公开方法句柄写读该值，首元素为 Long[] 且内容 42。故意绕开计划直接调用擦除后的 setter，传 String 也被接受。可调用性不能证明泛型数据正确。

Shadow 的方法级 T 与类级 T 同名，方法变量保持未解析。raw 与 wildcard 保留原形状。Link.next 得到相同键。Grow 的前四个形状互异，第五个仍为新形状，样例主动在四步停止。这里验证了持续增长现象，没有实现完整的准备期限额算法。实验只用固定父类边、静态嵌套和返回形状，未覆盖通用接口多路径。

## 4. B / C · 访问顺序与并发

[BindingProbe](BindingProbe.java) 明确固定为 Item 的 id、name 两槽及最多一个元素的 List。publicLookup 准备公开构造器、getter、setter 句柄。测试线程用独立轨迹记录事件，C 表示构造，I/N 表示 id/name 写入，i/n 表示读取。轨迹只用于实验观测。

| 操作 | 实际结果 |
|---|---|
| 准备访问器 | 空轨迹，未执行业务对象方法 |
| 乱序 name=null、id=7，写回 | CINin。按槽序赋值并输出 id 在前，引用 null 保留 |
| 缺 name、@type、转义后重复 id、int 为 null/小数/越界、name 为数字 | 7 种输入均失败，当前对象构造次数为 0 |
| 第二个 setter 抛错 | CIN，已完成第一次赋值，未返回对象。没有回滚用户代码 |
| 已读完首项后出现第二项或尾随根 | 两例均为 CIN，首项已构造但没有返回整段结果，未构造第二项 |
| 构造器抛错、getter 抛错、运行时子类 | 分别观察 B、in、空轨迹。构造异常单独调用句柄，getter 失败未交付完整输出，子类在读取属性前拒绝 |
| 共享叶、祖先回指、过深 | 路径身份集合访问共享叶两次，共计 3 个节点。循环和深度均拒绝，路径清空后再走成功 |
| 4 个线程共享工厂及访问元数据 | 屏障起跑，各 100 对缺属性拒绝和合法往返，400 对的值及访问次数符合预期 |

**范围限制。** 两个探针分开验证发现、类型替换和访问顺序。未将通用发现器接入任意 DTO 图。B 的小型内存流、固定槽数和 C 的独立路径遍历不证明实例容量、完整字节保护或真实业务分派。没有覆盖强模块封装、不可见注解依赖、全部泛型覆盖链、恶意字节码、任意用户代码行为、跨 JVM、V3～V5 或完整 ACC/PERF。
