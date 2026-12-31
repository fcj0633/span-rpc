# SpanRPC 详细设计导读

当前基线为 1.10（Java 21 / CR-072）。D0-01 已通过工程验收，D1-01 已完成三个独立模型的实现和测试，D1-02 已通过可信目录、声明类型和提供者绑定的局部验收。V2 已有局部证据，V1、V3～V5 未执行。需求及概要设计保持有效。

## 如何使用本目录

需求规定必须实现的行为，概要设计规定职责和协作，详细设计规定实际实现机制，开发任务规定本次交付范围，测试报告记录实际结果。详细设计以人能读懂、Agent能实现为目标，不重复抄写需求，不用类名清单代替机制解释。

先阅读[00-详细设计计划](00-详细设计计划.md)，再按当前任务读取对应模块设计（形成后才链接）。设计状态以具体文档的适用范围、证据和未决事项为准；不因文件存在即视为合同就绪。

| 入口 | 作用 | 当前状态 |
|---|---|---|
| [00-详细设计计划](00-详细设计计划.md) | 设计组织、内容标准、文档地图、依赖和编码准入 | 完成 |
| [01-工程结构与开发规范.md](01-工程结构与开发规范.md) | Java 21/Maven工程、依赖、构建与测试约束 | DESIGN-D0 设计完成，[D0-01 构建验收通过](../04-development/tasks/D0-01-工程初始化.md#7-实施记录) |
| [02-服务身份与方法模型.md](02-服务身份与方法模型.md) | 逻辑服务身份、声明签名、可信目录、桥接归一、泛型绑定及提供者准备 | [D1-01](../04-development/tasks/D1-01-服务身份与方法描述.md#7-实施记录) 和 [D1-02](../04-development/tasks/D1-02-可信方法目录与声明类型.md#4-实施记录) 局部验收通过，[研究证据](../05-testing/experiments/service-model/method-catalog-reflection/README.md)，V2 局部实测 |
| [03-异常与执行证据模型](03-异常与执行证据模型.md) | 固定错误分类、受控两槽错误体、异常映射、三值执行证据及有界摘要 | D1-03 已获确认并通过 [ERR-A01～06 局部验收](../04-development/tasks/D1-03-错误语义与执行证据.md#5-实施与验收记录)，E1～E3 复验通过；实际错误体编码与终态协调待后续任务 |
| [04-配置管理设计](04-配置管理设计.md) | 强类型角色配置、作用域、显式逐项覆盖、不可变快照、地址与已证结构/资源限额 | D1-04 已获确认，[CFG-A01～07 局部生产验收](../04-development/tasks/D1-04-基础配置及校验.md#5-实施与验收记录)通过，真实运行配置增量按对应门槛 |
| [05-时间与生命周期基础设计](05-时间与生命周期基础设计.md) | 单调期限、停止适配、六状态、启停身份与固定结果、回滚及真实资源责任 | D1-05 已确认并实现，[局部验收 TL-A01～08](../04-development/tasks/D1-05-时间预算与生命周期基础.md#5-实施与验收记录) |
| [06-RPC协议与序列化设计](06-RPC协议与序列化设计.md) | 可信类型、流式 JSON、消息体、失败与资源保护 | [D1-V2 局部实验](../05-testing/experiments/serialization/json-type-contract-and-limits/README.md)已执行，总体路线已确认，帧及交接未定稿 |
| [06A-序列化总体技术路线评审](06A-序列化总体技术路线评审.md) | TypeShape 与转换计划、Core 和 Databind 对照、P0 职责及简化 | [对照实验](../05-testing/experiments/serialization/json-type-contract-and-limits/路线评审对照.md)完成，总体路线已确认 |
| [06B-普通DTO与属性绑定设计](06B-普通DTO与属性绑定设计.md) | Bean 支持边界、属性解析、泛型及对象绑定 | [V2-02 隔离实验](../05-testing/experiments/serialization/dto-property-binding/README.md)H/R 及 T 新元数据路径局部通过，06H 已确认，D2-SER-01 属性准备及 [D2-SER-03](../04-development/tasks/D2-SER-序列化实施任务组.md#41-实施与验收记录) DTO 绑定局部验收通过 |
| [06C-序列化格式与对象映射专项评审](06C-序列化格式与对象映射专项评审.md) | 放开默认格式前提，比较 Jackson JSON、CBOR、Kryo | [V2-FORMAT 局部实验及 JMH](../05-testing/experiments/serialization/format-and-mapping-comparison/README.md)完成，推荐意见待复核 |
| [06D-基础类型与容器绑定设计](06D-基础类型与容器绑定设计.md) | 标量、数组、集合、数值语义、共同合同及 JSON 表示 | [S/A/K 专题](../05-testing/experiments/serialization/json-type-contract-and-limits/README.md#5-sak-基础值数组与容器合同)局部通过，06H 合同已确认，D2-SER-03 真实类型矩阵局部验收通过 |
| [06E-UTF8输入与字节数组表示专项设计](06E-UTF8输入与字节数组表示专项设计.md) | 严格 UTF-8 路径、Base64、资源预算及性能测量 | [专项实验](../05-testing/experiments/serialization/utf8-and-byte-array-representation/README.md)与 30 组 JMH 已完成，06H 合同已确认，D2-SER-03 严格 Reader 与 Base64 局部验收通过 |
| [06F-方法级多视图与计划准备设计](06F-方法级多视图与计划准备设计.md) | 逐槽声明合并、协变投影、桥接入口、混合接口与准备事务 | [V2-03 M1～M12 实验](../05-testing/experiments/serialization/method-plan-resolution/README.md)局部通过，[D2-SER-01](../04-development/tasks/D2-SER-序列化实施任务组.md#21-实施与验收记录) 生产准备机制已验收 |
| [06G-序列化资源保护与替换机制设计](06G-序列化资源保护与替换机制设计.md) | 统一预算、组合限额、缓冲增长及所有权、异常停止、BodyCodec 共同合同 | [V2-04 R1～R5](../05-testing/experiments/serialization/resource-budgets-and-codec-replacement/README.md)局部验证，[D2-SER-02](../04-development/tasks/D2-SER-序列化实施任务组.md#31-实施与验收记录) 单次预算和受限载体验收通过，[§6.3 分项包络](06G-序列化资源保护与替换机制设计.md#63-d2-ser-03-固定生产路径的分项包络与证据)已由03补证，实例容量及传输合同仍待证 |
| [06H-序列化实施合同与准入评审](06H-序列化实施合同与准入评审.md) | **序列化总体实施评审入口**，统一类型表、接口、资源机制、剩余验证及审批 | V2-05 推荐已获确认，[D1-02A目录补强](../04-development/tasks/D1-02A-可信方法目录有界准备补强.md)局部验收通过，[D2-SER-01～04](../04-development/tasks/D2-SER-序列化实施任务组.md#51-实施与验收记录)局部验收通过，05 待真实协议及共享合同 |
| [06I-RPC帧与路由协议设计](06I-RPC帧与路由协议设计.md) | 固定24 B头、独立请求路由、长度/分支及错误边界 | D2-NET-01 本地实现并验收，真实角色处置待集成 |
| [07-Netty网络通信设计](07-Netty网络通信设计.md) | Netty 版本、组帧、ByteBuf、真实发送接管与有限资源 | [13项隔离实验](../05-testing/experiments/transport/netty-framing-and-ownership/README.md)通过，NET-02 局部生产验收，G1/G3共享合同仍待证；[D2-NET 任务组](../04-development/tasks/D2-NET-网络与协议实施任务组.md)按各自门槛推进 |
| [07A G1/G3 共享合同收敛与准入评审](07A-G1-G3共享合同收敛与准入评审.md) | 控制进展、角色资源和 D2-SER-05 适用合同 | 候选专项评审，生产准入待证 |
| [10 服务端分派与执行设计](10-服务端分派与执行设计.md) | 多服务路由、可信方法执行和响应分类 | [DEMO-02](../04-development/tasks/DEMO-02-通用服务端方法分派.md) 同步分派，生产接纳及关闭协调仍待验证 |
| [08 调用协调设计](08-调用协调设计.md) | 有界在途、共享建连、响应匹配和清理 | [DEMO-05](../04-development/tasks/DEMO-05-同连接并发与响应匹配.md) |
| [09 连接管理设计](09-连接管理设计.md) | 按需建连、顺序复用、编号匹配和释放 | [DEMO-04](../04-development/tasks/DEMO-04-直连顺序复用.md) |
| [11 动态代理与原生 API 设计](11-动态代理与原生API设计.md) | 类型化引用、可信方法映射、同步直连 | [DEMO-03](../04-development/tasks/DEMO-03-通用客户端动态代理.md) |
| 12～13 核心模块设计 | 发现、选择 | 按合同与证据逐步形成 |
| [14 直连角色生命周期设计](14-直连角色生命周期设计.md) | 启动与回滚、关闭门闩、有界清理和残余责任 | [DEMO-06](../04-development/tasks/DEMO-06-直连启动与有界关闭.md) |
| [15 Nacos 注册发现最小接入](15-Nacos直连扩展设计.md) | 完整服务身份、注册与关闭注销、按调用发现 | [DEMO-07](../04-development/tasks/DEMO-07-Nacos注册发现与真实调用.md) |
| 15 P1扩展设计 | P1异步、重试、治理及扩展集成 | P0稳定后分批 |

后续文档按实际设计内容建立，不提前创建空文件。跨模块资源与关闭合同（14）须在相关D1.5/D2~D4工作时先形成必要章节，而不是按数字排在最后。

## 关联入口

- [需求导读](../01-requirements/README.md)
- [概要设计导读](../02-architecture/README.md)
- [共享合同与验证门槛](../02-architecture/08-跨模块关键合同与验证门槛.md)
- [开发路线](../04-development/README.md)
- [首批实施计划](../04-development/01-首批开发实施计划.md)
- [技术决策](../06-decisions/技术决策记录.md)

本目录不改变正式规则或风险准入条件。D1-01 校验单个方法，D1-02 建立有效目录。服务身份与方法模型 §7.5 已按继承桥接反例补充声明接口上下文规则。序列化推荐合同以06H为统一评审入口，06及06A～G用于原理、证据及专项算法。V2剩余验证见[任务 §17](../04-development/tasks/D1-V2-序列化验证.md#17-v2-05-综合复核与开发准入)与06H §9～10。
