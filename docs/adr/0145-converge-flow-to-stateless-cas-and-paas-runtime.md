# ADR 0145 收敛 Flow 为无锁纯 CAS 状态机与 PaaS 协同编排框架

## 状态

Accepted。本 ADR 确立 Flow 框架级重构的架构基线，明确取代或修订 ADR 0120、0136、0137、0139、0141、0143、0144 的相关条款；继续维持 ADR 0119（PostgreSQL 唯一数据库）、ADR 0137（由宿主显式初始化 DDL、不引入增量迁移器）、ADR 0138（按 `companyId`/`tenant_id` 隔离多租户、去 `namespace`）、ADR 0140（单包聚合与运行时 `@Plugin` 发现）、ADR 0142（运行日志走 slf4j、无 `logs` 表）及 ADR 0144（零 PostgreSQL 自定义类型与自定义函数）的既定边界。

## 背景

经过 ADR 0116–0144 的渐进式收敛，Flow 已裁剪为嵌入宿主进程的单包 Java Library，但其运行内核仍保留上游 Kestra“独立多服务编排产品”的底层结构：进程内常驻 3 类自建服务角色（`Executor`/`Worker`/`Scheduler`）、12 张核心表、基于 PostgreSQL 轮询与悲观行锁的 JDBC 队列及心跳选主/VNodes 分片机制，并私下依赖 `hibernate-validator` 与 24 个全局 `@Singleton` 校验 Bean。随着宿主平台（如 `cses`）全面具备 `paas-pulsar`、`paas-temporal` 与 `paas-session` 基础设施，且上游 **155 条业务编排与验收规格**（[`docs/01-scenarios.md`](../01-scenarios.md)，覆盖 `DEF`/`RUN`/`CTL`/`CMB`/`CON`/`INT`/`ERR`/`TRG`/`SEC`/`REC` 10 个域与 4 项全局不变式）正式冻结，旧内核暴露出五类结构性瓶颈：

1. **多服务常驻与数据库轮询负担**：每个宿主 Pod 维护多套心跳线程、VNode 协调与 JDBC 队列高频轮询，空载持续消耗数据库 QPS 且在多 Pod 故障切换与高扇出并发下易发生行锁争用。
2. **核心编排与公开控制语义缺口**：并行/依赖图子失败推进、流程级并发实例限流、启动前检查与 16 类非文件输入统一解析、公开控制入口同步拒绝非法操作、自定义实例编号企业内唯一隔离以及宿主侧同步回调唤醒等冻结规格无法在旧有异步队列与 12 表骨架上简洁闭环。
3. **跨层类型与表结构割裂**：上游残留的 `TIMESTAMPTZ`/UUID 风格与项目 [`DEVELOPMENT.md`](../../DEVELOPMENT.md) 及全局 `development-java` 规范（`bigint` UTC 毫秒时间戳、`StringUtil.newId()`）不一致；`queues`、`service_instance`、`worker_job_running`、`executordelayed`、`locks`、`settings` 等运行态表与独立的 `execution_outputs`、`multipleconditions` 造成维护冗余。
4. **校验器容器污染与退化风险**：ADR 0139 虽将 Hibernate Validator 私有化到 `ModelValidator`，但 `org.hibernate.validator:hibernate-validator` 仍留在运行时 classpath 存在 `ValidationProvider` SPI 与 EL 冲突风险，且 24 个 `@Singleton` `ConstraintValidator` Bean 持续注册进宿主 `ApplicationContext`。
5. **定位需对标 `pass-authx`**：Flow 应当成为职责纯粹的流程编排与执行框架——100% 持有编排语义、无锁状态机与业务 SPI，将中转投递、定时与长延迟基础设施完全交给 PaaS 双通道。

## 选项

1. **在现行 3 服务 + 12 表 + JDBC 队列内核上继续打补丁**：补齐并发限流表、同步校验与局部状态机修复。缺点：无法消除 JDBC 高频轮询、悲观行锁与多 Pod 心跳复杂性，也无法彻底解决 `hibernate-validator` 依赖残留与表结构膨胀。
2. **框架级收敛至无锁纯 CAS 4 表状态机 + `runtime` 双通道 + 零污染纯 Java 校验管线**（依据 [`docs/02-design.md`](../02-design.md)）：将模块收敛至 7 个职责纯粹模块组、数据库收敛至 4 张核心表、运行角色清零（0 自建常驻服务），全面切换 PG + Pulsar + Temporal 三件套，并彻底移除 `hibernate-validator` 与全局校验 Bean。采用。

## 决定

### 1. 模块收敛与 0 自建常驻服务

- **11 模块收敛至 7 个职责模块组（8 个 Gradle 子模块）**：原 11 个注册子模块收敛为 7 个生产/可选模块（`plugin-api`、`gen`、`jdbc`、`core`、`runtime`、`http`、`script`）加 1 个保持离线隔离、不进入根生产依赖的 `tooling`（对应 `02-design.md` 7 项职责模块组）：
  - **新增 `runtime`**：外部基础设施防腐层（Adapter，包名 `org.flow.runtime.*`），实现 `FlowTransportPort` 与 `FlowTimerPort`，不含任何业务编排语义。
  - **退役 4 个模块**：删除 `queue/`、`scheduler/`、`executor/`、`worker/`（原状态机推进与单任务执行语义重写并收口至 `core`）。
  - **保留模块边界**：`plugin-api`（零 Micronaut 依赖，新增统一异常 `FlowNodeException`）、`gen`（4 表 `jooq-paas` 生成物）、`jdbc`（`datasources.flow`、`@FlowDatasourceEnabled`、`JooqDSLContextWrapper`，删除强制关闭 `pulsar.consumer.enabled=false` 的历史兜底）、`core`（领域模型、无锁状态机 `FlowAdvanceEngine`、单节点执行器 `FlowTaskRunner`、启动协调器 `ExecutionStartCoordinator`、公开门面 `FlowService`/`ExecutionService`/`FlowWebhookService`/`FlowCatalogService`/`FlowValidationService`、端口接口 `FlowTransportPort`/`FlowTimerPort`、宿主 SPI 与 4 表 `jooq-paas` 仓储）、`http`（插件目录/Schema/静态预校验/轨迹查询，保留 `flow.http.plugins.enabled` 开关）、`script`（可选脚本基类）及离线 `tooling`（Schema 导出）。
- **0 自建常驻服务**：彻底退役 `FlowEngine`、`FlowEngineAutoStarter`、`ServiceRegistry`、`ServiceLivenessManager`、`DefaultServiceLivenessCoordinator`、`VNodeController`、`QueuePoller`、`JdbcQueueCleaner`。
- **业务胶水下沉与极薄宿主 SPI**：`FlowNodeContext`（原生 `@Inject` + 自动防缓存串值渲染 + 幂等键）、`FlowNodeException`、`FlowCatalogService`、`FlowValidationService`、`ExecutionService.findNodeTraces` 下沉至 `flow` 框架；宿主最多仅需提供 3 个极薄 SPI：`FlowSessionResolver<S, U>`、`FlowNodeValidator`（按需）与 `StorageInterface`（默认 `NoopStorage`）。

### 2. 4 表存储收敛、纯 CAS 零丢单与流程级并发限流

- **12 表收敛至 4 表**：唯一自包含 DDL `core/src/main/resources/db/postgres/tables.sql` 收敛为 4 张核心表，退役其余 8 张表（`queues`、`service_instance`、`worker_job_running`、`executordelayed`、`locks`、`settings`、`execution_outputs`、`multipleconditions`）：
  - `flows`：主键 `tenantId_flowId_revision`，业务 `revision` 递增兼作人工编辑乐观锁（不采用 `xmin`，避免 `VACUUM FREEZE` 跨分钟误报）；配合部分索引 `(tenant_id, id, revision DESC) WHERE deleted = false AND draft = false` 支撑默认跳过草稿的高频查询。
  - `executions`：主键 `tenantId_executionId`（自定义实例编号按企业内唯一隔离），合并流程级终态输出列 `outputs`（PG TOAST 自动剥离），设置物理参数 `WITH (fillfactor = 75)` 优化页内 HOT Update；新增 `kind`（`NORMAL`/`SUBFLOW`/`LOOP`）、`parent_execution_id`、`original_execution_id`、`parent_task_run_id`、`queued_seq`、`awaiting_caller`、`pending_actions`、`recent_event_ids`。
  - `task_outputs`：主键 `tenantId_taskRunId_attempt`，记录每个 `attempt` 的产出与结果状态，防重试/轮询误短路并消除表达式读取 `O(N^2)` 与轨迹详情 N+1。
  - `triggers`：多态合表，主键 `tenantId_flowId_triggerId_recordType_windowKey`，通过 `record_type`（`CONFIG` / `WINDOW`）统一承载触发器配置快照与同企业多上游汇聚窗口（合并原 `multipleconditions`）。
- **统一时间与 ID 协议**：全表时间列全面采用 `bigint` UTC 毫秒时间戳（Java `long`/`Long`），统一采用 `StringUtil.newId()` 生成业务 ID 与 Java `record` 静态 `from(...)` 工厂，对齐 [`DEVELOPMENT.md`](../../DEVELOPMENT.md) 与全局 `development-java` 规范。继续坚持零 PostgreSQL 自定义类型与自定义函数。
- **PostgreSQL `xmin::text` 纯 CAS + 行内 `pending_actions` / `recent_event_ids` 零丢单**：
  - 持久化并发凭据与领域对象解耦：`ExecutionEnvelope` 封装 `Execution`、`Snapshot(xmin)`、`pending_actions`（按 `eventId` 分键的待发动作映射）与 `recent_event_ids`（最近 32 条已完结事件去重窗），`xmin` 绝不进入领域模型或对外契约。
  - 推进与控制采用四步零丢单协议：`Step 1` 无锁读并按 `WHERE xmin::text = ?` 原子落盘新状态及 `pending_actions[eventId]` → `Step 2` 同步发送全部外发动作 → `Step 3` CAS 销账并将 `eventId` 移入 `recent_event_ids` → `Step 4` 同步 ACK。配合 `INDEX (updated_at) WHERE pending_actions <> '{}'::jsonb` 空部分索引兜底同步入口 CAS 后发消息前崩溃（C2）窗口，覆盖全链路 C1–C9 崩溃故障树 100% 自动续跑。
  - 公开控制入口（`create`/`pause`/`resume`/`kill`/`restart`/`replay`）执行同步无锁读 + 业务状态前置校验 + 同步 `xmin` CAS 落库过渡态，非法状态、越权访问、企业内重号或并发重复恢复当场同步拒绝抛异常。
- **流程级并发限流（零新表）**：基于 `executions` 活跃态部分索引（`state_current IN ('CREATED','RUNNING','PAUSED','RESTARTED','RETRYING','KILLING')`）、排队部分索引（`state_current = 'QUEUED'`, `queued_seq ASC`）与短事务内的 `pg_advisory_xact_lock(tenantId:flowId)` 原子完成占槽（支持 `QUEUE`/`CANCEL`/`FAIL` 与排队中途终止）及终态释放出队；无限流流程零锁开销。
- **DBChange 隔离与数据源复用**：4 张表加入 `table.db-change.event.exclude`；默认独立 `@Named("flow") DSLContext`，同时支持配置 `flow.datasource.name: default` + `schema: flow` 同库异 Schema 复用宿主连接池。

### 3. 运行前提与 PaaS 双通道（PG + Pulsar + Temporal 三件套）

- **运行前提升级**：生产部署与集成验证前提由“单 PostgreSQL”升级为 **PostgreSQL + Pulsar + Temporal 三件套**（单元测试继续通过纯内存 `InMemoryFlowTransport` / `InMemoryFlowTimer` 替身执行）。
- **Pulsar 通道（复用 `paas-pulsar`，消费端自管同步 ACK，零跨仓改造）**：
  - 发送端复用 `paas-pulsar` 的 `PulsarFactory` / `Pulsar<T>`（`sendWithKey`、`sendAtTime`、`JacksonSchema`、自动 `${app}_` 前缀与 OTel Trace）。
  - 消费端在 `runtime` 内直接注入 `paas-pulsar` 已装配的原生 `PulsarClient`，自行实现强一致同步 `consumer.acknowledge(message)`、`ackTimeout`、`receiverQueueSize` 与 `ShutdownEvent` 优雅停机等待，无需跨仓修改和发布 `paas`。
  - 划分 3 个核心业务 Topic 与 1 个独立配置同步 Topic：`flow_advance`（`Key_Shared`，Key=`tenantId:executionId`，同步 ACK）、`flow_task`（`Shared`，Key=`tenantId:taskRunId:attempt`，同步 ACK，硬性约束 `ackTimeout >= maxAllowedTaskTimeout + 60s`）、`flow_control`（每 Pod 独立 `Exclusive`，停机删订阅，承载 `KILL` 广播与 `awaitingCaller == true` 的 `EXECUTION_TERMINATED` 跨 Pod 同步回调唤醒），以及独立低频消费的 `flow_cron_sync`（承载 `CRON_SYNC`，不阻塞热路径）；单企业防吵闹邻居改走 `sendAtTime` 延后投递，严禁 NACK 误踢 DLQ。
- **Temporal 通道（纯净 `io.temporal:temporal-sdk` + 自动复用宿主 Bean，零 Redisson）**：
  - `runtime` **仅引入纯净 `io.temporal:temporal-sdk`**，严禁引入带 Redisson 与 `temporal_schedule` 表的 `org.paas:paas-temporal`；在根 `build.gradle` 的 `verifyRuntimeIsolation` 中拉黑 `org.redisson` 并放行 `io.temporal`。
  - 自动 `@Inject` 复用宿主 `paas-temporal` 装配的 `WorkflowClient`、`ScheduleClient` Bean，并在内部托管 Flow 专属私有 `WorkerFactory`；在未装配 `paas-temporal` 的环境或独立压测容器中由 `@Requires(missingBeans = ...)` 按 `temporal.uri` 自动创建兜底 Bean，并通过 `ShutdownEvent` 优雅关闭 Flow 注册的 Worker。
  - ≤ 30s 短退避重试走 Pulsar `sendAtTime`；> 30s 长延迟、`Sleep`、`Pause(pauseDuration)`、延迟 `Subflow` 与 `ScheduleOnDates` 映射至 `FlowDelayWorkflow`；`Schedule`（Cron）交由 Temporal `ScheduleClient` 管理。

### 4. 零污染验证器架构（对标 `pass-auth`）

- **彻底移除 `hibernate-validator` 与全局校验 Bean**：
  - 从 `gradle/libs.versions.toml` 与 `core/build.gradle` 删除 `org.hibernate.validator:hibernate-validator` 及 `ModelValidator`；根 `build.gradle` 的 `verifyRuntimeIsolation` **同时禁止 `io.micronaut.beanvalidation:micronaut-hibernate-validator` 与 `org.hibernate.validator:hibernate-validator`**。
  - 剥离原 24 个 `core/validations/validator/*` 类上的 `@Singleton` 与 `ConstraintValidator` 注册，确保宿主 `ApplicationContext` 对 `Validator`、`ValidatorFactory`、`ConstraintValidator`、`ValueExtractor`、`ParameterNameProvider` 做到 **0 新增、0 替换**。
- **双层统一校验管线**：
  - 字段级基础约束继续保留标准 Jakarta 注解（`@NotNull`/`@NotBlank`/`@NotEmpty`/`@Min`/`@Positive`/`@PositiveOrZero`/`@Size`/`@Pattern`/`@Digits`/`@AssertTrue`/`@Null`/`@Valid`）与 Flow 标量注解（`@DurationMin`/`@DurationMax`/`@TimezoneId`/`@Regex`/`@SafeRegexValidation`/`@Rfc1123Label`/`@JsonString`/`@DateFormat`/`@NoSystemLabelValidation`），100% 兼容 `tooling` 的 `jsonschema-module-jakarta-validation` 自动导出前端 Schema。
  - 入口命令由宿主 Micronaut 原生 `@Introspected` + `DefaultValidator` 校验；模型对象树、外部插件（含未标注 `@Introspected` 的第三方插件）、`Property<T>` 静态值解包与动态表达式跳过、修复 `@DurationMin` 参数退化以及原 13 类跨字段/结构规则（重名步骤/触发器、禁止自递归、DAG 环路与孤立依赖、输入依赖图、声明默认值类型、`Switch`/`Schedule`/`FlowTrigger`/`Webhook`/`Window` 合法性、`targetFlowId` 防篡改）全部收口至纯 Java `FlowValidationService` + `FlowNodeValidator` SPI。
- **强化隔离守卫**：`ValidatorIsolationTest` 新增断言宿主容器内全部 `io.micronaut.validation.validator.constraints.ConstraintValidator` 与 `jakarta.validation.ConstraintValidator` Bean 集合中不包含任何 `org.flow.*` 类。

## 取代与修订关系

| 既有 ADR | 关系 | 取代/修订条款说明 |
| --- | --- | --- |
| [ADR 0120](0120-replace-worker-grpc-with-jdbc-queues.md) | **取代** | 彻底退役 Worker JDBC 队列领取（`FOR UPDATE SKIP LOCKED`）、`queues`/`worker_job_running` 与 JDBC Broadcast，全面替换为 `paas-pulsar` 3 Topic 同步 ACK 通道与 `task_outputs(attempt)` 幂等回执。 |
| [ADR 0136](0136-retain-triggers-in-the-core-schema.md) | **修订** | 退役 `multipleconditions`/`executordelayed`/`queues`/`locks`/`settings`/`service_instance`/`worker_job_running`/`execution_outputs` 独立表与自建 `Scheduler` 轮询；多上游窗口合入 `triggers(record_type='WINDOW')`，定时/长延迟交由 Temporal；推翻“摘除流程级并发准入”的决定，以部分索引 + `pg_advisory_xact_lock` 重新承接 `CON-01`~`07` 并发限流。 |
| [ADR 0137](0137-provision-postgres-schema-explicitly.md) | **修订** | 核心运行 schema 从 13 表（后经 ADR 0142 减至 12 表）收敛为 4 张核心表（`flows`/`executions`/`task_outputs`/`triggers`）；继续维持由业务侧显式执行基线 SQL、不提供增量升级与迁移历史机制的边界。 |
| [ADR 0139](0139-isolate-flow-model-validator.md) | **取代** | 放弃在 `ModelValidator` 内私有封装 `hibernate-validator` 的过渡隔离方案，彻底删除 `hibernate-validator` 依赖与 24 个 `@Singleton` 全局校验 Bean，全面收口至纯 Java `FlowValidationService` + `FlowNodeValidator` SPI。 |
| [ADR 0141](0141-simplify-embedded-configuration-to-flow-datasource.md) | **修订** | 运行前提由“仅需 `datasources.flow` 的单 PostgreSQL”升级为“PG + Pulsar + Temporal 三件套”；退役 `FlowEngine` 与 `FlowEngineAutoStarter`；删除 `jdbc` 强制关闭 `pulsar.consumer.enabled=false` 兜底；继续保留 `@FlowDatasourceEnabled`、内置默认 `NoopStorage` 与 `/flow/plugins/**` 默认开启开关。 |
| [ADR 0143](0143-converge-embedded-runtime-and-multi-pod-isolation.md) | **取代/修订** | 彻底退役 `Executor`/`Worker`/`Scheduler` 3 类常驻运行角色与 `ServiceRegistry`/`ServiceLivenessManager` 心跳失活机制，实现 0 自建常驻服务；继续坚持禁止关闭宿主 `ApplicationContext` 与零全局监控侵入原则。 |
| [ADR 0144](0144-remove-postgres-custom-types-and-functions.md) | **修订** | 修订 12 表基线、时间列 `TIMESTAMPTZ`、生成列 `executions.state_current` 及全文检索列 `fulltext`/GIN 索引条款，统一改为 4 表 + `bigint` UTC 毫秒普通物理列 + `StringUtil.newId()`；继续维持零自定义类型、零自定义函数、单一自包含 `tables.sql` 的原则。 |

## 权衡与代价

1. **强绑定 PG + Pulsar + Temporal 三件套**：彻底消灭自建 JDBC 轮询、心跳巡检与多 Pod 脑裂，空载 PG 0 QPS；明确接受宿主生产部署及集成压测门禁（G1–G3）必须同时具备 PG + Pulsar + Temporal，不再支持纯 PG 零中间件开箱模式。
2. **纯 CAS 行内 `pending_actions` + `recent_event_ids`（4 表方案）**：避免维护额外暂存/Outbox 表并彻底根治多事件覆盖丢动作；明确接受有下游派发的步骤对 `executions` 产生 2 次短 CAS UPDATE（落盘与销账），由 `Key_Shared` 分片与 `fillfactor=75` HOT Update 吸收写放大。
3. **流程级并发限流采用部分索引 + `pg_advisory_xact_lock`**：以真实活跃实例数为单一事实源，物理消灭计数漂移与永久占槽，普通无限流流程零锁开销；明确接受同一限流流程极高并发创建/终态瞬间在同 `(tenantId, flowId)` 上短串行排队（事务 < 2ms）。
4. **公开控制入口同步 CAS 落库过渡态**：100% 满足同步状态拒绝与同企业重号拦截契约，消灭刚建即杀查无记录；明确接受同步入口多一次毫秒级 DB 无锁读 + CAS 写，并依赖 30s 极低频空部分索引兜底任务覆盖 C2 崩溃窗口。
5. **统一 `bigint` UTC 毫秒时间戳与 `StringUtil.newId()`**：全面消除与宿主规范的类型割裂；明确接受一次性重构模型时间/ID 字段并按 4 表重建空 schema（不提供存量原地数据迁移脚本）。
6. **`runtime` 仅依赖纯净 `io.temporal:temporal-sdk`**：零 Redis/Redisson 依赖且无需阻塞于跨仓改造 `paas-temporal`，无缝复用宿主 Bean；明确接受无 `paas-temporal` 环境需维护轻量兜底客户端工厂。
7. **彻底移除 `hibernate-validator` 与全局校验 Bean**：从物理上根除宿主校验器冲突与参数退化；明确接受在 `FlowValidationService` 内维护轻量纯 Java 字段反射校验逻辑以支持 `Property<T>` 解包与未 `@Introspected` 的外部插件。

## 后果与验证

- **分阶段演进与门禁验收**：
  - **Phase 0**：发布本 ADR，落地 4 表 `tables.sql` 并重跑 `generate-jooq.sh` 更新 `gen`，建立 `runtime` 模块骨架，移除 `hibernate-validator` 并更新 `verifyRuntimeIsolation`（拉黑 `hibernate-validator` 与 `org.redisson`，放行 `io.temporal`），通过 G0 编译、`gen` 元数据校验与运行隔离门禁。
  - **Phase 1**：落地 `ExecutionCasRepository`、`TaskOutputRepository`、`FlowValidationService`（含强化版 `ValidatorIsolationTest`）、重写 `FlowAdvanceEngine`/`ExecutionStartCoordinator`/`FlowTaskRunner` 与同步门面，通过全量内存态单测、真实 PG 核心用例与 C1–C8 崩溃注入 100% 续跑验证。
  - **Phase 2**：在 `runtime` 落地 Pulsar 3 消费者（同步 ACK）与 Temporal 延迟/Cron/指定日期适配、同企业上游触发与 `triggers(WINDOW)`、`FlowWebhookService` 跨 Pod 同步回调，彻底删除 `queue/`、`scheduler/`、`executor/`、`worker/` 4 个退役模块。
  - **Phase 3**：完成 `FlowNodeContext`/`FlowNodeException`/宿主 SPI 下沉与读路径性能优化，在真实 Docker PG + Pulsar + Temporal 环境下跑通 155 条全场景回归（G0–G2）与 G3 压测红线（首步 P95 ≤ 150ms、步间 P95 ≤ 80ms、PG 死锁 = 0、DLQ = 0）。
