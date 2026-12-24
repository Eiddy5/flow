---
name: orchestration-gate
description: "执行 Flow 全流程编排场景门禁（G0~G3）：用于代码修改后的回归验证、Execution/TaskRun 状态机与中途暂停/恢复/终止收敛校验，以及基于 PostgreSQL + Pulsar + Temporal 的压测红线判定。"
---

# Flow 全流程编排门禁（Orchestration Gate）

执行前先读取单一权威规范 [`docs/orchestration-gate.md`](../../../docs/orchestration-gate.md) 与业务规格 [`docs/01-scenarios.md`](../../../docs/01-scenarios.md)，不在此重复定义场景矩阵或红线数值。

## 步骤 1：按改动范围定级

检查 `git status` 与 `git diff --name-only`，确定本次必跑门禁级别（可叠加）：

| 改动范围 | 必跑级别 | 执行命令 |
| --- | --- | --- |
| 任意源码/配置改动、普通 PR、Bug 止血回归 | **G0 + G1（P0）** | `bash scripts/verify-flow.sh` |
| 改动状态机、并发限流、`xmin` CAS 仓储、校验器、触发器或发版前 | **G0 + G2（全量）** | `bash scripts/verify-flow.sh --full-regression` |
| 改动 SQL/索引/连接池/通道/序列化或压测放行 | **G3（压测）** | `bash scripts/verify-flow.sh --perf-gate`（或运行 `@Tag("perf-gate")` 套件并记录环境参数与结果） |

## 步骤 2：在隔离环境执行门禁

1. 始终在隔离的临时 PostgreSQL（及 G3 对应的独立 Pulsar/Temporal 环境）上运行，禁止连接业务库。
2. 如为 Bug 修复，先确认存在能稳定复现该 Bug 的回归用例，再运行门禁。
3. 必须拿到真实命令退出码与测试汇总；严禁未实测宣称通过。

## 步骤 3：核验状态不变式与压测红线

逐项对照 [`docs/orchestration-gate.md`](../../../docs/orchestration-gate.md)：

- **回归门禁（G1 / G2）**：核验 5 项全局不变式（终态树一致、状态轨迹合法、终态不可变、身份与企业准确、零残留活跃/排队/暂停实例及 `pending_actions = '{}'`）。
- **压测门禁（G3）**：核验 `flow.dispatch.lag` / `flow.step.lag` / `flow.advance.cas.duration`、PG 死锁 = 0、连接超时 = 0、DLQ = 0、排空后零残留，输出结构化压测结论（`PASS` / `FAIL`）。

## 步骤 4：失败诊断与熔断

- **若 FAIL**：输出失败诊断快照（失败 `executionId`、完整 `state.histories`、`TaskRun` 树、`pending_actions` 与 PG 阻塞会话）；仅允许针对根因修复重跑，**最多自动重试 3 轮**，3 轮仍失败立刻熔断交由人工决策。
- **硬护栏**：严禁通过删减断言、放宽压测红线、改写 `docs/01-scenarios.md` 或使用固定 `Thread.sleep` 掩盖竞态来让门禁变绿。
