# SpanRPC

SpanRPC 是一个开发中的轻量级 Java RPC 框架，使用 Java 21、Netty 和 TCP。支持本机双进程直连，以及经 Nacos 注册和发现的真实 TCP 调用。

## 运行双进程直连示例

安装 JDK 21 和 Maven 3.9.x 后，在仓库根目录打开 PowerShell，执行以下命令。

```powershell
.\span-rpc-examples\run-direct.ps1
```

首次运行会构建、测试并复制运行时依赖。脚本启动独立的提供者 JVM，等它在 `127.0.0.1` 绑定空闲端口后，再启动消费者 JVM。双方通过 TCP 交换请求与响应，处理一次调用后退出。输出示例如下，端口由系统分配。

```text
READY 127.0.0.1:53255
84 / 2 = 42
```

再次执行默认复用构建产物。更新源码或依赖后加 `-Rebuild`。同一个提供者同时装配 `Calculator` 和 `GreetingService`，每次启动可任选下列调用之一。原来的整数除法命令仍可使用。

```powershell
.\span-rpc-examples\run-direct.ps1 -Dividend 99 -Divisor 3
.\span-rpc-examples\run-direct.ps1 -Operation add -Left 7 -Right 12
.\span-rpc-examples\run-direct.ps1 -Operation greet -Name SpanRPC
.\span-rpc-examples\run-direct.ps1 -Dividend 84 -Divisor 0
```

前三次分别输出 `99 / 3 = 33`、`7 + 12 = 19`、`Hello, SpanRPC!`。除数为零时消费者输出 `RPC failed: REMOTE_BUSINESS`，以状态码 1 退出。

<details>
<summary>分别启动提供者和消费者</summary>

在根目录准备运行时依赖。下面的 PowerShell 命令给当前进程指定较短的 JDK Selector 临时路径。Linux 和 macOS 可省略该参数，并将类路径分隔符改为 `:`。

```powershell
mvn -B -ntp clean verify org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DincludeScope=runtime" "-Djdk.net.unixdomain.tmpdir=$PWD"
```

在第一个终端启动提供者，等待 `READY 127.0.0.1:19090`。

```powershell
java "-Djdk.net.unixdomain.tmpdir=$PWD" -cp "span-rpc-examples/target/classes;span-rpc-examples/target/dependency/*" edu.swu.fcj.spanrpc.examples.direct.DirectProvider 19090
```

在 60 秒内从第二个终端的仓库根目录发起调用。下例参数依次为端口、被除数、除数。也可将 `19090 84 2` 换成 `19090 add 7 12` 或 `19090 greet SpanRPC`。每次调用前重新启动提供者。端口被占用时可为两端指定相同的其他端口。

```powershell
java "-Djdk.net.unixdomain.tmpdir=$PWD" -cp "span-rpc-examples/target/classes;span-rpc-examples/target/dependency/*" edu.swu.fcj.spanrpc.examples.direct.DirectConsumer 19090 84 2
```

</details>

客户端通过 `DirectClient.refer` 取得类型化的服务代理，然后直接调用接口方法。例如，提供者启动后可执行下列 Java 代码。示例用于可信本机环境，服务端每次启动处理一次请求。

```java
var config = ClientConfig.create(RegistryMode.DIRECT, null, null, null, null);
try (var client = new DirectClient(config)) {
    var target = IpEndpoint.ofLiteral("127.0.0.1", 19090);
    Calculator calculator = client.refer(Calculator.class, target);
    client.start();
    System.out.println(calculator.divide(84, 2));
}
```

代理准备在本地完成，首次调用才建立连接。同一客户端实例可在一条连接上依次调用同一地址的多个方法和服务。下面的命令让提供者在同一连接上处理一次除法、一次加法和一次问候，随后双方关闭连接并退出。构建和运行记录见 [DEMO-04 直连顺序复用](docs/04-development/tasks/DEMO-04-直连顺序复用.md)。

```powershell
.\span-rpc-examples\run-direct.ps1 -Rebuild -Operation sequence
```

同一 `DirectClient` 可由多个业务线程调用，同一连接最多接纳四个在途请求。响应按连接和请求号匹配，业务线程独立等待自己的结果。独立提供者 JVM 的乱序回归和单请求超时隔离见 [DEMO-05 同连接并发与响应匹配](docs/04-development/tasks/DEMO-05-同连接并发与响应匹配.md)。

客户端可以在 `start()` 前准备引用，业务调用从启动成功后开始。提供者由 `DirectServer.start()` 绑定端口。应用控制线程可对任一角色调用 `shutdown()` 获取 `CleanupReport`，其中记录关闭期限内仍未确认释放的责任。见 [DEMO-06 直连启动与有界关闭](docs/04-development/tasks/DEMO-06-直连启动与有界关闭.md)。

双 JVM 同时提供与消费服务的验收入口、测试范围和结果见 [D5-01 双进程直连主路径](docs/04-development/tasks/D5-01-双进程直连主路径验收.md)。

关闭与超时的先后由单调时钟判定，已确定的调用结果保留。迟到或重复响应的隔离和连接释放证据见 [D5-02 直连终态与资源释放](docs/04-development/tasks/D5-02-直连终态与资源释放.md)。

## 验证 Nacos 注册、调用与注销

准备独立的 Nacos 3.3.2 单节点。Windows 可解压 [Nacos 3.3.2 官方发行包](https://github.com/alibaba/nacos/releases/tag/3.3.2)，从解压目录运行 `.\bin\startup.cmd -m standalone`。按官方说明配置服务端认证密钥和身份，并在首次运行时初始化管理员。默认客户端 HTTP 端口为 `8848`，gRPC 端口为 `9848`。本地需要换端口时，配置 `nacos.server.main.port` 并把新端口传给示例，gRPC 仍使用主端口加 1000。 [Nacos 官方单机启动说明](https://nacos.io/en/docs/latest/quickstart/quick-start/)

在运行进程的环境中设置 `SPAN_RPC_NACOS_USERNAME` 和 `SPAN_RPC_NACOS_PASSWORD`，凭据由独立测试实例提供。然后在仓库根目录运行。

```powershell
mvn -B -ntp verify org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DincludeScope=runtime" "-Djdk.net.unixdomain.tmpdir=$PWD"
java "-Djdk.net.unixdomain.tmpdir=$PWD" -cp "span-rpc-examples/target/classes;span-rpc-examples/target/dependency/*" edu.swu.fcj.spanrpc.examples.nacos.NacosSmoke 8848 19090
```

示例在同一 JVM 中装配两端，通过真实 Nacos 查询和本机 TCP 完成调用。提供者注册接口的完整服务身份，客户端用 `client.refer(GreetingService.class)` 创建代理。预期可看到 `REGISTERED`、`RPC Hello, Nacos!` 和 `DEREGISTERED`。最后由独立 SDK 查询确认该实例消失。完成验证后可关闭本地测试节点。验证范围见 [DEMO-07](docs/04-development/tasks/DEMO-07-Nacos注册发现与真实调用.md)。

## 当前阶段

在 [D0-01 工程初始化](docs/04-development/tasks/D0-01-工程初始化.md#7-实施记录)的基础上，`span-rpc-core` 已实现[服务身份与方法模型](docs/03-design/02-服务身份与方法模型.md)，通过 [D1-01 六项局部验收](docs/04-development/tasks/D1-01-服务身份与方法描述.md#7-实施记录)和 [D1-02 七项局部验收](docs/04-development/tasks/D1-02-可信方法目录与声明类型.md#4-实施记录)。

- `ServiceIdentity` 使用接口二进制名、分组和版本标识服务。P0 默认分组为 `default`，服务版本为 `1.0.0`。
- `MethodSignature` 根据方法名和按声明顺序排列的擦除参数类型名区分重载。
- `MethodDescriptor` 校验单个接口方法，保留声明接口、擦除类型、原始泛型和变参信息。
- `TypeShape` 和 `InterfaceTypeResolver` 在服务接口的继承上下文中解析泛型声明，保留未绑定变量及通配符。
- `MethodCatalog` 和 `ServiceMethod` 按真实擦除签名建立不可变目录，保留同键声明视图。经验证的桥接方法只用于本地映射。
- `ServiceDefinition` 和 `BoundMethod` 为提供者准备可信接口方法的访问权限和目标绑定，准备期间不调用业务方法。
- [`ServiceDispatcher`](docs/03-design/10-服务端分派与执行设计.md) 按服务身份和声明签名定位绑定，恢复参数后调用接口方法，区分正常值、空引用、void 和受控错误。新增服务只需在提供者装配时加入对应的 `ServiceDefinition`，无需改动分派器。

目录与绑定仅在本地生效。[Java 21 反射实验](docs/05-testing/experiments/service-model/method-catalog-reflection/README.md)及目录测试覆盖了继承、泛型和桥接行为。[序列化总体路线](docs/03-design/06A-序列化总体技术路线评审.md)已确认，优先采用 Jackson Core。[V2-05 综合实施合同与准入评审](docs/03-design/06H-序列化实施合同与准入评审.md)已获确认，[D2-SER-01～04](docs/04-development/tasks/D2-SER-序列化实施任务组.md#51-实施与验收记录) 已完成生产局部验收，包含可信方法计划、固定 Jackson Core 的六向 JSON 编解码、受限载体、错误体及组件替换装配。D1-03/04/05 错误、配置、时间及生命周期基础已就绪。D2-NET-01～03 已局部验收，覆盖固定帧与路由、真实 NIO 组帧及有限发送接管。后续按门槛验证角色共享合同。[D2-NET-03 验收](docs/04-development/tasks/D2-NET-网络与协议实施任务组.md#41-实施与验收)

| 模块 | 用途 | 当前直接依赖 |
|---|---|---|
| `span-rpc-core` | 原生 Java 核心 | Jackson Core 2.21.10、Netty 4.2.22.Final（transport / buffer）；测试使用 JUnit Jupiter |
| `span-rpc-registry-nacos` | Nacos 适配 | `span-rpc-core`、Nacos Java SDK 3.3.2 |
| `span-rpc-examples` | 双进程直连与 Nacos 示例 | `span-rpc-core`、`span-rpc-registry-nacos`、`netty-transport`，测试使用 JUnit Jupiter |

## 构建与测试

安装完整的 JDK 21 和 Maven 3.9.x，将 `JAVA_HOME` 指向 JDK 21。首次构建需要能从 Maven 仓库解析插件和 JUnit，无需启动 Nacos。

在仓库根目录执行以下命令，确认 `java`、`javac` 和 Maven 使用的 Java 均为 21。

```sh
java -version
javac -version
mvn -version
mvn clean verify
```

构建成功时，父工程和三个子模块均显示 `SUCCESS`。在 `span-rpc-core/target/surefire-reports/` 和 `span-rpc-examples/target/surefire-reports/` 下分别查看核心测试和双进程调用测试。真实 Nacos 验证由上面的独立示例运行。

如需同时检查模块依赖，在同一次构建中输出依赖树，无需预先执行 `mvn install`。

```sh
mvn clean verify org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree
```

## 文档入口

- [项目文档总览](docs/README.md)
- [需求文档](docs/01-requirements/README.md)
- [概要设计](docs/02-architecture/README.md)
- [详细设计](docs/03-design/README.md)
- [开发计划](docs/04-development/README.md)
- [测试与验证总览](docs/05-testing/README.md)
- [技术决策记录](docs/06-decisions/技术决策记录.md)

## 开发原则

先确认需求，再进行概要设计、模块设计、实现与测试。参考 Dubbo 的设计思想，不要求兼容 Dubbo 协议。核心框架独立于 Spring，后续提供 Spring Boot 集成。
 
详见[最终需求审查报告](docs/01-requirements/review/07-最终需求审查报告.md)。

Windows 环境若 JDK Selector 报内部唤醒连接错误，可为 Maven 测试 JVM 指定短的工作区 socket 临时路径。命令和复现证据见 [D2-NET-02 验收](docs/04-development/tasks/D2-NET-网络与协议实施任务组.md#31-实施与验收)。
