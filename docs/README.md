# Flow 项目文档导航

本目录是项目唯一长期记忆，分为 **5 个活跃文档域 + 1 个只读历史归档区**，支撑人机协作下的双线研发闭环。

## 文档结构与单一职责

| 路径 | 类别 | 核心职责（回答什么问题） |
| --- | --- | --- |
| [`project-structure.md`](project-structure.md) | 目录总览 | 模块划分、包边界、依赖方向与构建产物地图 |
| [`standards/`](standards/README.md) | **1. 开发规范** | 编码、建模、PostgreSQL Schema、jOOQ 等必须长期遵守的硬约束 |
| [`uc/`](uc/README.md) | **2. 需求场景** | 已确认的真实用户场景（UC-01 ~ UC-19），定义可观察行为与验收预期 |
| [`verification/`](verification/README.md) | **3. 验证与门禁** | 全流程编排门禁矩阵与压测红线、UC 验收规范、滚动测试报告 |
| [`architecture/`](architecture/README.md) | **4. 架构与演进治理** | 架构基准（ADR）、架构偏移账本（Drift Log）、重构提案（Proposals）与外部调研 |
| [`harness/`](harness/README.md) | **操作手册与脚本** | 引擎接入指南、依赖与 jOOQ 生成手册、临时 PG 验收与生成脚本 |
| [`archive/`](archive/kestra-migration/) | **只读历史归档** | 已完成的一次性 Kestra 迁移与裁剪证据，日常开发不检索 |

## 双线工程化闭环

- **线 1：正向开发 Loop（Feature / 重构）**
  `uc/` 确认需求 → 对齐 `standards/` 与 `architecture/decisions/` → 编码实现 → 通过 `verification/` 门禁与验收 → 同步更新 ADR 或门禁场景。**原则：不带着新架构偏移合入。**
- **线 2：Bug 修复与 RSI 演进链路**
  Bug / 门禁红灯 / 压测劣化 → 补失败复现用例 → 最小修复止血 → 跑 `verification/` 门禁回归并将边界固化为新门禁用例 → 审计 `git diff`，若引入特判或跨层妥协则登记到 [`architecture/drift-log.md`](architecture/drift-log.md) → 累计达到阈值时产出 [`architecture/proposals/`](architecture/proposals/README.md) 重构提案 → 评审通过后合流进入**线 1** 执行重构、消项并反向更新 ADR / 规范 / 门禁。
