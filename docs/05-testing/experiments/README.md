# 技术实验总览

按模块和具体技术问题查找实验。实验编号关联研究计划、开发任务及风险验证，具体结果以对应实验 README 为准。当前收录十三组实验。

| 模块 | 实验入口 | 原有编号 | 研究目的 | 状态 |
|---|---|---|---|---|
| 服务方法模型 | [服务方法目录反射](service-model/method-catalog-reflection/README.md) | SVC-REFLECT-01 | Java 接口方法、继承、桥接、泛型及访问行为 | 已取得实验结果 |
| 序列化 | [Jackson 类型适配](serialization/jackson-type-adaptation/README.md) | V2-01 | TypeShape 与 Jackson JavaType 的适配 | 5 项测试已补跑通过 |
| 序列化 | [JSON 类型合同与资源限制](serialization/json-type-contract-and-limits/README.md) | D1-V2（A/B/C，S/A/K 专题） | 类型规则、对象绑定对照及过程保护 | 基础值、数组及容器专题局部通过 |
| 序列化 | [普通 DTO 属性解析与绑定](serialization/dto-property-binding/README.md) | V2-02（P/G/B/C/T/H/R） | 属性发现、泛型继承、有限类型闭包和嵌套对象恢复 | H/R 及 T 元数据路径局部通过，细则待评审 |
| 序列化 | [格式与对象映射对照](serialization/format-and-mapping-comparison/README.md) | V2-FORMAT | JSON、CBOR、Kryo 行为及局部性能比较 | 专项研究完成，细则待评审 |
| 序列化 | [UTF-8 与 byte[] 表示对照](serialization/utf8-and-byte-array-representation/README.md) | V2-02 表示专项 | 严格输入、数字数组与 Base64、边界及局部性能 | 30 组测量完成，细则待评审 |
| 序列化 | [方法级多视图与 MethodPlan 准备](serialization/method-plan-resolution/README.md) | V2-03（M1～M12） | 泛型合并、返回投影、桥接、混合方法与共享 BeanIndex | 局部通过，兼容范围及失败时点待评审 |
| 序列化 | [过程资源保护与序列化替换](serialization/resource-budgets-and-codec-replacement/README.md) | V2-04（R1～R5） | 统一准备计数、组合限额、缓冲容量/交接、替代件、库暂存 | 局部通过，实例真实容量及传输待验证 |
| 生命周期 | [单调截止、停止与资源责任](lifecycle/deadlines-and-resource-ownership/README.md) | D1-05 T1～T4 | 单调时钟、截止与停止、启停状态及物理责任 | 局部探针复验通过，基础生产模型已验收 |
| 配置 | [配置作用域、快照与资源限额](configuration/scope-snapshots-and-limits/README.md) | D1-04 C1～C4 | 模式与覆盖、不可变快照、地址、实际 codec 限额及组合算术 | 局部探针复验通过，D1-04 生产模型局部验收通过 |
| 调用 | [错误模型、受控错误体及执行证据](invocation/error-model-and-execution-evidence/README.md) | D1-03 E1～E3 | 错误体、反射异常来源、中断、执行证据与累计摘要 | 局部探针通过，候选待确认 |
| 序列化 | [共同合同复核边界](serialization/contract-review-boundaries/README.md) | V2-05（Q1～Q7） | ClassLoader、注解依赖、相等、资源类型、预读/诊断与目录泛型膨胀 | 专项研究完成，Q7 目录前置补强已通过局部复验 |
| 网络传输 | [Netty组帧、发送接管及资源归属](transport/netty-framing-and-ownership/README.md) | V3/G1/G3 | 固定帧/路由、TCP组帧、ByteBuf、真实发送与释放 | 隔离组共 52 项通过，含原 V3/G1/G3 的 46 项及 [G2 局部验证](transport/netty-framing-and-ownership/README.md#17-d15-g2-生命周期与实际进入)的 6 项 |

## 推荐阅读顺序

```mermaid
flowchart TD
    A["服务方法目录反射"] --> B["Jackson 类型适配"]
    B --> C["JSON 类型合同与资源限制"]
    C --> D["普通 DTO 属性解析与绑定"]
    C --> E["格式与对象映射对照"]
    D --> H["方法级多视图与准备机制"]
    E --> G["严格 UTF-8 与 byte[] 表示"]
    G --> H
    H --> I["资源保护与替换机制"]
    I --> Q["共同合同边界复核"]
    Q --> F["实施合同与开发准入评审"]
```

理解服务方法的可信声明后，阅读类型适配、JSON 类型规则和 DTO 绑定，再结合格式专题及 UTF-8/byte[] 表示专项，依次了解方法级多视图准备、过程资源保护及编码替换，最后阅读共同合同边界与 [06H 综合评审](../../03-design/06H-序列化实施合同与准入评审.md)。当前剩余验证与开发准入见[D1-V2 §17](../../04-development/tasks/D1-V2-序列化验证.md#17-v2-05-综合复核与开发准入)。

## 实验组织与命名

统一使用 `experiments/<module>/<research-topic>/`。模块和实验主题使用小写英文语义名称，单词之间用连字符。每组实验以中文 README 为阅读入口，说明实验编号、关联任务、研究问题、文件用途、版本、运行命令、预期、实际结果和适用局限。Java 实验类采用 PascalCase，文件名与类名一致。运行脚本使用 `run.ps1` 等常规名称。原始数据以描述内容的文件名归档，构建产物使用被 Git 忽略的 `target/`。正式源码及依赖准入按项目开发约束执行。

现有模块目录为 `service-model`、`serialization`、`invocation`、`configuration`、`lifecycle` 和 `transport`。后续可随技术验证的实际开展建立 `registry-discovery`、`resource-protection` 等模块目录。每个实验的任务和子实验编号继续用于证据索引。

## 目录迁移记录

原五组实验目录已按上表组织。历史任务编号及实验报告中的基线提交继续用于查阅原始记录。以下为原实验编号与当前相对路径。

| 原目录名 | 当前路径 |
|---|---|
| `SVC-REFLECT-01` | `service-model/method-catalog-reflection/` |
| `V2-01` | `serialization/jackson-type-adaptation/` |
| `D1-V2` | `serialization/json-type-contract-and-limits/` |
| `V2-02` | `serialization/dto-property-binding/` |
| `V2-FORMAT` | `serialization/format-and-mapping-comparison/` |

实验入口与正式测试导航见[测试与验证总览](../README.md)。

## 目录迁移验证（2026-12-20）

环境为 Windows 11、Oracle JDK 21.0.10、Maven 3.9.14。对应 D1-02、D1-V2 的原验证依据及 ACC/PERF 范围见各实验说明。本次迁移前后核对文件、复现命令及原有观察判据。

| 验证操作 | 实际结果 |
|---|---|
| 核对原实验目录与迁移后的文件清单 | 31 个原始跟踪文件均在新路径，21 个 Java 源码、数据文件及格式对照 POM 的 Git 内容哈希一致 |
| 核对本次相关 Markdown 本地引用 | 322 处路径及 38 个章节锚点均有效 |
| 服务方法目录反射，逐个编译并运行 README 所列六个入口 | 全部退出码 0，旧匹配算法反例及补充匹配输出复现 |
| JSON 类型合同脚本，从 docs 目录调用 | 原 V2-01 的 5 项 JUnit 测试通过，A1～A5、B1、C1～C3 达到原观察判据 |
| 普通 DTO 脚本，从 docs 目录调用 | P/G/B/C/T 组与 javap 输出符合原判据，C/T 各 400 对并发输入通过 |
| 类型适配的独立 ReflectionProbe | 退出码 0，复现不同 owner 的碰撞反例 |
| 路线评审对照的 JShell 文档命令 | 退出码 0，原 getter 次数、token 限额、嵌套构造数及尾随结果复现 |
| 格式与对象映射脚本，从 docs 目录调用 | 原功能检查通过，JMH 的 encode、decode、read 三个基准均可发现 |
| 根工程 mvn -B -ntp clean verify | 32 项测试通过，两个原有空 JAR 警告 |

本次复跑用于验证目录迁移。历史 JMH 数据已完整保留，完整 JMH 测量、真实 RPC 及正式 ACC/PERF 验收留到相应阶段。
