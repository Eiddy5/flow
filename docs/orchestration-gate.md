# Flow 全流程编排门禁与压测规范

## 定位与有效能力边界

本规范定义 Flow 框架在**代码变更回归放行**与**高并发压测验收**两类场景下统一遵循的分层门禁、状态机不变式、场景映射、崩溃注入与压测红线。

- **上游业务真源**：全量 155 条业务场景与验收判定以 [01-scenarios.md](01-scenarios.md) 为唯一真源，本规范不重复抄写逐条业务描述。
- **架构实现基线**：以 [02-design.md](02-design.md) 与 [ADR 0145](adr/0145-converge-flow-to-stateless-cas-and-paas-runtime.md) 为准——4 张核心表（`flows`/`executions`/`task_outputs`/`triggers`）、PG `xmin::text` 纯 CAS 无锁推进、`paas-pulsar`（同步 ACK）+ Temporal 双通道、零污染 `FlowValidationService`、日志走宿主 slf4j、默认 `NoopStorage`。
- **真实驱动原则**：端到端门禁必须通过公开入口（`FlowService`/`ExecutionService`/`FlowWebhookService`）驱动真实 PostgreSQL 与真实推进通道，禁止 Mock 状态机或绕过公开接口篡改状态。

---

## 四级分层门禁体系

| 层级 | 触发时机 | 耗时目标 | 覆盖范围 | 放行条件 |
| --- | --- | --- | --- | --- |
| **G0 构建与隔离门禁** | 每次本地提交 / PR | ≤ 1 min | 编译、`:jar`、`:verifyRuntimeIsolation`（禁 `hibernate-validator`/`org.redisson`）、`gen` 元数据校验、`ValidatorIsolationTest`、配置 Schema 导出 | 0 错误、0 依赖/校验器隔离违规 |
| **G1 核心编排快检（P0）** | 每次 PR / 业务修改后 | ≤ 3 min | 核心端到端编排（控制流、并行默认 `CONTINUE` 与显式中断、多 `Pause` 定向恢复、全阶段中途 `kill`、子流程、循环、并发限流、多企业隔离、状态轨迹校验） | 100% 通过，0 残留实例 |
| **G2 全量编排回归（全 155 条）** | 合入主干 / 发版前 / 核心重构 | ≤ 15 min | [01-scenarios.md](01-scenarios.md) 全部 155 条 `<ID>`（含 C1~C9 故障注入重启续跑 + 全模块单元测试） | 100% 通过，0 已知回归 |
| **G3 压测与稳态门禁（Perf）** | 状态机/SQL/索引/通道改动、发版前 | 10~30 min（浸泡 30~120 min） | 真实 PG + Pulsar + Temporal 环境下 `P-01`~`P-06` 六类高并发与竞态压测 + 指标基线对比 | 全部红线达标且无明显劣化 |

---

## 全生命周期状态不变式（每条场景必检）

1. **终态树一致**：Execution 进入任一终态时，其名下全部 `TaskRun`（含全部嵌套容器与叶子节点）必须全部终态，且 `endDate` 与非负耗时非空；严禁主流程已终态但子步骤仍滞留 `CREATED`/`RUNNING`/`PAUSED`/`RETRYING`/`KILLING`。
2. **状态轨迹合法**：`State.histories` 时间戳单调非递减；正常完成经 `CREATED → RUNNING → SUCCESS/WARNING`；暂停恢复经 `PAUSED → RESTARTED → RUNNING`；失败原位重启经 `FAILED → RESTARTED → RUNNING`；主动终止经 `KILLING → KILLED`（未启动/排队可直达 `KILLED`）。
3. **终态不可变**：进入终态后，迟到的 `TASK_RESULT`、`SUBFLOW_ENDED`、`LOOP_ENDED` 或 `DELAY_FIRED` 绝不覆写终态、终态时间或产生新 `TaskRun`/`Attempt`。
4. **身份与企业准确**：`tenant_id` 与宿主 `Session.getCompanyId()` 一致，人工恢复的 `resumed.by` 与提交操作者一致，跨企业零串扰。
5. **资源零残留**：场景收敛结束后无活跃运行实例、无残留 `QUEUED` 实例、无待恢复 `PAUSED` 步骤、无孤儿运行子流程或循环子实例，且 `executions` 中 `pending_actions <> '{}'` 行数 = 0。

---

## 压测门禁规范（G3）

### 1. 六类必测负载模型（真实 PG + Pulsar + Temporal）

| 编号 | 压测模型 | 编排拓扑与操作特征 | 推荐基准档位 | 核心验证目标 |
| --- | --- | --- | --- | --- |
| `P-01` | **高频短流程吞吐** | 3~5 步 `Sequential` + 变量/输出传递 | 持续 5 min，阶梯注入 50 → 100 → 200 exec/min | Pulsar `flow_advance`/`flow_task` 吞吐、纯 CAS 短路径与索引命中 |
| `P-02` | **大扇出并行汇聚** | `Parallel` 扇出 10~30 分支 + 汇聚步 | 20~50 实例同时到达汇聚点 | `xmin::text` CAS 冲突重试率、`fillfactor=75` HOT Update、汇聚无丢信号 |
| `P-03` | **状态机高并发竞态** | 并行 3~5 个 `Pause`，多线程同时定向 `Resume` + 重复 `Resume` + 随机 `Kill`/`Pause` 竞态 | 并发 50~100 实例，同实例毫秒级并发操作 | 单一合法终态收敛（`SUCCESS` 或 `KILLED`）、同步拒绝准确、0 死锁、0 双终态、0 卡死 |
| `P-04` | **深层循环与嵌套子流程** | `Loop` 50~100 轮（含 `breakWhen`）或 3 层 `Subflow` 嵌套 | 10~30 并发实例 | `task_outputs` 按引用精准读、大状态树序列化耗时与 GC 稳定性 |
| `P-05` | **多企业混跑 + 限流 + 中途终止** | 10 个企业混跑 `P-01`~`P-03` + 流程级并发限流（`QUEUE`/`CANCEL`/`FAIL`）+ 10% 中途 `Kill` 与 `Exit` | 持续 10 min | 跨企业零串扰、排队按序出队无饥饿、级联终止完整 |
| `P-06` | **稳态浸泡（Soak）与强杀恢复** | 混合流量（正常 + `Pause` + `Retry`/`Fail` + `Kill`/`Exit`）穿插 C1~C9 故障注入重启 | 持续 30~120 min | 连接池、JVM 老年代、线程数、Pulsar 堆积、Temporal 延迟与 `pending_actions` 零滞留 |

### 2. 压测放行红线（全部满足方可通过）

1. **正确性与收敛红线（一票否决）**：
   - 预期成功终态率 **= 100%**；预期终止/取消（含级联子流程与循环）收敛率 **= 100%**；
   - 排空期（默认 60s）结束后，残留活跃/排队实例数 **= 0**，`executions` 中 `pending_actions <> '{}'` 行数 **= 0**，DLQ 死信数 **= 0**；
   - 状态轨迹与终态树一致性校验通过率 **= 100%**。
2. **时延与吞吐红线**：
   - 首任务调度延迟（`flow.dispatch.lag`）：P95 **≤ 150ms**，P99 **≤ 500ms**；
   - 任务间流转延迟（`flow.step.lag`）：P95 **≤ 80ms**，P99 **≤ 300ms**；
   - 无锁 CAS 写耗时（`flow.advance.cas.duration`）：P95 **≤ 15ms**；相对上一稳定版本吞吐下降 **≤ 10%**、P95 劣化 **≤ 15%**。
3. **数据库与中间件红线**：
   - PostgreSQL 死锁数（`pg_stat_database.deadlocks` 增量）**= 0**；HikariCP 连接超时 **= 0**；无持续超 10s 的 `idle in transaction` 会话；
   - 排空期后 Pulsar 未消费积压 **= 0**，Temporal 无孤儿挂起 Timer。
4. **JVM 资源红线（`P-06` 必查）**：Full GC 后老年代内存无持续单调上升趋势，活跃线程收敛，无 `OutOfMemoryError`。

---

## 执行、诊断与代码落点约定

- **测试代码落点**：`core/src/test/java/org/flow/core/runners/gate/`（JUnit 5 分层标签：`@Tag("gate-p0")`、`@Tag("gate-p1")`、`@Tag("perf-gate")`；日常 `./gradlew test` 排除 `perf-gate`）。
- **环境隔离与禁止固定 `sleep`**：每个门禁测试类在独立随机 PG Schema（与独立 Pulsar Topic/Temporal 前缀）上运行并清理；异步收敛统一用轮询断言 + 明确超时上限，禁止固定 `Thread.sleep` 掩盖竞态。
- **失败自动诊断快照**：超时或断言失败时自动输出失败 `executionId`、完整 `state.histories`、全部 `TaskRun` 树、`pending_actions` 快照及 PG `pg_stat_activity` 阻塞摘要。
- **统一验证入口**：[scripts/verify-flow.sh](../scripts/verify-flow.sh)（默认 G0 + G1；`--full-regression` 为 G0 + G2；`--perf-gate` 为 G3）。
