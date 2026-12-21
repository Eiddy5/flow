# 验证与门禁体系

本目录集中管理 Flow 的测试规范、全流程编排门禁标准与近期执行报告，与 [`../uc/`](../uc/README.md) 的需求定义和 [`../standards/`](../standards/README.md) 的开发规范分离。

## 文档索引

| 路径 | 职责 |
| --- | --- |
| [`orchestration-gate.md`](orchestration-gate.md) | 全流程编排场景门禁规范：G0~G3 分层门禁、状态机轨迹校验、回归矩阵（含中途取消/杀死）与压测红线 |
| [`uc-testing.md`](uc-testing.md) | UC 验收测试规范：UC 与主测试类映射、真实用户路径、断言规则、场景结论与报告滚动保留规则 |
| [`reports/`](reports/README.md) | 近期 UC 验收报告与压测门禁报告目录（受滚动保留上限约束，非永久档案） |

## 验证执行入口

实际执行脚本位于 [`../harness/verify-flow.sh`](../harness/verify-flow.sh)，自动拉起并清理临时 PostgreSQL 容器，不连接任何业务库。
