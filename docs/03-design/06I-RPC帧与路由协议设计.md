# 06I RPC 帧与路由协议详细设计

**DESIGN-PRO · 2026-12-24 · 需求基线1.10 / Java21 · D2-NET-01 本地协议合同已实施。** 输入 [a86d498](https://github.com/fcj0633/span-rpc/commit/a86d49846e1f61cd0d9fb3b8453c0ebaf5d72624)。承接 [06 §5.2/6](06-RPC协议与序列化设计.md)、[06H §11](06H-序列化实施合同与准入评审.md)、[02 服务身份与方法模型](02-服务身份与方法模型.md)及 D1-03/04/05。网络组帧及发送责任见 [07](07-Netty网络通信设计.md)，实验见 [V3](../05-testing/experiments/transport/netty-framing-and-ownership/README.md)。本文件定义 D2-NET-01 的已采用线合同以及真实网络集成前置。

## 1. 问题、需求及方案比较

TCP 只保存字节顺序。核心必须在恢复对象前识别完整消息、受信路由及关联身份。业务计划已经由本地 MethodCatalog/CodecAssembly 准备，网络数据只提供查找键，接收端不得由任意名称加载 Class。依据 PRO-01～08、RPC-02～06、CON-02～06、ERR-01～04、RES-02～04、CFG-01～03，关联 ACC-03～08/19/22。

| 方案 | 长处 | 本项目适用性 |
|---|---|---|
| 换行或 JSON 自身作为消息边界 | 可读、轻量文本命令 | 转义、分片及提前知道总大小较复杂；未来不同编码、路由与错误分支会耦合 |
| 固定头加一段完全由 Codec 恢复的数据 | Dubbo 的 16 字节头、Thrift framed 的长度前缀思路；结构紧凑 | 路由随业务编码，查找可信方法以前需恢复未知结构，违背已有准备合同 |
| 固定头加独立路由区和业务区 | 精确判定总量与区段；同一头匹配响应，允许未来其他 BodyCodec | 多 4 字节区段长度字段，需严格名称编解码；推荐 |
| HTTP/2/gRPC | 现成流、控制及元数据约定 | 本项目 P0 自定义 TCP 一元 RPC，无跨协议互操作需求，HTTP/2 的流状态、窗口及头部压缩增加范围 |
| TLV/Protobuf 通用元数据 | 扩展能力强 | P0 已知字段少，重复字段、可选项、兼容及动态 schema 增加保护责任 |

研究来源：[Dubbo 协议介绍](https://dubbo.apache.org/en/blog/2018/10/05/introduction-to-the-dubbo-protocol/)、[Dubbo 3.3.6 ExchangeCodec](https://github.com/apache/dubbo/blob/dubbo-3.3.6/dubbo-remoting/dubbo-remoting-api/src/main/java/org/apache/dubbo/remoting/exchange/codec/ExchangeCodec.java)、[Thrift 0.22 TFramedTransport](https://github.com/apache/thrift/blob/v0.22.0/lib/java/src/main/java/org/apache/thrift/transport/layered/TFramedTransport.java)、[gRPC HTTP/2 协议](https://github.com/grpc/grpc/blob/master/doc/PROTOCOL-HTTP2.md)。Dubbo 使用固定长度控制头、请求 ID 与载荷长度；Thrift framed 在分配前限制长度；gRPC 在 HTTP/2 流内单独长度分帧，状态与消息分开。这里只借鉴原则，采用 SpanRPC 已确认的可信类型及错误合同。

## 2. 候选线上格式

固定大端字节序。每帧 = 固定头 H + 路由 R + 业务 B_actual，一共24字节固定头。不依据 Java 对象内存布局或枚举 ordinal。网络字节仅有以下意义。

| 偏移 | 长度 | 字段 | 候选固定值或范围 |
|---:|---:|---|---|
| 0 | 4 | magic | 0x53505243（ASCII SPRC） |
| 4 | 1 | version | 1 |
| 5 | 1 | kind | 1 REQUEST，2 RESPONSE |
| 6 | 1 | encoding | 1 JSON，其他值本版不支持 |
| 7 | 1 | status | 请求 0；响应 1 VALUE、2 VOID、3 ERROR |
| 8 | 8 | requestId | 正 long（1～Long.MAX_VALUE），连接实例内不得复用 |
| 16 | 4 | routeLength | 非负有符号 int，最大 R_max=65536 字节 |
| 20 | 4 | bodyLength | 非负有符号 int，受剩余 M 限制 |
| 24 | R | route | 请求有独立路由区；响应为0字节 |
| 24+R | B_actual | body | 见 §4 |

```text
 | magic 4 | ver 1 | kind 1 | codec 1 | status 1 | attempt id 8 | route len 4 | body len 4 |
 |--------------- 24 B -------------------------------| route R | body B_actual |
```

M 按全部字节计，包括固定头，不另对尾部计量。采用两段长度，原因是请求路由和业务各需要独立边界；无需再加第三个总长字段。组帧器读取头后使用减法验证，避免原始加法溢出：

```java
if (routeLength < 0 || bodyLength < 0 || routeLength > routeMax
        || routeLength > maxFrameBytes - 24
        || bodyLength > maxFrameBytes - 24 - routeLength) {
    // unsafe length: close the specific connection
}
int frameBytes = 24 + routeLength + bodyLength; // all operands validated
int bodyLimit = maxFrameBytes - 24 - routeLength;
```

推荐 M 默认1 MiB，可配置128字节～16 MiB（D2-NET-01 已采用）。128 B 足以容纳小请求及固定错误模板，但不保证任意服务签名、业务参数或错误送达；实际剩余容量再检查。完整 M 边界已在实验中验证1 KiB及1 MiB，16 MiB 作为候选工程上限，生产须补最大帧及配置/实例容量组合测试。R_max 独立硬上限64 KiB，固定头均按 H=24 计。请求最少由合法路由和非空业务体形成，响应 VOID 为恰好24 B。

| 方案 | 评价 |
|---|---|
| 16 B 位打包头 | 节省少量字节，复用标志与长度会增加分支；当前需要显式版本及独立路由 |
| 推荐 24 B 固定布局 | 每字段可单独读取，状态及编码扩展有明确位置；与现有六向 BodyCodec 直接衔接 |
| 可变头/版本协商/校验和/压缩标志 | 增加协议解析、组合长度、状态和兼容；P0 不需要 |

协议版本表示不兼容布局的识别，无协商和自动回退。同一连接上身份由真实 Channel 实例/代次与 requestId 联合限定，连接代次留本地，不传网络 ID。ID 单调分配、到 Long.MAX_VALUE 后退役，禁止回绕或任意复用；退役存量按 CON-02/CH-06 留 09 设计。P1 新增编码及心跳必须独立明确 kind/code 的合法组合，P2 压缩另定。P0 不传客户端 nanoTime、重试/业务执行标志、异常对象、任意扩展表、返回类型名或 Java 类元信息。

## 3. 请求路由与声明匹配

路由按下列顺序编码，每个字符串为 u16 大端字节长度（1～65535），紧随严格 UTF-8 字节。u16 count 为参数槽数，0～255（Java 方法描述符的有限参数槽约束，实际签名以可信目录确定）。

1. service.interfaceName（Class.getName，嵌套 $ 保留）
2. service.group（P0 default）
3. service.version（P0 1.0.0）
4. method.methodName
5. 参数槽 count（u16），紧随 count 个 method.parameterTypeNames 的字符串，按擦除类型 Class.getName 精确表示，数组用 JVM 名称形式。

路由总长度≤min(65536,M-H)，count 在预分配列表前核对≤255且 count≤剩余/3（每项最少2字节长度+1字节数据）。每个字段先检查2字节可读、长度非零且≤剩余，再在小段内以 CharsetDecoder REPORT 严格恢复，包括合法 Unicode（不规范化、不 trim、不忽略大小写）。沿用 ServiceIdentity/MethodSignature 原有非空、非 blank、无首尾空白校验；禁止非法 UTF-8/超量/未耗尽/剩余字段。名称本地输出采用 CharsetEncoder REPORT；发送前以有界 UTF-8 长度扫描和剩余限额预检，实际路由数组先取得容量再分配；生产不得按远端长度任意分配或引入无界缓存。实验小型 DataOutputStream 是语义夹具，生产不采用其无显式增长许可的实现。

准备引用和暴露时对可信目录适用方法执行相同名称可编码性及路由最小空间预检，保留 TypeShape/MethodPlan 与原有 PlanEntry；建议路由不可编码或 M 无法容纳路由+最小业务根的单方法不可用，全不可用时引用/暴露失败，诊断有界。该限制会拒绝极长合法 Java 名称或签名，作用范围为本地协议准入。禁止为每方法默认缓存最大路由数组；首版按调用准备，若缓存需进入实例元数据预算。接收后用完整 ServiceIdentity 与 MethodSignature 从本地目录精确查找，不调用 Class.forName，不使用网络返回类型或业务对象决定方法。

## 4. 业务区、错误和发送前验证

| kind/status | 路由/业务 | 处理 |
|---|---|---|
| REQUEST/0 | R>0，body>0 | 按本地方法计划恢复精确参数向量；零参仍为 [] |
| RESPONSE/VALUE | R=0，body>0 | 非 void 返回；null 由现有声明合同验证 |
| RESPONSE/VOID | R=0，body=0 | 仅 void.class；不调用 BodyCodec |
| RESPONSE/ERROR | R=0，body>0 | 独立两槽 ErrorBody，不依赖业务计划 |
| 其他组合 | 已安全框定时可拒绝对应消息 | 见 §5 |

在客户端准备任务中先确定路由长度，B=M-H-R，再使用 CodecAssembly.writeArguments；服务端按同一编码输出 VALUE/VOID/ERROR，B=M-H。写入完成获得 SealedBody，核对 actual length、分支、固定 encoding，生成等长完整帧。当前 SealedBody 只读 ByteBuffer、实际容量独立许可，连同路由暂存及新 direct frame 的实际并存量按07登记。编码失败原许可先清理，若可靠证据及连接允许，服务端只尝试一次固定 ERROR；ERROR 本身失败不重复生成。接收端 frame owner 承担完整 backing 责任，按 validated offset/length 向现有 CodecAssembly.readArguments/readValue/readError 借用，不额外复制业务数组，B 可取已验证实际业务段长度。单次操作预算及严格逻辑 EOF 继续使用06H。恢复成功后仍需调用协调者在截止与连接身份下提交真实终态。

## 5. 失败与关联策略

| 阶段 | 候选处理及错误语义 |
|---|---|
| magic/version/未知 kind/非法 ID 使身份或布局不可信 | 立刻拒绝并关闭对应连接，无伪造错误响应 |
| 负长度、超 M、超 R、部分帧到期或截断 | 关闭相关连接，实际释放，禁止按声明扫描/丢弃巨量字节；未实际提交的调用按可信证据处置 |
| 完整请求 route 结构/状态非法、无该服务/方法等 | 边界身份和编码安全且可接纳时返回 REQUEST_PROTOCOL/SERVICE_NOT_FOUND/METHOD_NOT_FOUND，未进入业务；否则按连接/通信事实结束 |
| 完整请求未知编码 | 不恢复业务，无可安全共享错误编码时关闭该连接（推荐明确协议处置）；P1 禁止静默换码 |
| 匹配响应状态/编码/分支与返回计划不符 | PROTOCOL；边界安全只结束对应调用 |
| 匹配响应 JSON/错误体内容/限额失败 | CONVERSION（或真实 RESOURCE/INTERNAL，依03设计）；无新可信执行证据 |
| 合法匹配 ERROR | 按 RemoteErrorCode.map 及关联/截止协调产生证据，未知合法类别 UNKNOWN |
| 安全边界及身份、无匹配响应 | 丢弃并释放；不解析业务对象；安全但状态非法的无匹配响应候选同样丢弃并诊断，待确认 |
| 方向不符合连接角色 | 拒绝并关闭对应连接，P0无服务端主动业务回调 |

一条长消息引发的容量拒绝不能扩大其他连接失败范围。已安全形成完整帧但工作接纳不足，服务端有可靠未执行证据时在现有有限许可内尝试 SERVER_BUSY；客户端按实际段恢复拒绝归 CLIENT_RESOURCE，真实发送证据继续由协调者维护。无法保证安全回复时允许连接/通信失败或超时，错误消息同样受限。真实快响应关联、重复/迟到、错误映射及关闭竞争留 G1/V4/G2。

## 6. 候选类型、实施条件与验收

在 core 的 protocol 包内建议本地不可变 FrameHeader（kind、encoding、status、requestId、routeLength、bodyLength）、RequestRoute（ServiceIdentity、MethodSignature）、WireProtocol 固定码与长度校验/头路由编码。头从24个已知字节按大端解析；安全布局判定与分支合法性分成两个明确步骤，后者仍需本地调用计划。路由接口接收已接纳 byte[]/offset/length，按区段限制；生产写入采用已取得许可的目标缓冲，避免任意扩容。网络层只负责承接完整协议帧，不持 BeanIndex/业务目标，不重复 JSON 解析。

本地实验 F1～F7 获得拆分、组合、边界、实际 CodecAssembly、路由 Unicode、部分帧及物理 backing 证据。实际 1 KiB/1 MiB 边界，路由样例103 B。[D2-NET-01](../04-development/tasks/D2-NET-网络与协议实施任务组.md#21-实施与验收) 已验证16 MiB头边界、64 KiB路由及255槽、局部分支与目录准入；实际16 MiB网络组帧及无匹配响应处置随对应角色验证。固定布局、M/R 与路由不可用规则已实现，涉及连接方向、未知编码及真实响应匹配的处置由角色协调验证。G1/G3 继续按07门槛，G2不在本次关闭。

### 6.1 实施接口

WireProtocol 在读取头部时只校验安全布局、ID 和长度，保留状态、编码用于后续 checkBranch。读取成功才推进原 ByteBuffer，始终使用固定大端。WireProtocol.routeLength 对 UTF-16 文本执行有界 UTF-8 长度预检，writeRoute 写入调用方已接纳的精确区段，不分配逐字段编码数组。读取采用严格 UTF-8、局部区段、固定限额，重复参数类型按签名的有序槽保留。

ProtocolAssembly.prepare 以已有 CodecAssembly.PreparedMethods 为基础，将可恢复但线表示不可用的方法记录为 PlanEntry.Unsupported(ROUTE)。只保存可用路由的长度，不缓存编码数组。全不可用时报告固定 METHOD_UNSUPPORTED 诊断。出站 OutboundFrame 持有原 SealedBody，可写至调用方的已接纳目标；close 释放实际许可。入站已接纳的完整帧由原持有者管理，装配在精确偏移借用业务区并复用 CodecAssembly。readArguments 返回已恢复的可信方法、参数和已验证的头。响应转换前由调用方完成连接及尝试匹配。VOID 不读取业务体，ERROR 继续使用独立两槽合同。详见[任务验收](../04-development/tasks/D2-NET-网络与协议实施任务组.md#21-实施与验收)。
