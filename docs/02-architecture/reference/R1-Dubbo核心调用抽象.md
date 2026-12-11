# R1：Dubbo 核心调用抽象——从 Java 方法到统一调用体系

研究版本：Apache Dubbo 3.3.6，固定提交 [f158588](https://github.com/apache/dubbo/commit/f1585880bee4ca7776f44380c47c994217721ffe)。SpanRPC 需求基线 1.9。本文是 H2 的第一批源码研究，不是 SpanRPC 已批准的详细设计。源码链接均固定到同一提交；文中教学代码是重新编写的简化示例，不是 Dubbo 原码，也不是可直接投入生产的实现。

## 1. 先理解 Dubbo 要解决什么问题

假设订单应用通过 UserService 查询用户：

```java
public interface UserService {
    User find(Long id);
    User find(String externalId);
}
User user = userService.find(1001L);
```

如果 userService 是普通 UserServiceImpl 对象，JVM 可以直接调用实现方法。但消费者没有远程对象，它只能通过网络发送调用信息。因此 userService 实际上可以是代理对象：它接收到方法调用后，将其转交给框架。

仅实现代理并不难。困难在于代理之后的执行方式可能不同：直连某个提供者、从集群选择提供者、本地执行、经 Filter 增加处理等。如果代理直接写死 Nacos 查询、负载均衡和 Netty 发送，任何执行策略变化都可能修改代理。

Dubbo 的关键思路是将问题拆成三部分：

| 概念 | 回答的问题 | 生命周期直觉 |
|---|---|---|
| Invoker | 谁具有执行调用的能力？ | 通常跨多次调用存在 |
| Invocation | 这一次要调用什么？ | 通常每次代理业务调用创建；内部可复制、增强 |
| Result | 这次执行的结果怎样表达？ | 与执行有关，可能尚未完成 |

不要把 Invoker 当成一次请求，也不要把 Invocation 当成 TCP 消息。前者是执行能力对象，后者是调用描述，网络消息是协议层的表示。

## 2. Invoker：统一执行能力，而非统一成一个大类

### 2.1 接口提供了什么

[Invoker.java 28~44](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/Invoker.java#L28-L44) 继承 [Node](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-common/src/main/java/org/apache/dubbo/common/Node.java#L22-L42)，关键方法是 getInterface() 和 invoke(Invocation)。Node 还提供 getUrl()、isAvailable() 和 destroy()。T 表示服务接口类型，不表示方法返回值类型；一个 UserService 可以有多种不同返回值的方法。

Invoker 本身没有声明必须使用 TCP、必须选择地址或者必须反射。具体对象决定 invoke 的行为。理解这一点需要运用 Java 的多态：调用方持有接口类型，运行时调用实际对象的实现。

### 2.2 同一个接口，为什么可以有不同实现

以下是教学示例，只表达设计思想，省略泛型、安全、异步、异常、资源管理等生产机制：

```java
interface CallExecutor {
    Object execute(CallData call);
}
final class RemoteExecutor implements CallExecutor {
    private final Transport transport;
    RemoteExecutor(Transport transport) { this.transport = transport; }
    public Object execute(CallData call) {
        return transport.exchange(call);
    }
}
final class LocalExecutor implements CallExecutor {
    private final UserService service;
    LocalExecutor(UserService service) { this.service = service; }
    public Object execute(CallData call) {
        return service.find((Long) call.arguments()[0]);
    }
}
```

这里 Transport 和 CallData 是示意类型；LocalExecutor 只演示 Long 重载，不是安全的通用方法分派器。上层不需要知道 executor 是本地还是远端，只需调用 execute。更换具体执行者不改变上层调用入口。

Dubbo 实际存在两类关键实现：

- [AbstractProxyInvoker](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/proxy/AbstractProxyInvoker.java#L44-L117)：持有真实服务对象 proxy，通过 doInvoke 执行业务方法。
- [DubboInvoker](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-dubbo/src/main/java/org/apache/dubbo/rpc/protocol/dubbo/DubboInvoker.java#L90-L145)：持有协议通信能力，把 Invocation 包入 Request 并调用 ExchangeClient。
- 集群执行也可以表现为 Invoker；R2 将深入核对集群对象怎样选择下层 Invoker。本批不宣称已走查完整集群链。

### 2.3 统一抽象带来的价值和代价

```mermaid
flowchart TD
    P["消费者代理"] --> I["Invoker 合同"]
    I -. "可能的实现" .-> R["远程 DubboInvoker"]
    I -. "可能的实现" .-> C["集群调用器（R2）"]
    I -. "可能的实现" .-> L["提供者 AbstractProxyInvoker"]
    R --> E["ExchangeClient"]
    L --> B["真实业务对象"]
```

此图是类型关系示意，不表示消费者代理会直接持有远端 JVM 中的提供者对象。统一抽象允许代理、装饰器、集群层围绕相同输入输出组织行为，也便于用替代实现测试。但相同签名不保证相同语义：集群执行可以覆盖多次尝试，单目标执行只负责具体请求，服务端执行真实业务。若没有清楚的职责边界，统一抽象反而掩盖超时、重试和资源归属问题。

## 3. Invocation：把方法调用转化成框架可处理的数据

### 3.1 为什么只保存方法名和参数值不够

假设 find(Long) 和 find(String) 都存在，调用 find((Long) null)。如果只保存方法名 find 和参数 null，接收方不能从 null.getClass() 推断类型。即使参数非空，声明参数可能是接口或父类型，运行时对象可能是子类；根据运行时类型定位方法也可能找错重载。

因此至少需要保存服务身份、方法名、声明参数类型、参数值。具体类型恢复、泛型及合法方法校验必须以服务端已暴露接口的可信声明为依据，而不是接受远端任意类名并加载执行。

### 3.2 Dubbo 实际保存哪些信息

[Invocation.java](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/Invocation.java#L37-L181) 定义调用数据合同，[RpcInvocation.java](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/RpcInvocation.java#L58-L97) 是具体实现。

| 信息 | 实际成员或接口 | 用途 |
|---|---|---|
| 服务身份 | targetServiceUniqueName、protocolServiceKey、interfaceName | 识别目标服务和协议服务键 |
| 方法 | methodName、parameterTypes | 准确定位声明签名 |
| 参数 | arguments | 实际业务数据 |
| 类型描述 | parameterTypesDesc、compatibleParamSignatures | 支持方法签名描述 |
| 附加信息 | attachments | 可传递给对端的调用附加信息 |
| 本地属性 | attributes | 源码注明仅调用方使用，不出现在 wire |
| 本地执行上下文 | invoker、returnType、returnTypes、invokeMode、invokedInvokers | 执行、类型与模式等框架内部信息 |

源码中不少字段标为 transient，不能由此推导整个协议编码细节；真正发送哪些字段由具体 codec 决定，R3 再研究。RpcInvocation 也不是不可变对象，存在 setter、附件及属性操作；其附件锁不意味着任意组合操作和业务参数对象都线程安全。

### 3.3 SpanRPC 应当怎样理解这个设计

建议区分三个层面，而不是复制一个包含全部字段的 RpcInvocation：

- 调用描述：服务身份、方法签名、参数，回答要做什么。
- 本地调用上下文：总截止、状态、尝试次数、结果交付等，回答当前调用如何推进。
- 网络请求：协议定义的可传输数据及连接作用域请求标识，回答如何在两端交换。

这些是候选概念而非确定类名。不允许把本地 Future、连接对象或任意内部属性直接作为网络数据；也不将客户端单调时钟的绝对值直接用作远端时钟截止。对应 RPC-02~05、CON-02、TIME-01~03、RET-07、PRO-02~07。

## 4. 消费者代理：真实调用是怎样进入 Invoker 的

### 4.1 创建代理与执行调用是两件事

[JdkProxyFactory.getProxy](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/proxy/jdk/JdkProxyFactory.java#L31-L38) 使用 JDK Proxy.newProxyInstance，传入接口列表和 InvokerInvocationHandler。另一个实现 [JavassistProxyFactory](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/proxy/javassist/JavassistProxyFactory.java#L42-L77) 使用生成的代理，失败时尝试 JDK 工厂。研究 JDK 路径便于理解，不表示 Dubbo 所有配置都采用 JDK 代理。

创建代理时 handler 保存 Invoker、服务模型和协议服务键；之后调用业务方法才会进入 handler.invoke。代理和 handler 可跨调用复用，不需要每次调用重新生成代理。

### 4.2 实际调用链（已核对）

[InvokerInvocationHandler.invoke](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/proxy/InvokerInvocationHandler.java#L43-L82)：

1. 对 Object 声明的方法，以及源码中的特定方法分支进行本地处理；不把每个 Java 方法都送去远端。
2. 从反射 Method 读取方法名和声明参数类型。
3. 创建 RpcInvocation，传入 serviceModel、接口名、协议服务键及实际参数。
4. 若存在 ConsumerModel，附加方法模型等本地属性。
5. 调用 InvocationUtil.invoke，而不是在 handler 中直接发送 Netty 请求。

[InvocationUtil.invoke](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/proxy/InvocationUtil.java#L39-L105) 保存原服务上下文、设置服务键及消费者 URL，在正常或 profiler 分支调用 invoker.invoke 后执行 recreate，finally 恢复原上下文。这里的上下文恢复有明确作用：同一线程可能连续或嵌套调用不同服务，不能把本次服务上下文留给下一次调用。

```mermaid
sequenceDiagram
    participant U as 用户代码
    participant P as Java代理
    participant H as InvokerInvocationHandler
    participant X as InvocationUtil
    participant I as 实际Invoker
    U->>P: find(1001L)
    P->>H: invoke(proxy, Method, args)
    H->>H: 本地方法分支或创建RpcInvocation
    H->>X: invoke(invoker, rpcInvocation)
    X->>X: 设置服务身份与上下文
    X->>I: invoke(rpcInvocation)
    I-->>X: Result
    X->>X: recreate并恢复上下文
    X-->>H: 用户值或异常
    H-->>U: 返回或抛出
```

这个图以普通业务调用为主线，省略代理生成、诊断与集群包装。实际同步等待位置不是 handler 中的 recreate，而是经典协议的 AbstractInvoker 路径，见第5节。

## 5. Result：结果内容与等待机制为什么要区分

### 5.1 不能只返回 Object

若返回 null，可能是业务合法返回 null、void、尚未取得结果，或者某种错误被错误吞掉。框架需要独立表达成功、业务异常、框架失败及完成状态。Dubbo 的 Result 合同有 getValue、getException、hasException、recreate、get、thenApply 等方法（[Result.java](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/Result.java#L46-L187)）。

### 5.2 AppResponse 与 AsyncRpcResult

[AppResponse](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/AppResponse.java#L54-L131) 表示具体业务响应，保存结果及异常，也有附件。recreate 若存在异常则抛出，否则返回 result。其等待/回调方法直接拒绝使用（[237~259行](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/AppResponse.java#L237-L259)），因为它不是一个等待中的执行过程。它具有 setter，因此不能称为不可变终态对象。

[AsyncRpcResult](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/AsyncRpcResult.java#L54-L87) 则保存 CompletableFuture<AppResponse>、Invocation、Executor 及相关上下文。它能够等待未来的业务响应或注册后续处理。二者不是继承父子关系，而是分别实现 Result；AsyncRpcResult 持有 Future，Future 完成后携带 AppResponse。

```mermaid
flowchart TD
    R["Result 接口"] -. "实现" .-> A["AppResponse：业务响应"]
    R -. "实现" .-> B["AsyncRpcResult：执行结果包装"]
    B --> F["CompletableFuture"]
    F --> A
    A --> V["值或异常"]
```

### 5.3 为什么对外同步，内部仍可异步

经典 Dubbo TCP 双向请求路径已核对以下实际代码：

- [DubboInvoker.doInvoke](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-dubbo/src/main/java/org/apache/dubbo/rpc/protocol/dubbo/DubboInvoker.java#L90-L145) 选择 ExchangeClient、计算 timeout，创建请求；双向分支执行 currentClient.request(...).thenApply(AppResponse.class::cast)，包装 AsyncRpcResult 后返回。单向模式不在 SpanRPC 当前范围内。
- [AbstractInvoker.invoke](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/protocol/AbstractInvoker.java#L173-L210) 准备 Invocation（包括 invokeMode），执行 doInvokeAndReturn，再调用 waitForResultIfSync。
- [waitForResultIfSync](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/protocol/AbstractInvoker.java#L280-L335) 只在 SYNC 模式等待 asyncResult.get(timeout, TimeUnit.MILLISECONDS)，处理中断和超时等异常。
- [AsyncRpcResult.get](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/AsyncRpcResult.java#L197-L235) 存在 ThreadlessExecutor 的等待及任务处理分支；不能将它简化成所有模式都直接 Future.get。具体回调调度机制留 R3/R4。
- [AsyncRpcResult.recreate](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/AsyncRpcResult.java#L237-L247) 对 FUTURE、ASYNC、SYNC 路径分别处理：返回上下文中的 Future、默认返回值、或具体响应 recreate。不能笼统说 recreate 总会阻塞；getAppResponse 在未完成时还会返回默认响应（169~185行）。

以普通同步直连为例：发送请求后可以先获得未完成的 Future；调用线程等待自己的结果，而底层网络线程可以继续处理其他请求。这是一种对外同步语义与内部异步通信分离的架构。此处只确认源码路径，没有验证线程调度、端到端截止、公平性或实际性能。

### 5.4 对 SpanRPC 的重要启示

可考虑将内部完成机制与最终业务结果分离，且显式区分合法 null、受控错误与未完成状态。SpanRPC 的唯一终态、截止竞争、结果交付、真实资源释放及 P1 回调隔离要求仍需独立设计；Future 完成只能表达结果已发布，不自动证明发送停止或物理资源已释放。Dubbo AppResponse 的 Throwable 表示也不能直接照搬：SpanRPC 仅传受控错误，不承诺重建任意远端异常对象。

## 6. 提供者：为何也需要 Invoker

假设服务端持有 new UserServiceImpl()。协议接收到调用信息之后，如果直接在网络 Handler 内反射调用真实对象，会将服务定位、方法校验、业务调度与网络层绑在一起。

Dubbo 的 [JdkProxyFactory.getInvoker](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/proxy/jdk/JdkProxyFactory.java#L40-L50) 创建 AbstractProxyInvoker 的匿名子类，doInvoke 通过真实对象的 getMethod(methodName, parameterTypes) 查找方法并 invoke。Javassist 路径则通过 [Wrapper.invokeMethod](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/proxy/javassist/JavassistProxyFactory.java#L79-L91) 实现具体方法执行。

[AbstractProxyInvoker.invoke](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/proxy/AbstractProxyInvoker.java#L86-L158) 使用模板方法组织共同行为：
1. 父类持有 proxy、type、url，调用子类 doInvoke。
2. wrapWithFuture 将普通值变为 completedFuture；如果返回 CompletableFuture 或启动了框架异步上下文，则采用相应 Future。
3. handle 把值或异常转换为 AppResponse，再包装成 AsyncRpcResult。
4. 对 InvocationTargetException，取业务方法实际抛出的目标异常；其他 Throwable 可包装为 RpcException 抛出。

这里正好体现 Java 多态与模板方法：父类定义共同流程，子类只替换真正执行方法的步骤。调用父类 invoke 不代表父类必须知道具体实现方式。

注意：上述代码路径不等于对外暴露任意 public 方法的许可。Dubbo 其他组件的校验并未在本批全面研究。SpanRPC 必须依据已暴露接口的方法集合进行白名单校验，并使用受信任的声明类型恢复参数，不能直接把教学用 getMethod 作为完整安全实现。

## 7. Protocol：把服务引用和服务暴露连接起来

[Protocol.java](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-api/src/main/java/org/apache/dubbo/rpc/Protocol.java#L58-L108) 的核心是 export(Invoker) 和 refer(Class, URL)。

### 7.1 消费者 refer

[DubboProtocol.refer / protocolBindingRefer](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-dubbo/src/main/java/org/apache/dubbo/rpc/protocol/dubbo/DubboProtocol.java#L434-L450) 创建 DubboInvoker，将服务接口、URL 和 clients provider 等传入。随后代理工厂可以围绕 Invoker 创建用户可见的接口代理。这里确认的是经典协议绑定入口；完整 ReferenceConfig、集群包装与扩展装配留后续研究。不能据此断言连接必然在首次调用才建立，具体连接策略留 R3/R4。

### 7.2 提供者 export

[DubboProtocol.export](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-dubbo/src/main/java/org/apache/dubbo/rpc/protocol/dubbo/DubboProtocol.java#L335-L365) 根据服务 URL 创建 DubboExporter 并打开相应服务器。收到普通请求时，[reply](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-dubbo/src/main/java/org/apache/dubbo/rpc/protocol/dubbo/DubboProtocol.java#L120-L169) 从 Invocation 取或查找 Invoker，调用 invoker.invoke，再通过结果的异步处理返回响应；[getInvoker](https://github.com/apache/dubbo/blob/f1585880bee4ca7776f44380c47c994217721ffe/dubbo-rpc/dubbo-rpc-dubbo/src/main/java/org/apache/dubbo/rpc/protocol/dubbo/DubboProtocol.java#L287-L324) 根据协议服务键查找 exporter 并取得 Invoker。该路径包含 Dubbo 特有兼容分支，本文只讨论普通业务请求。

```mermaid
flowchart LR
    subgraph Consumer
        U["用户代理"] --> R["DubboInvoker"]
        R --> X["ExchangeClient"]
    end
    X -- "TCP请求/响应" --> H
    subgraph Provider
        H["协议接收与分派"] --> E["Exporter / 服务查找"]
        E --> L["AbstractProxyInvoker"]
        L --> B["业务实现"]
    end
```

这张图只表达逻辑职责，省略集群、编解码、线程及过滤器。Protocol 是服务暴露/引用的协议级抽象，不等同于字节编码器，也不等同于 Netty Channel。SpanRPC 可以借鉴协议与业务执行的分离，但是否需要与 Dubbo 同形的 Protocol SPI 需看其实际扩展需求；P0 不需要多传输实现。

## 8. 将研究结果转化为 SpanRPC 的候选设计

| 候选 | 实现方式 | 优势 | 代价 |
|---|---|---|---|
| A 集中实现 | 代理进入 RpcClient，由它处理全部调用步骤 | 入口少、初期直接 | 难分离调用状态、连接与发现，容易膨胀 |
| B 协调器+能力组件 | 代理进入核心协调器，发现、选择、单次通信、服务分派各有明确合同 | 容易明确时间、状态、资源责任，便于替代测试 | 需要设计跨组件事件和合同 |
| C 统一可组合执行体系 | 类似 Invoker 的抽象覆盖多种执行者与装饰层 | 组合复用，扩展自然 | 不同粒度的执行容易混淆，生命周期和链装配更复杂 |

目前倾向 B，并吸收 C 的有限执行抽象思想，而不是直接复制 Dubbo 全套接口。可以分别定义逻辑调用协调能力、单目标请求能力和服务端执行能力，在真正具有共同语义时再抽取统一合同。这个建议尚未批准，R2/R3 后再作总体架构比较。

| 建议借鉴 | 不直接移植 | 对应需求 |
|---|---|---|
| 代理只负责调用入口适配 | Dubbo 完整 RpcContext 和通用附件体系 | RPC-01~07、RPC-10 |
| 声明签名与调用数据分离 | 任意对象类型传输或远端任意 Throwable | RPC-02~06、PRO-06、ERR-02 |
| 异步完成与用户接口分离 | Dubbo 的默认返回值、单向调用及同步等待语义 | CON-09、RPC-08/09、TIME-03 |
| 服务端方法执行独立 | 未经接口许可的任意反射 | SVC-02、RPC-04、NFR-17 |
| 协议与业务职责分开 | 全套 Protocol/Invoker/SPI 包装、其他传输协议 | EXT-01/02、PRO-01 |

## 9. 后续架构设计必须回答的问题

- 逻辑调用与单次尝试的执行合同应否统一？终态由谁提交？（A2/A3、OPEN-04/08，V4）
- 调用描述、本地状态、网络消息分别包含哪些信息？声明类型怎样被可靠恢复？（A1、OPEN-01/03，V2）
- 代理及结果交付如何保证同步/异步边界、异常语义和 IO 进展？（A3/A5、OPEN-04/11/12，V4/V5）
- 协议提交与真实网络资源责任如何衔接？（A2/A6、OPEN-05/09，V3/V5）

## 10. 阅读检查与下一批研究

如果能够回答以下问题，就掌握了本批核心，而非仅记住类名：

1. 为什么 Invoker 不是一次请求？为什么同一个代理可以适配不同的 Invoker？
2. find((Long)null) 为什么必须保留声明参数类型？
3. 为什么 AsyncRpcResult 与 AppResponse 分开？同步等待究竟在哪一层？
4. 消费者和提供者的 Invoker 实际执行行为有何区别？
5. 为什么统一接口并不自动保证统一的终态、超时和资源语义？

下一批 R2 沿 Directory、RegistryDirectory、LoadBalance、AbstractClusterInvoker 和 FailoverClusterInvoker 研究集群选择及容错，特别解释为何单次远程执行与多候选调用策略需要分离。R3 再研究 Exchange、DefaultFuture、消息及超时。R1 本轮已读实际接口和方法体，未运行 Dubbo、未完整验证集群/线程/编解码/生命周期路径，也未关闭 REV-074。没有修改 SpanRPC 需求或正式代码。
