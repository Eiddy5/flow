---
name: orchestration-gate
description: "执行 Flow 全流程编排场景门禁（G0~G3）：用于业务代码修改后的回归验证、Execution/TaskRun 状态机与中途取消/杀死收敛校验，以及基于 PostgreSQL 与 JDBC 队列的压测红线判定。"
---

# Flow 全流程编排门禁（Orchestration Gate）

执行前先读取单一权威规范 [`docs/verification/orchestration-gate.md`](../../../docs/verification/orchestration-gate.md)，不在此重复定义场景矩阵或红线数值。

## 步骤 1：按改动范围定级

检查 `git status` 与 `git diff --name-only`，确定本次必跑门禁级别（可叠加）：

| 改动范围 | 必跑级别 | 执行命令 |
| --- | --- | --- |
| 任意源码/配置改动、普通 PR、Bug 止血回归 | **G0 + G1（P0）** | `bash docs/harness/verify-flow.sh` |
| 改动 `executor`/`worker`/`scheduler`/`queue` 状态机、并发控制、触发器或合入主干/发版前 | **G0 + G2（全量）** | `bash docs/harness/verify-flow.sh --full-regression` |
| 改动 SQL/索引/连接池/线程池/序列化或压测放行 | **G3（压测）** | `bash docs/harness/verify-flow.sh --perf-gate`（若尚未接入脚本参数，先按规范运行 `@Tag("perf-gate")` 套件并记录未接入项） |

**完成标准**：已明确列出本次需要执行的门禁级别及对应命令。

## 步骤 2：在隔离环境执行门禁

1. 始终通过 `docs/harness/verify-flow.sh` 拉起临时 PostgreSQL 容器运行，禁止连接业务数据库。
2. 如为 Bug 修复（线 2），先确认已存在能稳定复现该 Bug 的自动化用例（未修复前应为红灯），再运行门禁回归。
3. 执行完命令并获取真实退出码与测试汇总；严禁未实际执行就宣称通过。

**完成标准**：目标级别命令已运行完毕，拿到完整输出与通过/失败统计。

## 步骤 3：核验状态不变式与压测红线

逐项对照 [`docs/verification/orchestration-gate.md`](../../../docs/verification/orchestration-gate.md)：

- **回归门禁（G1 / G2）**：核验新增或受影响场景已覆盖 6 项通用不变式（精确终态、`State.histories` 轨迹单调性、Execution/TaskRun 父子终态一致、终态不可变性、零残留运行/暂停实例、`FlowEngine.isRunning() == true`），以及中途 `kill` / `pause` / `Exit` 的收敛语义。
- **压测门禁（G3）**：核验吞吐/延迟相对基线劣化未超红线、PG 死锁 = 0、连接超时 = 0、排空期后残留实例与队列待消费消息 = 0，并将结构化 JSON + Markdown 摘要写入 `docs/verification/reports/gate/`。

**完成标准**：每项适用红线均有可复核证据，给出明确 `PASS` 或 `FAIL` 判定。

## 步骤 4：失败诊断、熔断与防线沉淀

- **若 FAIL**：
  1. 收集失败诊断快照（失败 `executionId`、完整 `state.histories`、`TaskRun` 树、JDBC 队列积压、PG 锁等待）。
  2. 仅允许针对根因修复并重跑，**最多自动重试 3 轮**；3 轮仍失败立刻熔断停止，输出诊断快照与阻塞点交由人工决策。
- **若 PASS 且本次属于 Bug 修复（线 2）**：
  1. 检查此次故障路径是否已纳入 `docs/verification/orchestration-gate.md`；若缺失，提示或补充对应场景条目与防回归用例。
  2. 随后调用 `architecture-drift`（`audit` 模式）检查本次修复是否引入架构偏移。

**完成标准**：失败时给出根因快照或触发熔断；通过时确认防回归边界已覆盖并衔接偏移审计。

## 硬护栏

- 严禁通过删除断言、调松压测红线或修改 `docs/uc/` 预期来让门禁变绿。
- 严禁使用固定 `Thread.sleep` 掩盖异步推进或并发竞态（除验证 `Sleep`/`Schedule`/`Retry` 退避时间窗外）。
- 严禁 Mock 核心执行器、队列或状态机替代真实 PostgreSQL + `FlowEngine` 端到端验证。
