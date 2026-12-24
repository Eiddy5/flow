# Flow 架构决策索引

## 当前有效决策链概览

- **无锁纯 CAS 状态机、4 表存储与 PaaS 双通道重构基线**：按 [ADR 0145](0145-converge-flow-to-stateless-cas-and-paas-runtime.md)，将 Flow 对标 `pass-authx` 重塑为纯粹编排与执行框架，完整承接 155 条已冻结场景规格。模块由 11 个收敛至 7 个职责模块组（新增 `runtime` 防腐层，退役 `queue`/`scheduler`/`executor`/`worker`，0 自建常驻服务）；核心数据库由 12 表收敛至 4 表（`flows`/`executions`/`task_outputs`/`triggers`），全面采用 `bigint` UTC 毫秒时间戳与 `StringUtil.newId()`，以 PostgreSQL `xmin::text` 纯 CAS + 行内 `pending_actions`/`recent_event_ids` 实现 C1–C9 零丢单，并以部分索引 + `pg_advisory_xact_lock` 实现零新表流程级并发限流；运行前提升级为 PG + Pulsar + Temporal 三件套（`runtime` 复用 `paas-pulsar` 并在消费端自管同步 ACK，Temporal 仅引纯净 `io.temporal:temporal-sdk` 自动复用宿主 `paas-temporal` Bean、零 Redisson）；彻底移除 `hibernate-validator` 与 24 个全局 `@Singleton` 校验 Bean，收口至纯 Java `FlowValidationService` + `FlowNodeValidator` SPI（保留标准字段注解兼容 `tooling` Schema 导出），取代或修订 ADR 0120、0136、0137、0139、0141、0143、0144 相关条款。
- **移除 PostgreSQL 自定义类型与函数**：按 [ADR 0144](0144-remove-postgres-custom-types-and-functions.md)，删除 `types.sql`、`state_type` 枚举及全部自定义数据库函数，保留唯一自包含建表脚本 `core/src/main/resources/db/postgres/tables.sql`（12 表规模、时间列 `TIMESTAMPTZ`、生成列及全文列条款已由 ADR 0145 修订为 4 表 + `bigint` 毫秒普通物理列，零自定义类型与函数原则继续维持）。
- **收敛内嵌运行角色与多 Pod/宿主隔离**：按 [ADR 0143](0143-converge-embedded-runtime-and-multi-pod-isolation.md)，禁止 `FlowContext.shutdown()` 关闭宿主 `ApplicationContext`、移除对宿主全局 Micrometer 的侵入并清理独立服务端空壳（原 3 类自建运行角色与心跳失活机制已由 ADR 0145 彻底退役，转为 0 自建常驻服务）。
- **移除 Indexer 与数据库执行日志链路**：按 [ADR 0142](0142-remove-indexer-and-database-log-store.md)，删除 `indexer` 模块、`Indexer` 角色、日志队列、`logs` 表与 `log_level` 枚举、`LogDataStoreInterface`、`ExecutionLogService`、`errorLogs()` 与 `PurgeLogs`，运行日志统一由 `RunContextLogger.ForwardAppender` 与 `Slf4jLogEntryEmitter` 输出至宿主 slf4j（模块数与表规模已由 ADR 0145 进一步收敛）。
- **零冗余配置内化与默认开箱即用**：按 [ADR 0141](0141-simplify-embedded-configuration-to-flow-datasource.md)，结构性移除 `flow.server-type`、`flow.repository.type`、`flow.queue.type`、`flow.storage.type` 外部配置要求与 `ServerCommandValidator`，统一以 `jdbc` 模块的 `@FlowDatasourceEnabled`（要求 `datasources.flow.url` 存在）激活数据库装配；内置 `NoopStorage` 兜底（宿主自定义 `StorageInterface` Bean 自动覆盖），`/flow/plugins/**` 路由默认开启（可配 `flow.http.plugins.enabled: false` 关闭）。原单 PG 运行前提与 `FlowEngineAutoStarter` 条款已由 ADR 0145 修订为 PG + Pulsar + Temporal 三件套与 0 自建常驻服务。
- **单包接入、HTTP 聚合与运行时插件发现**：按 [ADR 0140](0140-unify-http-and-runtime-plugin-discovery-in-flow.md)，将 `http` 并入根聚合包 `org.flow:flow`（默认开启条款已由 ADR 0141 修订），移除 `processor` 子模块与 `ServiceLoader` 清单机制，统一由 `PluginScanner` 基于 JDK 25 `java.lang.classfile` 在运行时自动发现内置与外部 `@Plugin` 插件（可选 `flow.plugins.scan-packages` 收窄扫描范围）。外部工程仅需声明 `implementation 'org.flow:flow:<version>'` 一个依赖。
- **校验器零污染隔离**：按 [ADR 0139](0139-isolate-flow-model-validator.md) 确立不污染宿主校验器容器的原则，并由 [ADR 0145](0145-converge-flow-to-stateless-cas-and-paas-runtime.md) 彻底取代原私有 Hibernate 方案，删除 `hibernate-validator` 与 24 个全局 `@Singleton` 校验 Bean，统一收口至纯 Java `FlowValidationService` + `FlowNodeValidator` SPI。
- **多租户隔离与去命名空间**：按 [ADR 0138](0138-remove-namespace-and-isolate-by-company.md)，彻底移除 `namespace` 业务逻辑、命名空间 ACL 及 `MAIN_TENANT` 兜底，全链路统一以宿主 `Session.getCompanyId()`（底层 `tenant_id NOT NULL`）作为多租户隔离边界；对外服务移除 `namespace` 参数并自动从 `Session` 绑定租户，历史 YAML 中的 `namespace` 字段静默忽略。
- **数据库基线与触发器保留**：按 [ADR 0137](0137-provision-postgres-schema-explicitly.md)、[ADR 0138](0138-remove-namespace-and-isolate-by-company.md) 与 [ADR 0145](0145-converge-flow-to-stateless-cas-and-paas-runtime.md)，核心运行数据库收敛为 4 张核心表（`core/src/main/resources/db/postgres/tables.sql`，零自定义类型与函数、无 `namespace` 列且 `tenant_id NOT NULL`），由业务侧统一执行建表 SQL（或显式调用 `PostgresSchema.initialize()`），移除增量升级与迁移历史机制；按 [ADR 0136](0136-retain-triggers-in-the-core-schema.md) 保留原生触发器与多条件窗口语义（表结构、Temporal 调度与流程级并发限流已由 ADR 0145 修订）。
- **公开服务、Session 与 HTTP 路由**：当前业务入口以 [ADR 0133](0133-session-aware-public-services.md)、[ADR 0134](0134-limit-session-to-user-service-entrypoints.md) 与 [ADR 0145](0145-converge-flow-to-stateless-cas-and-paas-runtime.md) 为准，`org.flow.core.services` 与 `org.flow.core.validations` 下提供 `FlowService`、`ExecutionService`、`FlowWebhookService`、`FlowCatalogService` 与 `FlowValidationService`（原有 `PluginService` 保留兼容签名并委托至 `FlowCatalogService`），采用 Java 25 与内部仓库固定版本 PaaS（`2.5.0.44-neworg`，不再本地联调）；`FlowService` 和 `ExecutionService` 的用户操作接收宿主 `Session`，异步节点通过 `FlowSessionResolver` 还原上下文。按 [ADR 0135](0135-expose-plugin-queries-through-host-paas-web.md) 与 [ADR 0140](0140-unify-http-and-runtime-plugin-discovery-in-flow.md) 聚合 `http` 模块，复用宿主 PaaS Web 与鉴权暴露 `/flow/plugins/**`。
- **模块形态与插件契约**：按 [ADR 0145](0145-converge-flow-to-stateless-cas-and-paas-runtime.md)，模块由 11 个收敛至 7 个职责模块组（共 8 个 Gradle 子模块：7 个生产/可选模块 `plugin-api`/`gen`/`jdbc`/`core`/`runtime`/`http`/`script` + 离线隔离 `tooling`；新增 `runtime`，退役 `queue`/`scheduler`/`executor`/`worker`；此前已按 [ADR 0140](0140-unify-http-and-runtime-plugin-discovery-in-flow.md) 移除 `processor` 并将 `http` 并入根聚合，按 [ADR 0142](0142-remove-indexer-and-database-log-store.md) 移除 `indexer`）。按 [ADR 0132](0132-rename-model-to-plugin-api.md)，原 `model` 更名为 `plugin-api`，公共接口、注解与枚举统一归 `org.flow.plugin.api` 及其子包；按 [ADR 0131](0131-remove-plugin-fixture.md) 移除 `plugin-fixture`，离线 Schema 导出须显式指定插件目录；按 [ADR 0129](0129-remove-tests-and-local-storage-modules.md) 移除 `tests`、`storage-local` 模块及依赖它们的测试，生产存储实现由宿主提供（无自定义 Bean 时按 ADR 0141 默认回退 `NoopStorage`）。
- **持久化归属与生成对象**：按 [ADR 0130](0130-co-locate-persistence-with-owning-modules.md)、[ADR 0142](0142-remove-indexer-and-database-log-store.md) 与 [ADR 0145](0145-converge-flow-to-stateless-cas-and-paas-runtime.md)，`jdbc` 仅提供不依赖 `core` 的数据库底层，4 表专属仓储统一收口至 `core`；按 [ADR 0127](0127-use-generated-database-objects.md) 与 [ADR 0128](0128-use-generated-tables-directly.md)，`gen` 使用内部生成器和 `JooqPojo`，存储查询直接消费生成表与字段。
- **依赖、框架与 Java 版本**：按 [ADR 0123](0123-manage-dependencies-with-version-catalog.md)、[ADR 0124](0124-scope-micronaut-dependencies-by-module.md)、[ADR 0126](0126-use-internal-micronaut.md)，外部版本由 TOML 版本目录集中管理，接入内部 Micronaut BOM 并按模块职责显式声明依赖；按 [ADR 0125](0125-use-build-selected-java-version.md)，构建遵循环境或宿主 Java 配置（当前联合构建要求 Java 25，见 ADR 0133）。
- **原生引擎基线与裁剪**：按 [ADR 0116](0116-replace-flow-root-with-kestra-sources.md)、[ADR 0121](0121-use-native-modules-directly.md)、[ADR 0122](0122-use-flow-namespace-and-configuration.md)，由固定 Kestra 原生后端源码直接组成根 Java Library 构建，统一使用 `org.flow.*`、`org.flow` 和 `flow.*`；[ADR 0117](0117-prune-kestra-product-entrypoints.md)、[ADR 0118](0118-prune-kestra-core-product-features.md)、[ADR 0119](0119-use-postgresql-only.md) 完成产品入口裁剪、核心冗余特性移除与 PostgreSQL 唯一后端收敛（[ADR 0120](0120-replace-worker-grpc-with-jdbc-queues.md) 的 JDBC 队列方案已由 ADR 0145 取代为 `paas-pulsar` 双通道）。

## 文档定位

本目录记录当前 Flow 框架的架构、模块、持久化和运行协议决策（`ADR 0114`–`ADR 0145`）。替换前的旧自研 Flow 引擎决策记录（`ADR 0001`–`ADR 0113`）已随旧工程清理并在 Git 历史归档。

阅读同一主题时按 ADR 编号和正文中的修订关系确定当前生效决策；较新的 Accepted ADR 可以修订较早决策的局部条款。当前模块总览与边界红线以 [README.md](../../README.md) 与 [DEVELOPMENT.md](../../DEVELOPMENT.md) 为准。

## 原生引擎架构决策列表（ADR 0114–0145）

- [ADR 0145](0145-converge-flow-to-stateless-cas-and-paas-runtime.md)：**Accepted**，确立对标 `pass-authx` 的框架级重构基线——11 模块收敛至 7 模块（新增 `runtime`，退役 `queue`/`scheduler`/`executor`/`worker`，0 自建常驻服务）、12 表收敛至 4 表（`flows`/`executions`/`task_outputs`/`triggers`，`bigint` UTC 毫秒时间戳 + `StringUtil.newId()`）、PG `xmin::text` 纯 CAS + 行内 `pending_actions`/`recent_event_ids` 零丢单、部分索引 + `pg_advisory_xact_lock` 流程级并发限流、PG + Pulsar + Temporal 三件套双通道（`paas-pulsar` 同步 ACK + 纯净 `temporal-sdk` 复用宿主 Bean 零 Redisson）以及彻底移除 `hibernate-validator` 与 24 个全局校验 Bean 的零污染 `FlowValidationService` + `FlowNodeValidator` SPI 架构（取代/修订 ADR 0120、0136、0137、0139、0141、0143、0144）。

- [ADR 0144](0144-remove-postgres-custom-types-and-functions.md)：**Accepted**，移除 `types.sql`、`state_type` 数据库枚举及全部自定义 PostgreSQL 函数，`tables.sql` 收敛为唯一自包含建表基线；状态列改为 `VARCHAR(32)`、时间/时长/全文索引列改为普通列由 Java 仓储写入，全文检索改用 PostgreSQL 内置函数，并删除 `locks` 无引用死列（修订 ADR 0127、0137、0142 部分条款；12 表与时间/全文列条款已由 ADR 0145 修订）。

- [ADR 0143](0143-converge-embedded-runtime-and-multi-pod-isolation.md)：**Accepted**，移除 `STANDALONE` 心跳强行复活脑裂分支、禁止 `FlowContext.shutdown()` 关闭宿主容器、移除全局监控侵入，合并 `SystemWorker` 至 `WorkerAgent`（角色收敛为 3 类），并清理 `ServerType`/`ServerInstance.Type`/`MaintenanceService`/`EditionProvider`、重复配置、`SDK` 与在线 Maven 插件下载器（修订 ADR 0141、0142 部分条款）。

- [ADR 0142](0142-remove-indexer-and-database-log-store.md)：**Accepted**，移除 `indexer` 模块、`Indexer` 角色、日志队列、`logs` 表与 `LogDataStoreInterface` / `ExecutionLogService` / `errorLogs()` / `PurgeLogs`，运行日志统一由 `ForwardAppender` 与 `Slf4jLogEntryEmitter` 输出至宿主 slf4j，核心数据库收敛为 12 张表（修订 ADR 0130、0137、0140、0141 部分条款）。
- [ADR 0141](0141-simplify-embedded-configuration-to-flow-datasource.md)：**Accepted**，从结构上移除 `flow.server-type`、`flow.repository.type`、`flow.queue.type`、`flow.storage.type` 外部配置与 `ServerCommandValidator`，统一以 `@FlowDatasourceEnabled`（`datasources.flow.url`）激活 PostgreSQL 后端与内嵌引擎，内置默认 `NoopStorage`、自动启动 `FlowEngineAutoStarter`（不自动建表）及默认开启 `/flow/plugins/**` 路由（修订 ADR 0129、0135、0140 部分条款）。
- [ADR 0140](0140-unify-http-and-runtime-plugin-discovery-in-flow.md)：**Accepted**，将 `http` 并入根聚合包 `org.flow:flow`，移除 `processor` 子模块与 `ServiceLoader` 插件清单路径，统一改为运行时 `@Plugin` 字节码发现，外部工程只需引入单一依赖（修订 ADR 0132、0135 部分条款）。

- [ADR 0139](0139-isolate-flow-model-validator.md)：**Accepted**，移除 `micronaut-hibernate-validator` 与全局 `@Replaces` 校验器 Bean，在 `ModelValidator` 内封装 Flow 私有 Hibernate Validator，消除对宿主容器校验器的污染。
- [ADR 0138](0138-remove-namespace-and-isolate-by-company.md)：**Accepted**，移除 `namespace` 全部业务逻辑、命名空间 ACL 及 `MAIN_TENANT` 兜底，统一按上下文 `companyId`（`tenant_id NOT NULL`）隔离多租户，YAML 废弃 `namespace` 字段静默忽略。
- [ADR 0137](0137-provision-postgres-schema-explicitly.md)：**Accepted**，宿主显式初始化 PostgreSQL，核心运行数据库收敛为 13 张表，移除升级机制与专属迁移资源（修订 ADR 0122、0127、0130、0136 的迁移升级条款）。
- [ADR 0136](0136-retain-triggers-in-the-core-schema.md)：**Accepted**，清理退役业务表与状态，保留原生触发器和多条件窗口（其中升级部分已由 ADR 0137 修订）。
- [ADR 0135](0135-expose-plugin-queries-through-host-paas-web.md)：**Accepted**，新增可选 `http` 模块，由 Flow 持有插件 HTTP 路由和契约并复用宿主 PaaS Web 与鉴权。
- [ADR 0134](0134-limit-session-to-user-service-entrypoints.md)：**Accepted**，定义与执行的用户操作使用宿主 Session，插件查询直接读取全局目录，异步执行消费命令与操作者标识，应用开关由宿主管理（修订 ADR 0133 部分条款）。
- [ADR 0133](0133-session-aware-public-services.md)：**Accepted**，原有公开 Service 直接接收宿主 Session，不增加同名委托层；采用 Java 25 与本地 PaaS `pass-2.0-neworg` 联合构建。
- [ADR 0132](0132-rename-model-to-plugin-api.md)：**Accepted**，`model` 更名为 `plugin-api`，统一插件 API 包名与 SPI 注册路径。
- [ADR 0131](0131-remove-plugin-fixture.md)：**Accepted**，移除 `plugin-fixture`，离线 Schema 导出显式指定插件目录。
- [ADR 0130](0130-co-locate-persistence-with-owning-modules.md)：**Accepted**，保留无 `core` 依赖的 `jdbc` 底层，专属持久化归所属能力模块；删除 `queue-jdbc`、`jdbc-postgres`，保留 `script`。
- [ADR 0129](0129-remove-tests-and-local-storage-modules.md)：**Accepted**，移除 `tests`、`storage-local` 及依赖它们的测试，保留存储 SPI，由宿主提供生产存储实现。
- [ADR 0128](0128-use-generated-tables-directly.md)：**Accepted**，存储查询直接使用生成表和字段，移除元数据复制与手写字段兜底。
- [ADR 0127](0127-use-generated-database-objects.md)：**Accepted**，引入 `gen` 与内部 jOOQ 生成器/`JooqPojo`，允许必要 PaaS 依赖，保留原生 JSONB 和 JDBC 队列协议（修订 ADR 0126 的无 PaaS 和官方 jOOQ 条款）。
- [ADR 0126](0126-use-internal-micronaut.md)：**Accepted**，接入内部 Micronaut 仓库与 BOM、按模块显式声明框架依赖（局部条款已由 ADR 0127、0133 修订）。
- [ADR 0125](0125-use-build-selected-java-version.md)：**Accepted**，不在构建脚本中硬编码 Java toolchain，遵循构建选择的 JDK（当前联合构建下限由 ADR 0133 更新为 Java 25）。
- [ADR 0124](0124-scope-micronaut-dependencies-by-module.md)：**Accepted**，按模块职责声明 Micronaut 库、处理器和测试依赖，不再全局继承整组框架（框架来源由 ADR 0126 修订）。
- [ADR 0123](0123-manage-dependencies-with-version-catalog.md)：**Accepted**，采用 TOML 版本目录并移除独立 `platform` 模块。
- [ADR 0122](0122-use-flow-namespace-and-configuration.md)：**Accepted**，统一 `org.flow.*` 包名、`org.flow` 制品坐标和 `flow.*` 配置前缀。
- [ADR 0121](0121-use-native-modules-directly.md)：**Accepted**，移除 `embedded`，职责归原生模块；根 Java Library 聚合运行依赖供同一应用直接调用。
- [ADR 0120](0120-replace-worker-grpc-with-jdbc-queues.md)：**Accepted**，Worker 直接使用 JDBC 队列原子领取与回传结果，移除 gRPC 与 Worker Controller。
- [ADR 0119](0119-use-postgresql-only.md)：**Accepted**，删除 H2/memory 后端及多方言处理，生产和测试数据库统一为 PostgreSQL。
- [ADR 0118](0118-prune-kestra-core-product-features.md)：**Accepted**，移除 AI/MCP、Dashboard、匿名上报、自动安装和 Docker，保留核心执行、JDBC、调度、通用扩展与三根 Schema 导出。
- [ADR 0117](0117-prune-kestra-product-entrypoints.md)：**Accepted**，提取离线 Schema 工具，移除 CLI、WebServer 和 MySQL 后端。
- [ADR 0116](0116-replace-flow-root-with-kestra-sources.md)：**Accepted**，完整备份旧工程，以固定 Kestra 原生源码直接替换根项目。
- [ADR 0115](0115-migrate-kestra-core-before-business.md)：**Accepted**，先完成固定上游核心、扩展、具名数据源 JDBC 队列与导出迁移，再接入业务能力。
- [ADR 0114](0114-evaluate-kestra-as-embedded-cses-engine.md)：前期选型研究，评估 Kestra 作为嵌入式引擎的功能相似度、同 JVM 边界与改造范围。
