# 重构提案（Refactor Proposals）

本目录存放由 [`../drift-log.md`](../drift-log.md) 达标偏移、高频反例或压测劣化触发的结构性重构方案。所有大范围重构在动手改代码前必须先在此沉淀提案并经确认。

## 命名约定

```text
YYYYMMDD-<short-topic>.md
```

## 提案模板

```markdown
# 重构提案：<主题>

- **状态**：DRAFT / APPROVED / IMPLEMENTED / REJECTED
- **触发来源**：关联的 Drift-ID（如 `DRIFT-001, DRIFT-002`）、反例编号（`CE-*`）或压测报告
- **影响模块**：<module list>

## 1. 问题与偏移聚因
简要说明当前反复出现的补丁/故障及其共同根因。

## 2. 重构方案
- 目标结构与边界变更
- 涉及文件/接口范围
- 不在本次范围内的事项（Non-Goals）

## 3. 验证与回写计划
- 必跑门禁级别（G1 / G2 / G3）
- 重构后需更新的文档（新 ADR / `standards/` / `orchestration-gate.md`）
- 消项的 `Drift-ID` 列表
```
