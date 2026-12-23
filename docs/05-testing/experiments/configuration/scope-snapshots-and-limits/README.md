# 配置作用域、不可变快照与资源限额实验

**D1-04 C1～C4 · 2026-12-23 · Java21.0.10 / Maven3.9.14 / Jackson Core 2.21.10**。输入 [cb533f4](https://github.com/fcj0633/span-rpc/commit/cb533f4e80598fe87694554c0d97465bac5ffdba)，关联 [04 配置管理设计](../../../../03-design/04-配置管理设计.md) 和 [D1-04 实施任务](../../../../04-development/tasks/D1-04-基础配置及校验.md)。候选局部实验，验证原生配置模型设计中的疑问，不作为生产配置实现。

## 文件及执行

| 文件 | 职责 |
|---|---|
| ConfigProbe.java | C1 作用域与缺省、C2 快照、C3 地址、C4 实际 codec 及资源算术 |
| run.ps1 | 从自身位置定位仓库，复用已有 Jackson 类型适配实验的 classpath，编译实际 core 源及探针，使用 -Xmx64m 执行 |

从仓库根目录（也可从其他工作目录调用脚本）：

```powershell
& docs/05-testing/experiments/configuration/scope-snapshots-and-limits/run.ps1
```

编译产物进入 Git 忽略的 target，无新增生产依赖。探针内部的 Client/Server、Overrides/Policy、Endpoint 及注册地址候选是隔离试验类型。使用现有 MethodCatalog、PlanPreparer、ServiceDefinition、Codec、Operation、BoundedSink 及 D1-03 的实际模型。没有使用网络、注册中心或线程池资源初始化。C2 线程只验证固定配置的并行读取。

## 实验结果

| 分组 | 操作及预期 | 实际结果 |
|---|---|---|
| C1 作用域/覆盖 | 创建独立角色 Direct/Nacos，逐项覆盖 timeout/LB；验证非法低层、0/负超时、物理建连独立、缺失或混用 registry、直连固定地址/通配、Nacos 显式对外地址、Direct显式LB拒绝候选；演示 Boolean.false/Integer零的 presence | 合法引用独立生效，错误组合在本地构造拒绝；不启动角色和网络；CONFIGURATION 公共异常保留既有分类且没有尝试摘要 |
| C2 防御性复制 | unmodifiableList 原集合变化、List.copyOf 的可变元素反例；不可变地址元素复制后修改原列表、冻结集合修改、null/重复/33条拒绝、四线程1000轮读取；实际 ServiceDefinition 重复身份及目标不匹配 | 视图/浅拷贝反例成立；不可变元素与复制组合有效，4000次读取稳定；暴露集合固定及重复/非法目标拒绝 |
| C3 地址 | JDK直接解析缩略IPv4；严格字面值拒绝非法段、前导零、空白、域名和不支持的 zone/方括号；IPv6等价/mapped，端口边界；注册域名 ASCII 语法、未解析、非法URI/通配/组播拒绝 | JDK接受127.1，候选严格路径拒绝；规范化字节地址相等，合法 registry.invalid 未解析，无网络探测 |
| C4 序列化/组合容量 | 真实 StructureLimits 最小1/2/3/64/32 与默认/深度64，刚超各字段拒绝；真实重载目录的 string echo Plan、使用同一小限额准备和 codec/Operation，64中文成功65拒绝，操作限额不匹配拒绝并检查实际容量；核对全部 ErrorBody 模板长度；计算 int毫秒纳秒及128×2B、long溢出 | 64中文参数向量196 B，65拒绝，限额不匹配拒绝，held=0；已知码/描述最长18/27码元；128×2×16MiB=4294967296 B，int会归零；最大int毫秒转2147483647000000 ns，checked溢出拒绝 |

实际输出：

```text
C1 scope: independent roles, per-field overrides, illegal lower/mixed modes rejected; false/0 preserved
C2 snapshot: view aliases source, shallow copy aliases elements; immutable elements + copy stable in 4000 reads; exposure snapshot/duplicates verified
C3 addresses: JDK accepts abbreviated IPv4; strict literal + canonical byte identity; registry unresolved
C4 limits: real 64-char body=196 bytes, 65 rejected, mismatch rejected, held=0; error code/description max=18/27; 128*2B=4294967296, max int ms=2147483647000000 ns
D1-04 C1-C4 PASS (isolated candidate)
```

根工程 mvn -B -ntp clean verify 实际执行，105项测试全通过（0失败、0错误、0跳过）。

**局限与取舍。** C1/C2 是实际 Java 值模型行为和既有目录/暴露准备局部证据，不具有真实运行实例生命周期或发布门槛；P1 false/0 验证仅为 presence 对照。C3 仅本地语法及数值地址身份规则，IPv6 zone、SDK版本、实际域名/网络可达及注册地址映射另由 V1/V3。C4 使用生产局部转换器及明确测试 B，16 MiB、128槽仅为算术对照，非实例默认、实际内存测量或协议最大值验收。生产 CFG-A01～07、G1～G3、完整 ACC/PERF 尚未执行；不重跑历史 JMH。

2026-12-23 D1-04 生产实施后复验 C1～C4，全部通过。真实生产配置类型的作用域、覆盖、快照、地址及限额另由 [CFG-A01～07](../../../../04-development/tasks/D1-04-基础配置及校验.md#5-实施与验收记录) 的14项新增 JUnit 验证。原候选探针作为研究基线，运行角色与真实容量后续按对应门槛。
