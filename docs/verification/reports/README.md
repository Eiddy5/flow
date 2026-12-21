# 验证与压测报告目录

本目录存放近期生成的 **UC 验收报告** 与 **编排门禁/压测报告**，属于短期执行快照而非永久事实来源。

## 目录组织

- `flow/`：Flow 领域的 UC 验收独立报告（`<UC-ID>-<YYYY-MM-DD-HHmm>.md`）与批量汇总报告（`BATCH-<YYYY-MM-DD-HHmm>.md`）。
- `gate/`：编排回归与压测门禁（G2 / G3）的结构化 JSON 与 Markdown 摘要报告。

## 唯一规则来源

- UC 报告的完整内容要求、命名约定与**滚动保留上限（同类最多保留最新 3 份）**统一以 [`../uc-testing.md`](../uc-testing.md#测试报告) 为准，本页不重复维护。
- 压测门禁报告字段与基线对比规则以 [`../orchestration-gate.md`](../orchestration-gate.md) 为准。
- 报告中不得记录密码、令牌、完整环境变量或其他敏感凭据；需要长期生效的结论必须沉淀到 `docs/uc/`、`docs/architecture/decisions/` 或 `docs/verification/orchestration-gate.md`。
