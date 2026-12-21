# ADR 0142 移除 Indexer 模块与数据库执行日志链路

## 状态

Accepted。修订 ADR 0130、ADR 0137、ADR 0140 与 ADR 0141 的局部条款。

## 背景

在嵌入式多 Pod 框架形态下，原上游 Kestra 的运行日志入库链路存在明显冗余：

1. 每条任务运行日志都会经历“写 `queues` 表 → `Indexer` 后台角色轮询消费 → 写 `logs` 表 → `JdbcQueueCleaner` 清理 `queues` 表”的三次数据库 IO，并额外占据一个独立运行服务角色（`Indexer`）、一条高频率分发队列与一张 `logs` 表。
2. Flow 的公开服务（`FlowService`、`ExecutionService`、`PluginService`）与 `/flow/plugins/**` HTTP 接口均未对外暴露日志查询，`ExecutionLogService.getExecutionLogs*` 在当前仓库中无调用方。
3. `RunContextLogger` 的 `ForwardAppender` 本身已将任务运行日志转发至宿主的 slf4j / logback 日志通道，由宿主应用日志体系统一采集即可满足运维排查。

## 选项

1. 保留 `logs` 表和日志查询链路，将 `Indexer` 改为内存批量直写。缺点：仍需维护数据库 `logs` 表、查询仓储与清理任务，而当前并无业务消费方。
2. 彻底移除 `indexer` 子模块、`Indexer` 运行角色、日志队列、`logs` 数据库表及相关查询/清理/表达式链路，运行日志统一通过 slf4j 输出至宿主应用日志。采用。

## 决定

- **移除 `indexer` 模块与 `Indexer` 角色**：
  - 删除 `indexer/` 子模块，注册子模块从 12 个收敛为 11 个；从 `settings.gradle`、根 `build.gradle`、`core/build.gradle` 移除模块依赖，并在根 `verifyRuntimeIsolation` 中禁止 `org.flow:indexer`。
  - 删除 `Indexer`、`IndexingRepository` 接口以及 `ServiceType.INDEXER`、`ServerType.INDEXER` 和 Indexer 指标常量；`FlowEngine` 协调的运行角色从 5 类收敛为 4 类（`Executor`、`Worker`、`Scheduler`、`SystemWorker`）。
- **运行日志统一走宿主 slf4j**：
  - 移除 `LogEntry` 的 `DispatchEvent` 队列消息身份、`QueueFactoryInterface#logEntryQueue`、`JdbcQueueFactory#logEntryQueue`、Worker 内部 `LogEntry` 队列发送器及 `RunContextLogger.ContextAppender`。
  - 将 `LogEntryEmitter` 收敛为同步端口，以 `Slf4jLogEntryEmitter` 替代 `DefaultLogEntryEmitter`，把直接发射的 `LogEntry` 附带执行上下文 MDC 输出至宿主 slf4j，保留 `RunContextLogger.ForwardAppender` 与 `FileAppender`。
- **移除日志存储、查询、清理与 `errorLogs()` 表达式**：
  - 删除 `LogDataStoreInterface`、`LogDataStoreInterfaceFactory`、`LogsConfig`、`ExecutionLogService`、`ExecutionLogMetaStore`、`DefaultExecutionLogMetaStore`、`ErrorLogsFunction`（`errorLogs()`）与 `PurgeLogs` 任务。
  - `FlowBeansFactory` 移除日志存储工厂及 `LogDataStoreInterface` Bean；`PluginScanner` / `RegisteredPlugin` 移除 `log-data-stores` 插件分类；`ExecutionService` 与 `PurgeExecutions` 移除日志清理与计数；`QueryFilter` 移除 `Resource.LOG`、`Field.LEVEL`、`Field.ATTEMPT_NUMBER`。
- **收敛 PostgreSQL 基线为 12 张表**：
  - 删除 `core/src/main/resources/db/postgres/logs.sql`、`types.sql` 中仅用于日志表的 `log_level` 枚举和 `LOGLEVEL_FROMTEXT` 函数，以及 `PostgresSchema.initializeLogs(...)`。
  - 通过 `docs/harness/generate-jooq.sh` 重新生成 `gen` 模块，移除 `LogsTable`、`LogsRecord`、`LogsObject` 与 `LogLevel`。

## 理由

- 消除无实际业务读取方的日志队列与独立 `Indexer` 后台服务，减少一个运行角色、一条高频 JDBC 队列和一张数据库表，显著降低数据库写入与轮询开销。
- 任务与引擎运行日志继续通过标准 slf4j 输出至宿主日志体系，保留敏感信息脱敏与执行上下文 MDC，符合嵌入式框架定位。

## 后果与验证

- 业务侧统一执行的建表 SQL 基线由 13 张表收敛为 12 张表（`types.sql` + `tables.sql`），不再需要创建 `logs` 表。
- 流程定义中不再支持 `errorLogs()` 表达式函数与 `org.flow.plugin.core.log.PurgeLogs` 任务；`org.flow.plugin.core.log.Log` 任务继续保留并输出到宿主 slf4j。
- 需通过 `generate-jooq.sh` 重新生成 `gen`、全模块编译、运行隔离检查、`Slf4jLogEntryEmitterTest`、`PostgresSchemaTest`、`GeneratedObjectsTest` 及 `bash docs/harness/verify-flow.sh --full-regression` 全量回归验证。
