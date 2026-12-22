# 错误模型、受控错误体及执行证据实验

**D1-03 E1～E3 · 2026-12-23 · Java 21.0.10 / Maven 3.9.14 / Jackson Core 2.21.10**。输入 [aef2227](https://github.com/fcj0633/span-rpc/commit/aef22272190ba6f721881171a823f0e63758a327)；关联 [03 异常与执行证据模型](../../../../03-design/03-异常与执行证据模型.md)、[D1-03 实施任务](../../../../04-development/tasks/D1-03-错误语义与执行证据.md)。目的为候选局部设计验证，实验独立于生产模型。

## 文件及执行

| 文件 | 作用 |
|---|---|
| ErrorModelProbe.java | E1 固定错误体及现有载体、E2 实际 JDK 业务调用/代理/中断、E3 证据组合及开始窗口反例 |
| run.ps1 | 从脚本位置定位工程，复用既有 Jackson 类型适配实验的 Maven classpath，编译当前 core 源码和实验类，使用 64 MiB JVM 执行 |

从任意工作目录调用脚本（仓库根目录示例）：

```powershell
& docs/05-testing/experiments/invocation/error-model-and-execution-evidence/run.ps1
```

不增加生产依赖；构建输出位于 target，脚本有失败时非零退出。本实验的 Jackson 工厂取用 D2-SER-03 主要配置（严格 Reader、非复用 recycler、关闭字段名驻留/规范化、自动关闭底层与 flush 透传），以实际 BoundedInput/BoundedSink/Operation 验证候选两槽。错误解析辅助函数是实验专用，生产适配器需在 D2-SER-04 中复用统一安全异常归一与借用流关闭合同。

## 实验计划和实际结果

| 分组 | 操作及预期 | 实际 |
|---|---|---|
| E1 正常与安全错误体 | 读全部11个候选远端码，描述伪造繁忙、含模拟敏感标志/换行；未知标识及本地 TIMEOUT 码。按固定码映射，描述无语义 | 通过，已知、未知及执行证据分别正确，输出结果未包含模拟标记 |
| E1 非法结构与限额 | 错根、缺/多槽、非字符串、尾随根、非法码、错误编码/BOM、64/65标识、256/257描述、D/E/N/C恰好/少一、B恰好/少一 | 通过，合法边界恢复，非法或超限拒绝 |
| E1 字节与载体 | 64 ASCII 码+256 中文字面；全部码元使用 JSON unicode 转义；固定 BUSINESS 模板写出，恰好 B 与少1；实际 capacity 拒绝 | 839 B、1927 B、37 B；少1失败，已有容量归还至0；RESOURCE 拒绝不会执行业务写回调 |
| E2 实际反射 | 同一个可信接口 Method.invoke，目标抛 runtime、checked、同名 BusyException（其 getMessage 抛 Error）、AssertionError、业务 InterruptedException、嵌套 RpcFailure、直接 Throwable 子类；直接参数类型失配。区分目标异常与入口校验 | 7次真实业务进入，直接失配未增加；普通目标异常生成安全本地异常且无原始 cause，Error 保持原对象传播 |
| E2 公共 API 形态 | JDK Proxy 无 throws 接口接收 checked InterruptedException 与 unchecked RpcFailure；真实 Future.get 等待中断 | checked 发生 UndeclaredThrowableException 包装，unchecked 保持；Future.get 抛中断后线程位被清除，显式恢复后为 true |
| E3 证据与摘要 | 穷举三种证据的三个尝试组合，未提交终止后尝试提交、已提交后终止、迟到/未匹配拒绝、可信匹配前/后拒绝 | 27种组合通过；累计两个风险位、计数及迟到不改写符合预期 |
| E3 反例 | 单工作线程取得许可后用 latch 停在真实 Method.invoke 前，检查实际业务计数，再允许执行 | 许可先确定时真实计数为0，恢复后为1。证明取得许可与进入存在间隙；真实关闭协调继续由G2验证 |

实际输出：

```text
E1 error body: max literals=839 bytes; escaped max=1927 bytes; exact output=37, one-less/capacity rejection release=0
E2 reflection: target entries=7, direct mismatch=0 additional; checked proxy wraps, unchecked passes; Future.get clears interrupt
E3 summary: 27 three-attempt combinations; late/unmatched feedback unchanged; permission/entry gap reproduced
D1-03 E1-E3 PASS (isolated candidate)
```

结论：保留两槽及固定远端映射、外部描述忽略，复用现有单次预算；统一 unchecked 公共错误、真实边界区分用户异常，与三值独立证据及两位摘要。首轮编译因 Jackson Factory Feature.disable 的重载使用错误失败，修正后复验通过。E3 的 Attempt 为顺序纯值模型，屏障为真实线程上的反例，不证明实际调用/发送/超时线性化；未运行 Netty、Nacos、外部 RPC 库、真实 D2-SER-04 错误适配器或 JMH。现有主工程回归 `mvn -B -ntp clean verify` 已实际执行成功，91项测试通过（0失败、0错误、0跳过），作为现有生产基线回归。后续 ERR-A01～06 生产测试和 ACC 系统验收另行执行。

2026-12-23 D1-03 生产实施后按相同脚本复验 E1～E3，输出及判据均通过。生产模型的固定表、值检查、摘要、反射与异常安全性另由 [ERR-A01～06](../../../../04-development/tasks/D1-03-错误语义与执行证据.md#5-实施与验收记录) 的实际 JUnit 测试验证；独立实验的顺序模型和许可窗口反例继续作为 G1/G2 输入。
