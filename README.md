# SpanRPC

SpanRPC 是一个开发中的轻量级 Java RPC 框架，计划使用 Java 21、Netty 和 TCP，支持固定地址直连及 Nacos 服务注册与发现。项目关注调用正确性、并发安全、资源上限与故障处理。

## 当前阶段

在 [D0-01 工程初始化](docs/04-development/tasks/D0-01-工程初始化.md#7-实施记录)的基础上，`span-rpc-core` 已实现[服务身份与方法模型](docs/03-design/02-服务身份与方法模型.md)，通过 [D1-01 六项局部验收](docs/04-development/tasks/D1-01-服务身份与方法描述.md#7-实施记录)和 [D1-02 七项局部验收](docs/04-development/tasks/D1-02-可信方法目录与声明类型.md#4-实施记录)。

- `ServiceIdentity` 使用接口二进制名、分组和版本标识服务。P0 默认分组为 `default`，服务版本为 `1.0.0`。
- `MethodSignature` 根据方法名和按声明顺序排列的擦除参数类型名区分重载。
- `MethodDescriptor` 校验单个接口方法，保留声明接口、擦除类型、原始泛型和变参信息。
- `TypeShape` 和 `InterfaceTypeResolver` 在服务接口的继承上下文中解析泛型声明，保留未绑定变量及通配符。
- `MethodCatalog` 和 `ServiceMethod` 按真实擦除签名建立不可变目录，保留同键声明视图。经验证的桥接方法只用于本地映射。
- `ServiceDefinition` 和 `BoundMethod` 为提供者准备可信接口方法的访问权限和目标绑定，准备期间不调用业务方法。

目录与绑定仅在本地生效。[Java 21 反射实验](docs/05-testing/experiments/service-model/method-catalog-reflection/README.md)及目录测试覆盖了继承、泛型和桥接行为。[序列化总体路线](docs/03-design/06A-序列化总体技术路线评审.md)已确认，优先采用 Jackson Core。[V2-05 综合实施合同与准入评审](docs/03-design/06H-序列化实施合同与准入评审.md)已获确认，[D2-SER-01～04](docs/04-development/tasks/D2-SER-序列化实施任务组.md#51-实施与验收记录) 已完成生产局部验收，包含可信方法计划、固定 Jackson Core 的六向 JSON 编解码、受限载体、错误体及组件替换装配。D1-03/04/05 错误、配置、时间及生命周期基础已就绪。D2-NET-01～03 已局部验收，覆盖固定帧与路由、真实 NIO 组帧及有限发送接管。后续按门槛验证角色共享合同。[D2-NET-03 验收](docs/04-development/tasks/D2-NET-网络与协议实施任务组.md#41-实施与验收)

| 模块 | 用途 | 当前直接依赖 |
|---|---|---|
| `span-rpc-core` | 原生 Java 核心 | Jackson Core 2.21.10、Netty 4.2.22.Final（transport / buffer）；测试使用 JUnit Jupiter |
| `span-rpc-registry-nacos` | Nacos 适配 | `span-rpc-core` |
| `span-rpc-examples` | 示例应用 | `span-rpc-core`、`span-rpc-registry-nacos` |

## 构建与测试

安装完整的 JDK 21 和 Maven 3.9.x，将 `JAVA_HOME` 指向 JDK 21。首次构建需要能从 Maven 仓库解析插件和 JUnit，无需启动 Nacos。

在仓库根目录执行以下命令，确认 `java`、`javac` 和 Maven 使用的 Java 均为 21。

```sh
java -version
javac -version
mvn -version
mvn clean verify
```

构建成功时，父工程和三个子模块均显示 `SUCCESS`。在 `span-rpc-core/target/surefire-reports/` 下可查看模型、可信目录、序列化、错误、配置及生命周期等测试的结果。仅 Nacos 适配和示例模块尚无生产类，构建时会出现空 JAR 警告。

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
