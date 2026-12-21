# 架构基准与演进治理

本目录承载 Flow 项目的**架构基准（Baseline）**与**演进治理闭环（Drift → Proposal → Refactor → Upgrade）**，服务于 Bug 修复后的架构偏移追踪与系统性重构。

## 目录组成

| 路径 | 定位 |
| --- | --- |
| [`decisions/`](decisions/README.md) | 已拍板的架构决策记录（ADR 0114–0141），是判断代码是否发生“架构偏移”的唯一标尺 |
| [`drift-log.md`](drift-log.md) | 架构偏移账本：记录自动修 Bug 或应急改动中引入的特判、状态补丁、跨层绕过或技术妥协 |
| [`proposals/`](proposals/README.md) | 重构提案目录：偏移累计达到阈值后产出的可执行重构方案（待评审 / 已落地） |
| [`references/`](references/) | 外部引擎或架构模式调研参考（如 Flowable、Temporal），仅作设计输入，不构成强制约束 |

## 偏移治理与重构触发规则

### 1. 何时必须登记偏移
- **正向开发（Feature）**：原则上不允许引入新偏移；若现有 ADR 已不适用，应先讨论并新增 ADR。
- **Bug 修复 / 应急止血**：允许先用最小改动止血并锁死回归测试；但若改动包含以下任一特征，合并前必须往 [`drift-log.md`](drift-log.md) 追加一条记录：
  - 为绕过状态机或队列约束增加的临时特判/兜底分支；
  - 破坏 [`../project-structure.md`](../project-structure.md) 或已有 ADR 的跨层依赖/职责越界；
  - 掩盖根因的局部重试、硬编码等待或性能妥协。

### 2. 何时自动触发重构提案
满足以下任一条件时，应在 [`proposals/`](proposals/README.md) 中发起重构提案：
1. **数量阈值**：`drift-log.md` 中同一模块或同一核心链路累计 **≥ 3 条** `OPEN` 状态偏移；
2. **高危阈值**：出现 **1 条** 影响核心状态机不变量、多租户隔离或模块依赖方向的 `HIGH` 级偏移；
3. **质量信号**：[`../verification/reports/`](../verification/reports/README.md) 中同类反例重复出现 **≥ 2 次**，或 G3 压测连续 **2 次**出现趋势性劣化。

### 3. 消项与知识升格（闭环收口）
重构提案经人工评审确认后，转入正向开发流程实施；通过 G2/G3 门禁后必须完成三项收口：
1. 将 [`drift-log.md`](drift-log.md) 中对应条目状态更新为 `RESOLVED` 并注明解决 Commit/PR；
2. 若涉及架构或通用规则变更，新增 ADR 到 `decisions/` 或更新 `../standards/`；
3. 将此次根治的边界/竞态固化为 [`../verification/orchestration-gate.md`](../verification/orchestration-gate.md) 中的门禁场景。
