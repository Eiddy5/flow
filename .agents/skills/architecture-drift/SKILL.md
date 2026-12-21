---
name: architecture-drift
description: "执行 Flow 架构偏移治理与 RSI 重构闭环：包含 audit（Bug 修复后审计 git diff 并在必要时登记 drift-log.md）、propose（偏移达标或反例重复时聚类生成重构提案）、resolve（重构通过门禁后消项并升格 ADR/规范/门禁）。"
---

# 架构偏移治理与 RSI 演进（Architecture Drift）

执行前按需读取权威治理规则 [`docs/architecture/README.md`](../../../docs/architecture/README.md)，账本位于 [`docs/architecture/drift-log.md`](../../../docs/architecture/drift-log.md)，提案模板位于 [`docs/architecture/proposals/README.md`](../../../docs/architecture/proposals/README.md)。

## 模式路由

根据当前任务选择对应分支执行：

- **`audit`（默认）**：Bug 修复或应急改动通过门禁、准备收尾时，审计是否引入架构偏移。
- **`propose`**：阈值脚本报警、同类反例重复出现、或用户要求整理重构提案时。
- **`resolve`**：重构提案已实施并通过目标门禁后，执行消项与知识升格。

---

## 模式 A：`audit`（Bug 修复偏移审计）

1. **检查改动**：运行 `git diff`（或 `git show <commit>`），定位改动涉及的模块与核心类。
2. **对照标尺**：对照 [`docs/project-structure.md`](../../../docs/project-structure.md)、`docs/standards/` 与 [`docs/architecture/decisions/README.md`](../../../docs/architecture/decisions/README.md)，判断本次改动是否包含架构偏移：
   - **不算偏移**：纯实现缺陷修复、空指针/边界条件修正、未破坏模块依赖与架构约束的常规修复 → 直接结论“无架构偏移”，不写账本。
   - **算偏移**：为快速止血引入的状态机特判/兜底分支、破坏模块边界的跨层调用、掩盖根因的局部重试或硬编码妥协、违背已有 ADR 的临时方案。
3. **登记账本**（仅当存在偏移时）：
   - 按 `DRIFT-NNN` 递增编号，向 `docs/architecture/drift-log.md` 追加一行 `OPEN` 记录（填齐日期、Commit/PR、模块/链路、偏离基准、严重度 `LOW/MEDIUM/HIGH`、简述与临时原因）。
4. **运行阈值检测脚本**：
   ```bash
   python3 .agents/skills/architecture-drift/scripts/check_drift_thresholds.py
   ```
   - 若脚本报告触发重构阈值（同模块/链路 `OPEN` ≥ 3 或存在任意 `HIGH` 级 `OPEN`），必须在最终回复中显式标出**重构预警**，建议转入 `propose` 模式。

**完成标准**：已完成 `git diff` 对照；若有偏移已写入 `drift-log.md`；已执行阈值脚本并汇报是否触发预警。

---

## 模式 B：`propose`（生成重构提案）

1. **收集输入**：运行 `check_drift_thresholds.py` 获取当前全部 `OPEN` 偏移，结合 `docs/verification/reports/` 中的重复反例或压测劣化报告，按共同根因聚类。
2. **编写提案**：按 `docs/architecture/proposals/README.md` 模板新建 `docs/architecture/proposals/YYYYMMDD-<short-topic>.md`，状态设为 `DRAFT`，明确：
   - 关联的 `Drift-ID` / 反例 / 压测依据；
   - 目标架构边界、涉及文件与 Non-Goals；
   - 必跑门禁级别（G2 / G3）与重构后需同步的 ADR / 规范 / 门禁场景。
3. **关联账本**：将 `docs/architecture/drift-log.md` 中对应条目的状态由 `OPEN` 更新为 `PROPOSED` 并填入提案相对链接。
4. **停下等待确认**：呈现提案摘要与风险点，**未经人工确认不得直接实施大范围重构代码**。

**完成标准**：提案文件已落盘、`drift-log.md` 状态已关联为 `PROPOSED`，并等待人工评审。

---

## 模式 C：`resolve`（消项与知识升格）

1. **验真前提**：确认重构改动已通过提案要求的 `orchestration-gate` 门禁级别（G2 / G3）；未通过门禁禁止消项。
2. **更新状态**：
   - 将提案文件状态更新为 `IMPLEMENTED`；
   - 将 `docs/architecture/drift-log.md` 对应条目状态更新为 `RESOLVED`，注明解决 Commit/PR。
3. **知识升格收口（逐项核对并执行）**：
   - 架构决策变化 → 新增或修订 ADR 至 `docs/architecture/decisions/` 并更新其 `README.md`；
   - 通用工程约束变化 → 更新 `docs/standards/`；
   - 根治的故障/竞态边界 → 补充至 `docs/verification/orchestration-gate.md` 与自动化用例。
4. **复跑阈值脚本**：确认 `check_drift_thresholds.py` 显示对应模块已脱离预警状态。

**完成标准**：门禁通过、提案与账本均已关闭、必要的 ADR/规范/门禁已完成回写且阈值脚本复验正常。

---

## 硬护栏

- 禁止把正常需求开发或无架构妥协的纯 Bug 修复塞进 `drift-log.md`，保持账本低噪音。
- 正向需求开发（线 1）发现架构不适配时，应直接讨论新增 ADR，不得借“先记 `drift-log.md`”绕过设计评审。
- 未运行并确认门禁通过前，禁止将任何条目置为 `RESOLVED`。
