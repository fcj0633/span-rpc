# SpanRPC 文档总览

[D0-01 工程初始化](04-development/tasks/D0-01-工程初始化.md#7-实施记录)和 [D1-01 服务身份与方法描述](04-development/tasks/D1-01-服务身份与方法描述.md#7-实施记录)已完成。core 已具备服务身份、方法签名和单方法声明描述，[D1-02](04-development/tasks/D1-02-可信方法目录与声明类型.md) 已建立本地可信目录。优先阅读 [需求文档导读](01-requirements/README.md)，结合 [核心使用场景与流程](01-requirements/核心使用场景与流程.md) 理解框架的使用方式，再通过 [功能需求总览与索引](01-requirements/功能需求规格说明.md) 查找分模块需求。

| 目录 | 职责 | 当前状态 |
|---|---|---|
| [01-requirements](01-requirements/README.md) | 项目定位、功能/非功能规格及验收 | 基线 1.10（Java 21）；A~G 批逐项审查及阶段四23个场景走查、9项修正复核完成，阶段五及最终复审完成；有条件通过 |
| [02-architecture](02-architecture/README.md) | 系统概要设计、模块职责依赖、核心流程 | H3~H7推荐方案已形成；H8最终复核完成，DEV-PLAN-01已完成 |
| [03-design](03-design/README.md) | 模块详细设计、设计依赖及准入 | 工程、服务模型与本地目录已通过局部验收，[序列化总体路线](03-design/06A-序列化总体技术路线评审.md)已确认，[普通 DTO](03-design/06B-普通DTO与属性绑定设计.md)待评审 |
| [04-development](04-development/README.md) | 开发路线、任务及准入 | D0-01、D1-01、[D1-02](04-development/tasks/D1-02-可信方法目录与声明类型.md#4-实施记录)已完成 |
| [05-testing](05-testing/experiments/SVC-REFLECT-01/README.md) | 实际技术验证及后续测试报告 | SVC-REFLECT-01 Java21反射实验完成；[D1-V2](05-testing/experiments/D1-V2/README.md)及 [V2-02 普通 DTO](05-testing/experiments/V2-02/README.md)局部实验已执行 |
| [06-decisions](06-decisions/技术决策记录.md) | 重要技术及需求决策 | D01–D18 及 CR-001~072 已记录，OPEN-01~14 剩余细节待确定 |
| 07-guides | 快速开始、配置、扩展指南 | 随可用版本补充 |

尚未开始的目录在产生实际文档时建立，Git 不跟踪空目录。不创建空白设计或假测试报告。

## 维护规则

需求规定目标和行为；概要设计规定系统职责；详细设计规定实现方案；开发任务明确本次范围；测试报告记录实际结果；决策说明为何选择某方案。采用 Git 管理历史。同一事实只在权威文档定义，其他文档通过路径和编号引用。重大需求变更须负责人确认，并更新关联设计、任务与测试。

当前详细设计进度以[详细设计导读](03-design/README.md)为准，概要设计依据[概要设计导读](02-architecture/README.md)，需求准入依据最终需求审查报告。V1～V5 按阶段渐进验证，V2 的实测范围及剩余项见[任务记录](04-development/tasks/D1-V2-序列化验证.md#5-实施记录与剩余门槛)。
