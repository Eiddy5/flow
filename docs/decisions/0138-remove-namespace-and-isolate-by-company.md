# ADR 0138 移除 namespace 并统一按上下文 company 隔离多租户

## 状态

Accepted。修订 ADR 0133、0134、0136 和 0137 中涉及 `namespace`、租户默认值及 `GenericFlow` 租户校验的局部条款。

## 背景

原生 Kestra 引擎在 `tenantId` 之下保留了层级 `namespace`（如 `company.team.app`），用于流程归类、子流程/触发器定位、存储路径前缀、命名空间级 ACL 及系统流程隔离。但在嵌入宿主 PaaS 平台后，多租户边界统一由宿主 `Session.getCompanyId()` 决定，业务侧不再需要用 `namespace` 对流程做二次命名空间切分。继续保留 `namespace` 会带来冗余入参、额外唯一键维度、无效的命名空间 ACL 空实现以及调用方额外心智负担。

## 选项

1. 保留底层 `namespace` 字段并在入口层填入固定默认常量。会持续污染数据库列、仓储签名、存储路径和公开 API。
2. 彻底移除 `namespace` 全部业务逻辑，全链路统一以宿主 `Session.getCompanyId()`（写入底层 `tenant_id`）作为唯一租户隔离边界，YAML 中残留的 `namespace` 字段静默忽略。采用。

## 决定

- **领域模型与唯一标识**：`AbstractFlow`、`FlowId`、`Execution`、`ExecutionId`、`TaskRun`、`TriggerId`、`TriggerState`、`TriggerContext`、`LogEntry`、`MultipleConditionWindow`、`Asset`、`AssetIdentifier`、`TestSuite` 等模型彻底移除 `namespace` 字段。流程唯一标识收敛为 `(tenantId, id)`（含版本为 `(tenantId, id, revision)`），触发器唯一标识收敛为 `(tenantId, flowId, triggerId)`。
- **YAML 兼容与零手动传参**：
  - `AbstractFlow`、`Subflow`、`org.flow.plugin.core.trigger.Flow.Dependency`、`TestSuite` 添加 `@JsonIgnoreProperties(value = "namespace")`，并在 `FlowParsingService` 与 `GenericFlow` 入口忽略 `namespace`，确保历史 YAML 传入 `namespace` 时静默忽略且不进入扩展属性。
  - `FlowService`、`ExecutionService` 所有用户操作入口移除 `namespace` 参数及 `findByNamespace*` 查询。`FlowService.create(session, GenericFlow)` / `update(session, GenericFlow)` 自动按 `SessionUtil.company(session)` 覆盖绑定租户，调用方无需手动填充 `tenantId`；新增 `GenericFlow.fromYaml(String source)`。
  - 删除 `TenantService`（含 `MAIN_TENANT = "main"` 兜底）、`@TenantId` / `TenantIdValidator`（取消租户 ID 格式正则限制，直接采用宿主 `companyId`）、`Namespace*` / `AclChecker*` / `LogDataStoreAccessControl` / `SystemFlowsConfiguration` 等命名空间及旧权限基础设施。
  - 后台异步命令、Trigger、Subflow、Restart/Replay 自动继承所属 Flow 或父 Execution 的 `tenantId`。
- **数据库与生成对象**：更新 `core/src/main/resources/db/postgres/tables.sql` 与 `logs.sql`，移除 `flows`、`executions`、`triggers`、`multipleconditions`、`logs` 表上的 `namespace` 生成列及索引，并将 5 张核心表的 `tenant_id` 生成列收紧为 `NOT NULL`；基于新基线重新生成 `gen` 模块的 jOOQ 对象。
- **存储路径与表达式**：`StorageInterface` 方法签名移除 `namespace` 参数；存储路径简化为 `flow:///{flow-slug}/executions/{execution-id}/...`，有状态触发器游标路径收敛为流程级 `flow:///{flow-slug}/_trigger_state/<sha256>.json`。Pebble 运行时变量移除 `flow.namespace`，日志 MDC 与指标标签移除 `namespace` / `namespace_id`。

## 理由

以 `companyId`（`tenant_id`）作为唯一隔离键能够直接贴合宿主多租户模型，消除冗余参数和无效命名空间 ACL 概念；同时通过静默忽略废弃 `namespace` 字段和自动从 `Session` 绑定租户，降低调用方接入和历史 YAML 迁移成本。

## 后果与验证

- 宿主接入侧调用 `FlowService`、`ExecutionService` 和 `StorageInterface` 实现时，需按无 `namespace` 的新签名编译；空 schema 通过 `PostgresSchema.initialize()` 直接建出无 `namespace` 列且 `tenant_id NOT NULL` 的新表。
- 验证覆盖全仓 13 个模块生产/测试编译、运行时依赖隔离、插件与配置 Schema 导出，以及基于独立 PostgreSQL 容器的全量回归（含跨公司同名 `flowId` 隔离、自动绑定 `Session` 租户和静默忽略废弃 YAML `namespace` 字段的真实数据库集成测试）。
