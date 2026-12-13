# SpanRPC

SpanRPC 是一个开发中的轻量级 Java RPC 框架，计划使用 Java 21、Netty 和 TCP，支持固定地址直连及 Nacos 服务注册与发现。项目关注调用正确性、并发安全、资源上限与故障处理。

## 当前阶段

在 [D0-01 工程初始化](docs/04-development/tasks/D0-01-工程初始化.md#7-实施记录)的基础上，`span-rpc-core` 已实现[服务身份与方法模型](docs/03-design/02-服务身份与方法模型.md)，并通过 [D1-01 六项局部验收](docs/04-development/tasks/D1-01-服务身份与方法描述.md#7-实施记录)。

- `ServiceIdentity` 使用接口二进制名、分组和版本标识服务。P0 默认分组为 `default`，服务版本为 `1.0.0`。
- `MethodSignature` 根据方法名和按声明顺序排列的擦除参数类型名区分重载。
- `MethodDescriptor` 校验单个接口方法，保留声明接口、擦除类型、原始泛型和变参信息。

当前尚未实现完整方法目录、远程调用或可运行示例。已基于[Java 21反射研究及实验](docs/05-testing/experiments/SVC-REFLECT-01/README.md)明确D1-02目录和声明类型设计，[实施任务](docs/04-development/tasks/D1-02-可信方法目录与声明类型.md)待授权；V2仍待验证。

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

构建成功时，父工程和三个子模块均显示 `SUCCESS`。在 `span-rpc-core/target/surefire-reports/` 下可查看模型测试和构建冒烟测试的结果。仅 Nacos 适配和示例模块尚无生产类，构建时会出现空 JAR 警告。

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
