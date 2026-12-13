# SpanRPC

SpanRPC 是一个开发中的轻量级 Java RPC 框架，计划使用 Java 21、Netty 和 TCP，支持固定地址直连及 Nacos 服务注册与发现。项目关注调用正确性、并发安全、资源上限与故障处理。

## 当前阶段

当前工程可以构建三个 Maven 子模块，并在 `span-rpc-core` 中运行 Java 21 冒烟测试。三个模块尚无生产类，JAR 仅含构建元数据，暂不提供 RPC 调用或可运行示例。[服务身份与方法模型设计](docs/03-design/02-服务身份与方法模型.md)的 D1-01 独立范围及[实施任务](docs/04-development/tasks/D1-01-服务身份与方法描述.md)已就绪，待明确开发指令。详见 [D0-01 工程初始化记录](docs/04-development/tasks/D0-01-工程初始化.md#7-实施记录)。

| 模块 | 用途 | 当前直接依赖 |
|---|---|---|
| `span-rpc-core` | 原生 Java 核心 | 仅测试使用 JUnit Jupiter |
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

构建成功时，父工程和三个子模块均显示 `SUCCESS`。在 `span-rpc-core/target/surefire-reports/` 下可查看 `BuildSmokeTest` 的执行结果。当前三个模块均会出现空 JAR 警告，符合本阶段预期。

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
- [技术决策记录](docs/06-decisions/技术决策记录.md)

## 开发原则

先确认需求，再进行概要设计、模块设计、实现与测试。参考 Dubbo 的设计思想，不要求兼容 Dubbo 协议。核心框架独立于 Spring，后续提供 Spring Boot 集成。
 
详见[最终需求审查报告](docs/01-requirements/review/07-最终需求审查报告.md)。
