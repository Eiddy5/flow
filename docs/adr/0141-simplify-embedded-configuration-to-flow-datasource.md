# ADR 0141 内嵌单包架构下收敛配置边界为仅需 `datasources.flow`

## 状态

Accepted。修订 ADR 0129、ADR 0135 与 ADR 0140 的局部条款；继续维持 ADR 0137 关于 Flow 运行时不自动建表、由业务侧统一管理 DDL 的边界。

## 背景

Flow 已收敛为嵌入业务进程的 Java Library（ADR 0121），数据库后端固定为 PostgreSQL（ADR 0119），队列固定为 PostgreSQL JDBC 队列（ADR 0120），并且 `http` 模块已并入根聚合单包 `org.flow:flow`（ADR 0140）。

但外部业务模块接入时，仍受上游多后端、多进程拆部署架构遗留开关影响，被迫填写一系列无实际选择空间的冗余配置和代码：

- `flow.server-type: STANDALONE`
- `flow.repository.type: postgres`
- `flow.queue.type: postgres`
- `flow.storage.type: host`（即使宿主提供自定义 `StorageInterface` Bean 也必须填占位值绕过 `ServerCommandValidator`）
- `flow.http.plugins.enabled: true`
- 手动实现 `StorageInterface` Bean 及手动调用 `FlowEngine.start()`

## 选项

1. 保留原有开关并通过 `ApplicationContextConfigurer` 注入最低优先级默认值做兼容包装。缺点：无法按 `datasources.flow.url` 区分有库/无库场景，且长期保留已无实际意义的旧配置结构与校验器。
2. 从结构上移除多后端与多角色外部配置开关，统一以 `datasources.flow.url` 是否配置作为唯一激活边界，内置默认 `NoopStorage`、默认自动启动 `FlowEngine` 与默认开启 `/flow/plugins/**` 路由，同时保持建表由业务侧 SQL 统一管理。采用。

## 决定

- **统一数据源激活守卫**：在 `jdbc` 模块引入 `@FlowDatasourceEnabled`（`@Requires(property = "datasources.flow.url")`），替代原有 `PostgresRepositoryEnabled`、`JdbcRepositoryEnabled`、`PostgresQueueEnabled`、`JdbcQueueEnabled`、`RequiresExecutor` 及 `PostgresRepository.PostgresCondition`。未配置 `datasources.flow.url` 的轻量容器或单元测试不会触发数据库与引擎装配。
- **结构性移除冗余配置与独立进程分支**：
  - 删除 `ServerCommandValidator`（不再校验 `flow.queue.type` / `flow.repository.type` / `flow.storage.type`）、`RepositoryConfiguration`、`org.flow.core.contexts.configuration.StorageConfiguration` 与独立 Worker 专用的 `WorkerLogEntryEmitter`。
  - 移除 `flow.server-type`、`flow.repository.type`、`flow.queue.type` 外部配置读取；`FlowContext.getServerType()` 与指标标签固定为 `ServerType.STANDALONE`（保留 `ServerType` 枚举用于内部心跳表标识），`JdbcVersionProviderFactory`、`QueueVersionProviderFactory`、`LogJdbcDataSourceProvider` 与 `FlowBeansFactory` 固定绑定 PostgreSQL 后端。
- **内置默认 `NoopStorage` 兜底**：新增 `org.flow.core.storages.NoopStorage`（不标注 `@Plugin`，不污染插件目录）。`FlowBeansFactory` 保持 `@Requires(missingBeans = StorageInterface.class)`，宿主提供自定义 `StorageInterface` Bean 时自动让位；未提供时默认装配 `NoopStorage`（只读查询与清理安全返回空结果/`false`，读取具体对象抛 `FileNotFoundException`，写入抛 `UnsupportedOperationException`）。
- **引擎随容器自动启动（不自动建表）**：`FlowEngine` 以 `@FlowDatasourceEnabled` 与五类运行角色 Bean 齐备为装配条件；新增 `FlowEngineAutoStarter` 监听 `StartupEvent` 自动调用 `flowEngine.start()`（可通过 `flow.engine.auto-start: false` 关闭）。Flow 运行时不自动建表，13 张表结构仍由业务侧基于 `core/src/main/resources/db/postgres/` 基线 SQL 统一执行。
- **插件 HTTP 路由默认暴露**：`PluginController` 条件改为 `@Requires(property = "flow.http.plugins.enabled", notEquals = "false")`，引入单包即自动暴露 `/flow/plugins/**`，不需要的宿主可显式设为 `false` 关闭。

## 理由

- 外部业务模块接入 Flow 的配置收敛到最小集合：引入 `org.flow:flow` 单包 + 配置 `datasources.flow` + 业务侧预建表，即可直接注入 `FlowService` / `ExecutionService` / `PluginService` 并调用 `/flow/plugins/**`。
- 直接从结构上清理历史多后端与多进程开关，避免保留无意义的兼容配置壳子与占位值。
- 保持建表职责留在业务侧统一 SQL 执行链路，不侵入运维与数据库变更规范。

## 后果与验证

- 已有外部接入方升级后可直接删除 `flow.server-type`、`flow.repository.type`、`flow.queue.type`、`flow.storage.type`、`flow.http.plugins.enabled: true` 以及手动调用 `flowEngine.start()` 的样板代码。
- 仅使用结构化流程编排、不涉及内部文件读写的业务模块无需再提供 `StorageInterface` Bean；需要文件输入输出、KV 或大结果溢写时，宿主在容器中注册自定义 `StorageInterface` Bean 即可无缝替换 `NoopStorage`。
- 需通过全模块编译、运行隔离检查、`NoopStorageTest`、`FlowEngineZeroConfigTest`（仅配置 `datasources.flow` 启动）、`PluginControllerTest` 以及临时 PostgreSQL 回归测试验证。
