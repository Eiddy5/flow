# Flow 全流程编排场景门禁规范

## 适用范围与定位

本规范定义 Flow 引擎在**业务代码修改回归验证**与**性能压测放行**两类场景下统一遵循的编排门禁标准、状态机校验规则、场景覆盖矩阵、压测红线与工程落点要求。

- **与 UC 体系的边界**：[`../uc/`](../uc/README.md) 与 [`uc-testing.md`](uc-testing.md) 面向已确认用户需求的验收；本规范面向代码变更回归与高并发压测的强制放行红线。门禁场景在矩阵中标注对应 UC 编号以复用业务场景定义，避免维护两套重复需求描述。
- **有效能力边界**：门禁覆盖当前原生引擎的有效能力（`FlowEngine`、PostgreSQL 持久化、JDBC Dispatch/Broadcast 队列、基于 `companyId` 的多租户隔离、公开入口 `FlowService`/`ExecutionService`/`PluginService`）。默认在 `NoopStorage` 下运行；涉及文件输入输出或大结果溢写的场景必须显式标注宿主 `StorageInterface` 前置条件。
- **真实驱动原则**：所有编排门禁必须通过宿主公开服务入口驱动真实 `FlowEngine` 与真实 PostgreSQL，禁止 Mock 执行器/状态机，禁止绕过公开接口直接写库或通过反射篡改状态。

---

## 四级分层门禁体系

按触发时机、耗时预算与风险覆盖度，门禁分为四个层级：

| 层级 | 触发时机 | 耗时目标 | 覆盖范围 | 放行条件 |
| --- | --- | --- | --- | --- |
| **G0 构建与隔离门禁** | 每次本地提交 / PR | ≤ 1 min | 编译、`:jar`、`:verifyRuntimeIsolation`、DDL/生成元数据校验、配置 Schema 导出 | 零错误、零运行隔离违规 |
| **G1 核心编排快检（P0）** | 每次 PR / 业务代码修改后 | ≤ 3 min | P0 核心端到端编排场景（控制流、Pause 收敛、中途取消/杀死、子流程、重试、多租户、状态轨迹校验） | 100% 通过，零残留实例 |
| **G2 全量编排回归（P0+P1）** | 合入主干 / 发版前 / 引擎核心改动 | ≤ 15 min | 全部 P0+P1 编排与控制场景 + 全模块单元测试 + 重启与崩溃恢复 | 100% 通过，零已知回归 |
| **G3 压测与稳态门禁（Perf）** | 引擎/队列/SQL/线程池改动、发版前、夜间定时 | 10~30 min（浸泡 30~120 min） | 6 类高并发与竞争压测模型 + 混合取消/杀死流量 + 指标基线对比 | 全部红线达标且无明显劣化 |

---

## 全生命周期状态校验规则

所有回归与压测门禁场景除断言业务输出外，必须对 **Execution 级**与 **TaskRun 级**执行以下四项强制状态校验（状态枚举以 `org.flow.core.models.flows.State.Type` 为准）。

### 1. 状态迁移轨迹校验（`State.histories`）

必须校验关键对象 `histories` 的状态顺序合法，且时间戳满足单调非递减（`h[i].date <= h[i+1].date`）：

| 场景类别 | Execution 预期核心轨迹 | 禁止出现的异常跃迁 |
| --- | --- | --- |
| **正常完成** | `CREATED → RUNNING → SUCCESS`（允许失败降级为 `WARNING`） | 无 `RUNNING` 直接 `SUCCESS`；轨迹中出现 `FAILED`/`KILLING`/`KILLED` |
| **Pause 恢复** | `CREATED → RUNNING → PAUSED → RESTARTED → RUNNING → SUCCESS` | 跳过 `RESTARTED` 或长期停留在 `RESTARTED` |
| **失败后重启（`restart`）** | `CREATED → RUNNING → FAILED → RESTARTED → RUNNING → SUCCESS` | 对 `PAUSED` / `SUCCESS` / `KILLED` 执行 `restart` 成功 |
| **用户主动杀死（`kill`）** | `CREATED → RUNNING(/PAUSED/RETRYING) → KILLING → KILLED`（未启动或排队中可直达 `KILLED`） | 停留在 `KILLING` 不收敛；`KILLED` 后回退为 `RUNNING` 或 `SUCCESS` |
| **业务/并发取消** | `CREATED → RUNNING(/QUEUED) → CANCELLED` | 取消后仍有新下游 `TaskRun` 被创建 |
| **步骤重试** | TaskRun：`CREATED → RUNNING → RETRYING → RETRIED`（前序）→ 末次 `SUCCESS`/`FAILED` | 重试历史记录与 `attempts` 数量不一致 |

### 2. 父子状态树一致性校验

- **终态收敛一致**：当 Execution 处于终态（`isTerminated() == true`）时，其名下全部 `TaskRun`（含 `Sequential`/`Parallel`/`If`/`Switch`/`Loop`/`Dag` 等容器节点及所有叶子节点）必须全部处于终态；严禁主流程已终态但子 `TaskRun` 仍残留 `CREATED`/`RUNNING`/`PAUSED`/`KILLING`。
- **中间态一致**：在 `PAUSED`、`RETRYING`、`QUEUED`、`KILLING` 等可观察中间态，Execution 当前状态与触发该状态的 TaskRun 状态一致；非终态且非暂停时 `endDate` 为空，终态时 `endDate` 与 `duration` 非空且非负。

### 3. 终态不可变性校验（防回写与幽灵任务）

Execution 进入任一终态（`SUCCESS`/`WARNING`/`FAILED`/`KILLED`/`CANCELLED`）后，即使存在延迟到达的 Worker 结果、定时唤醒或重复控制命令：
- Execution 的终态与终态时间不得被覆盖；
- 不得再产生新的 `TaskRun` 或新的 `Attempt`。

### 4. 通用六项不变式（每条场景结束必检）

1. **终态精确**：Execution 终态精确匹配预期，不仅断言“非空”或“已结束”。
2. **路径与数量准确**：`TaskRun` 集合与预期执行路径一致（不缺步、不多步、分支跳过准确）。
3. **数据与输出准确**：输入解析、变量传递、任务 `outputs` 与最终结果精确匹配。
4. **身份与租户准确**：`tenantId` 与 `Session.getCompanyId()` 一致，人工恢复的 `resumed.by` 与操作者 `actorId` 一致。
5. **资源零残留**：场景结束后无残留活跃运行实例、无残留等待 `Pause`、无孤儿运行子流程。
6. **引擎健康**：`FlowEngine.isRunning() == true`，无未预期死锁或运行角色异常退出。

---

## 回归验证：全流程编排场景矩阵

场景编号规则：`G-<域>-<序号>`。`P0` 进入 G1 快检与 G2 全量，`P1` 进入 G2 全量。

### 1. 控制流与拓扑编排（`G-TOP`，关联 UC-06 / UC-08 / UC-09 / UC-10 / UC-12）

| 编号 | 级别 | 场景名称 | 核心验证点与状态预期 |
| --- | --- | --- | --- |
| `G-TOP-01` | P0 | 串行与数据接力 | `Sequential` 多步串联、`Return`/`OutputValues` 经表达式传递、`SetVariables`/`UnsetVariables`、`Log` 动态日志异步入库；终态 `SUCCESS` |
| `G-TOP-02` | P0 | 条件路由与短路 | `If` / `Switch` 按上游输出与 `inputs` 路由；命中分支 `SUCCESS`、未命中分支不执行；整体 `SUCCESS` |
| `G-TOP-03` | P0 | 并行扇出与汇聚 | `Parallel` 多分支并发执行及 `concurrent` 并发度约束；全部分支完成后触发下游汇总；整体 `SUCCESS` |
| `G-TOP-04` | P1 | DAG 依赖图 | `Dag` 菱形与多前置依赖编排；校验执行先后顺序严格满足依赖边；整体 `SUCCESS` |
| `G-TOP-05` | P0 | 循环编排 | `Loop` 集合遍历与 `LoopUntil` 条件/最大轮次终止；每轮迭代上下文隔离、轮次历史完整；整体 `SUCCESS` |
| `G-TOP-06` | P1 | 多层混合嵌套 | `Parallel` 嵌套 `Sequential` + `If` + `Loop`；父子 `TaskRun` 树完整，状态逐层向上准确冒泡 |

### 2. 等待、恢复与重放收敛（`G-PAU`，关联 UC-04 / UC-05 / UC-06 / UC-07 / UC-11）

| 编号 | 级别 | 场景名称 | 核心验证点与状态预期 |
| --- | --- | --- | --- |
| `G-PAU-01` | P0 | 单点与多阶段 `Pause` | 启动 → `PAUSED` → 查询待处理暂停任务 → 提交恢复输入驱动下游分支 → `SUCCESS`；校验 `resumed.by` 与 `PAUSED → RESTARTED → RUNNING` 轨迹 |
| `G-PAU-02` | P0 | 并行多 `Pause` 汇聚 | 并行多分支含 `Pause`（带 `onPause` 与嵌套步骤），乱序/并发逐个定向 `resume(session, executionId, taskRunId, inputs)`；全部恢复前不提前汇聚，全部恢复后收敛为 `SUCCESS` |
| `G-PAU-03` | P1 | 重复恢复与非法恢复拦截 | 对已恢复或已终态的 Execution/TaskRun 重复 `resume`，明确拒绝且无重复执行副作用 |
| `G-PAU-04` | P1 | 重放（`Replay`）与来源追溯 | 通过 `ExecutionService.replay()` 从指定 `taskRunId` 派生新实例；原实例状态保持，新实例继承必要上下文、可追溯来源并独立到达终态 |

### 3. 中途取消、杀死与主动控制（`G-CTL`，关联 UC-02 / UC-04 / UC-05 / UC-13）

重点覆盖用户在不同流程形态、不同运行阶段下通过正常控制入口主动暂停、取消或杀死流程的状态收敛与副作用隔离：

| 编号 | 级别 | 场景名称 | 触发途径与流程阶段 | 核心验证点与状态预期 |
| --- | --- | --- | --- | --- |
| `G-CTL-01` | P0 | 运行中串行/长任务 `kill` | `ExecutionService.kill()` @ `RUNNING`（如 `Sleep`/阻塞步） | 经 `KILLING → KILLED` 收敛；当前步中断为 `KILLED`，后续步骤不创建、不调度 |
| `G-CTL-02` | P0 | `Pause` 等待中 `kill` | `ExecutionService.kill()` @ `PAUSED` | 立即收敛为 `KILLED`；后续再调用 `resume` 被拒绝且实例不复活 |
| `G-CTL-03` | P0 | 并行混合态 `kill` | `ExecutionService.kill()` @ `Parallel`（已完成 + 运行中 + 暂停中并存） | 已完成分支保持 `SUCCESS` 不被篡改，未完成分支收敛为 `KILLED`，主流程 `KILLED`，下游汇聚不执行 |
| `G-CTL-04` | P0 | `Subflow` 级联 `kill` | `ExecutionService.kill()` @ 父流程（子流程 `RUNNING`/`PAUSED`） | 父子流程全部级联收敛为 `KILLED`，无孤儿运行子流程；反向仅 `kill` 子流程时同步父流程正确收敛 |
| `G-CTL-05` | P1 | 循环中途 `kill` | `ExecutionService.kill()` @ `Loop`/`LoopUntil` 第 N 轮 | 当前轮终止且不生成第 N+1 轮，关联循环子执行全部级联收敛为 `KILLED` |
| `G-CTL-06` | P1 | 重试等待中 `kill` | `ExecutionService.kill()` @ `RETRYING` 退避窗口内 | 收敛为 `KILLED`，重试窗口到期后不再发起新尝试 |
| `G-CTL-07` | P1 | `kill` 边界与幂等 | 刚 `create`/`CREATED`/`QUEUED` 立刻 `kill`；终态重复 `kill` | 刚创建不漏杀最终 `KILLED`；已终态重复 `kill` 幂等返回不改原终态、不重复广播；核对 `finally`/`errors` 契约 |
| `G-CTL-08` | P0 | 运行中主动 `pause` 后恢复或杀死 | `ExecutionService.pause()` @ `RUNNING` → 分支 A `resume` / 分支 B `kill` | 主动暂停进入 `PAUSED` 并停止推进新步；恢复后走 `PAUSED → RESTARTED → RUNNING → SUCCESS`；放弃后走 `PAUSED → KILLED` |
| `G-CTL-09` | P0 | 业务条件正常取消（`Exit`） | 分支内执行 `Exit(state=CANCELLED/KILLED/WARNING)` | Execution 精确收敛为指定终态，后续步骤不执行 |
| `G-CTL-10` | P1 | 并发限流触发取消与排队取消 | Flow 配置 `concurrency.limit=1`（`CANCEL` / `QUEUE`） | `CANCEL` 模式下超限实例收敛为 `CANCELLED`；`QUEUE` 模式下对 `QUEUED` 实例调用 `kill` 直接终止且不阻塞后续排队实例 |
| `G-CTL-11` | P1 | 非法状态操作与越权拦截 | `PAUSED` 调 `restart`、`RUNNING` 调 `resume`、跨租户调控制接口 | 全部拒绝并抛出明确异常，目标实例状态、历史与 `TaskRun` 零变更 |

### 4. 异常传播、容错与重试（`G-ERR`，关联 UC-18）

| 编号 | 级别 | 场景名称 | 核心验证点与状态预期 |
| --- | --- | --- | --- |
| `G-ERR-01` | P0 | 失败传播与 `errors`/`finally` | `Fail`/`Assert` 触发主流程 `FAILED`；`errors` 与 `finally` 按契约执行且不掩盖主流程失败终态 |
| `G-ERR-02` | P0 | 并行单分支失败收敛 | `Parallel` 中某分支失败（同时存在运行/等待态兄弟分支），整树确定性收敛，无永久 `RUNNING`/`PAUSED` 挂死 |
| `G-ERR-03` | P1 | `AllowFailure` 降级 | 任务配置 `allowFailure: true` 失败后收敛为 `WARNING`（`allowWarning` 按契约处理）并继续执行后续步骤 |
| `G-ERR-04` | P0 | 重试三策略与耗尽 | `Constant` / `Exponential` / `Random` 短暂失败后重试成功，及超限后收敛为 `FAILED`；校验 `attempts` 计数与轨迹 |

### 5. 跨流程与触发编排（`G-SUB` / `G-TRG`，关联 UC-13 / UC-14 / UC-15 / UC-16 / UC-17）

| 编号 | 级别 | 场景名称 | 核心验证点与状态预期 |
| --- | --- | --- | --- |
| `G-SUB-01` | P0 | 同步子流程（`wait: true`） | 父流程传参调子流程（含子 `Pause`），恢复后父流程消费子 `outputs` 并 `SUCCESS`；子流程失败时父流程联动 `FAILED` |
| `G-SUB-02` | P1 | 异步子流程（`wait: false`）与多层嵌套 | 父流程不阻塞等待子流程，父子独立收敛并可追溯调用来源 |
| `G-TRG-01` | P1 | 上游完成触发（`Flow` Trigger） | 上游到达匹配终态自动启动下游，满足条件过滤且不重复触发 |
| `G-TRG-02` | P1 | 定时与指定日期触发 | `Schedule` / `ScheduleOnDates` 在可控触发窗内按期启动并全部收敛 |
| `G-TRG-03` | P1 | Webhook 触发 | 合法请求创建并完成实例，非法请求拒绝且无副作用 |

### 6. 定义生命周期、多租户与崩溃恢复（`G-LIF` / `G-RES`，关联 UC-01 / UC-02 / UC-19）

| 编号 | 级别 | 场景名称 | 核心验证点与状态预期 |
| --- | --- | --- | --- |
| `G-LIF-01` | P0 | 版本化定义与历史版本执行 | 连续更新生成递增 `revision`；指定历史 `revision` 启动按历史定义运行；删除定义后拒绝新启动且不影响已运行实例收尾 |
| `G-LIF-02` | P0 | 多租户 `companyId` 强隔离 | 租户 A/B 使用同名 `flowId` 并发运行；彼此不可查询、不可暂停/恢复/杀死/重启/重放；YAML 伪造 `tenantId` 不覆盖 `Session.getCompanyId()` |
| `G-RES-01` | P1 | 优雅重启与断点续跑 | 在 `PAUSED`、`RETRYING` 或待调度点关闭并重建 `ApplicationContext`，仅凭 `executionId` 续跑至终态，已成功步骤不重复执行 |
| `G-RES-02` | P1 | Worker 失联与租约接管 | 模拟 Worker 心跳超时后的任务重新领取与最终收敛 |

---

## 压测门禁规范（G3）

针对 `flow` 的 **PostgreSQL + JDBC 队列 + 状态机锁** 架构，压测门禁重点暴露队列争抢、行锁/死锁、连接池耗尽、大状态树读写放大、并发控制竞态与内存/连接泄漏。

### 1. 六类必测负载模型

| 编号 | 压测模型 | 编排拓扑与操作特征 | 推荐基准档位（单机 Docker PG 参考，独立环境按核数倍增） | 核心验证目标 |
| --- | --- | --- | --- | --- |
| `P-01` | **高频短流程吞吐** | 3~5 步 `Sequential` + 变量传递 | 持续 5 min，阶梯注入 50 → 100 → 200 exec/min | JDBC Dispatch 队列消费吞吐、索引命中、Executor 推进能力 |
| `P-02` | **大扇出并行汇聚** | `Parallel` 扇出 10~30 分支 + 汇聚步 | 20~50 实例同时到达汇聚点 | 单 `Execution` 并发更新行锁竞争、PG 死锁、汇聚丢信号/卡死 |
| `P-03` | **状态机高并发竞态** | 并行 3~5 个 `Pause`，多线程同时发起 `Resume` + 随机 `Kill`/`Pause` 竞态 | 并发 50~100 实例，同实例毫秒级并发操作 | 单一合法终态收敛（`SUCCESS` 或 `KILLED`），0 死锁、0 双终态、0 卡死 `KILLING`/`PAUSED` |
| `P-04` | **深层循环与嵌套子流程** | `Loop` 50~100 轮 或 3 层 `Subflow` 嵌套 | 10~30 并发实例 | 状态树膨胀导致的序列化/反序列化耗时、单行 DB 读写放大、GC 抖动 |
| `P-05` | **多租户混合隔离压测** | 10 个 `companyId` 混跑 P-01~P-03，并固定穿插 5%~10% 中途 `Kill` 与 `Exit(CANCELLED)` | 持续 10 min | 跨租户零串扰、单租户故障不拖垮全局 Worker、终止级联完整 |
| `P-06` | **稳态浸泡（Soak）** | 混合流量（70% 正常 + 15% Pause + 10% Retry/Fail + 5% 中途 `Kill`/`Exit`） | 持续 30~120 min（夜间/发版前） | 连接池、JVM 堆/老年代、线程数、队列积压与表膨胀的长期稳定性 |

### 2. 压测放行红线（全部满足方可通过）

1. **正确性与收敛红线（一票否决）**：
   - 预期成功用例终态 `SUCCESS` 率 **= 100%**；
   - 预期取消/杀死用例（含级联子流程）终态收敛率 **= 100%**（0 残留 `KILLING`，0 孤儿运行子流程，0 终态后幽灵 `TaskRun`）；
   - 排空期（Drain，默认 60s）结束后，**残留活跃实例数 = 0**；
   - 全量/抽样状态轨迹与数据一致性校验通过率 **= 100%**。
2. **时延与吞吐红线（可按环境在配置中固化基线）**：
   - 首任务调度延迟（`CREATED` → 首 `TaskRun` `RUNNING`）：单机参考 P95 ≤ 500ms，P99 ≤ 1500ms；
   - 任务间流转延迟（上游终态 → 下游 `RUNNING`）：单机参考 P95 ≤ 300ms，P99 ≤ 1000ms；
   - 相对上一稳定版本基线：吞吐下降 **≤ 10%**，P95 延迟劣化 **≤ 15%**。
3. **数据库与队列红线**：
   - PostgreSQL 死锁数（`pg_stat_database.deadlocks` 增量）**= 0**；
   - HikariCP 获取连接超时异常 **= 0**；
   - 排空期结束后 JDBC 队列表待消费消息数 **= 0**，无持续超 10s 的 `idle in transaction` 会话。
4. **JVM 资源红线（P-06 必查）**：
   - Full GC 后老年代内存占用无持续单调上升趋势；
   - 活跃线程数在稳态窗口内收敛，无线程泄漏与 `OutOfMemoryError`。

---

## 编写、执行、诊断与报告要求

1. **环境与数据隔离**：
   - 每个门禁测试类在独立随机 PostgreSQL Schema 上初始化建表（`PostgresSchema.initialize()`），结束后必须清理 Schema（`DROP SCHEMA ... CASCADE`），禁止连接或污染业务数据库。
   - 测试用例名与 `flowId` 必须包含场景编号（如 `g-ctl-03-parallel-kill`），场景之间不得共享可变静态状态或依赖执行顺序。
2. **异步收敛禁止固定 `sleep`**：
   - 统一使用轮询收敛工具（如 `awaitUntil` + 退避间隔 + 明确超时上限）等待状态到达预期点；仅在验证 `Sleep`、`Schedule`、`Retry` 退避时允许受控时间等待。
3. **失败自动诊断快照（Fail-Fast Diagnostics）**：
   - 任一场景超时或状态断言失败时，必须自动打印诊断信息：失败 `executionId`、Execution 完整 `state.histories`、全部 `TaskRun` 树（id/taskId/state/attempts/error）、JDBC 队列积压计数，以及 PostgreSQL `pg_stat_activity` 中阻塞/等待锁会话摘要。
4. **压测参数化与结构化报告**：
   - 压测必须将并发数、持续时长、排空时长、`flow.engine.worker-threads`、`datasources.flow.maximum-pool-size`、随机种子全部记录到报告头部，确保可复现。
   - 压测输出结构化 JSON + Markdown 摘要报告（吞吐、P50/P95/P99、各终态计数、PG 死锁与连接峰值、JVM 内存峰值、基线 diff 结论），供自动化门禁直接判定 PASS/FAIL。

---

## 仓库落点与接入约定

遵循 [`../project-structure.md`](../project-structure.md)（不新建已移除的 `tests` 模块）：

- **测试代码落点**：端到端回归与压测门禁放在 `core/src/test/java/org/flow/core/runners/gate/`（复用 `core` 测试 classpath 已聚合的完整运行角色装配）。
- **JUnit 5 分层标签**：
  - `@Tag("gate-p0")`：G1 核心快检门禁；
  - `@Tag("gate-p1")`：G2 扩展全量回归门禁；
  - `@Tag("perf-gate")`：G3 压测门禁（默认 `./gradlew test` 排除，避免拖慢日常单测）。
- **统一验证入口**：复用并扩展 [`../harness/verify-flow.sh`](../harness/verify-flow.sh)：
  - 默认模式：执行 G0 + G1（`gate-p0`）；
  - `--full-regression`：执行 G0 + G2（`gate-p0` + `gate-p1` + 全模块单测）；
  - `--perf-gate`：执行 G3（独立 PG 容器 + 可配压测参数 + 红线校验与报告输出）。
