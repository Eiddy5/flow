# Flow 框架级重构技术与架构设计（v3 定稿）

> **上游业务真源**：[01-scenarios.md](01-scenarios.md)（155 条已冻结原子规格，覆盖 10 个编号域与 4 项全局不变式）  
> **工程公理基线**：[DEVELOPMENT.md](../DEVELOPMENT.md)（宿主零污染、纯编排内核、租户前置、无长锁 CAS 崩溃安全、分层校验与零遗留；本设计落地为 7 模块、4 表、UTC 毫秒 `bigint`、`StringUtil.newId()` 与 `record` 静态 `from(...)` 工厂）  
> **定位**：将 `flow` 从“内嵌多服务 Kestra 裁剪体（3 服务 + 12 表 + JDBC 轮询 + 悲观行锁）”重塑为**对标 `pass-authx` 的纯粹编排与执行框架**——`flow` 100% 持有流程编排语义、无锁状态机与业务 SPI，`paas`（`paas-pulsar` + `paas-temporal` + `paas-session`）承担全部中转投递、定时与长延迟基础设施；全框架收敛至 **4 张核心表**，采用 **PostgreSQL `xmin::text` 纯 CAS + 强一致同步 ACK** 实现零行锁、零高频轮询与任意微秒崩溃 100% 续跑。

---

## 1. 输入对齐、系统边界与模块收敛

### 1.1 上游规格与变更三态承接范围

本次设计完整承接 [01-scenarios.md](01-scenarios.md) 全部 **155 条原子规格**（`DEF-01`~`10`、`RUN-01`~`16`、`CTL-01`~`35`、`CMB-01`~`37`、`CON-01`~`07`、`INT-01`~`25`、`ERR-01`~`09`、`TRG-01`~`08`、`SEC-01`~`03`、`REC-01`~`05`），并全面落实 10 项已拍板架构变更：

| 变更类型 | 变更项 | 关联规格 `<ID>` | 本次设计承接点 |
| --- | --- | --- | --- |
| **新增** | 流程级并发实例限流（排队/取消/失败/排队终止） | `CON-01`~`07`, `TRG-08`, `REC-03` | 不建新表，基于 `executions` 活跃态/排队部分索引 + `pg_advisory_xact_lock` 事务顾问锁实现 |
| **新增** | 嵌入式宿主侧外部请求回调受理入口 | `TRG-05`~`07` | 新增 `FlowWebhookService` 统一门面 + 复用 `flow_control` 跨 Pod 同步回调唤醒 |
| **变更** | 并行/依赖图子失败默认统一为「继续等待兄弟」 | `CMB-04`~`07`, `CMB-25`~`26` | 重写 `FlowAdvanceEngine` 失败推进决策流，区分 `CONTINUE`/`CANCEL`/`FAIL` 三态 |
| **变更** | 启动前检查与内置输入解析全入口强制生效 | `RUN-06`~`11`, `CTL-34`, `TRG-08` | 统一收口至 `ExecutionStartCoordinator`，手动/子流程/自动触发/回调共用一条校验链路 |
| **变更** | 公开控制入口同步拒绝非法操作 | `INT-02`~`03`, `INT-18`, `INT-21`, `INT-25` | 公开门面直接执行无锁读 + 业务校验 + 同步 `xmin` CAS 落库过渡态，非法当场抛异常 |
| **变更** | 自定义实例编号按企业内唯一隔离 | `RUN-04`, `RUN-16`, `SEC-01` | `executions.key` 升级为 `tenantId + "_" + executionId`，同企业重复同步抛冲突异常 |
| **变更** | 失败指定新版本重启保持原位复用编号 | `INT-15`, `INT-25` | 原位加载新版本校验已成功步骤结构兼容性，兼容则更新 `flow_revision` 复用原编号 |
| **变更** | 并行/循环提前退出与同步子流程终止传播 | `CMB-34`~`37`, `CTL-31`, `INT-13` | 并行非终止 `Exit` 兄弟统一中断收敛 `CANCELLED`；循环 `Exit` 穿透父执行；同步子流程 `KILLED`/`CANCELLED` 统一向上收敛 `FAILED` |
| **变更** | 集合循环保留重复元素；条件轮询退出优先 | `CTL-12`, `CTL-20`, `CMB-22` | 移除列表隐式 `.distinct()`；条件轮询最后一轮退出条件求值优先于超限失败，超限失败走自身 `errors`/`finally` |
| **变更** | 全新统一时间与 ID 协议 | 全部 `<ID>` | 全面采用 `bigint` UTC 毫秒时间戳（`long`/`Long`）+ `StringUtil.newId()` + `record` 静态 `from(...)` 工厂 |
| **变更** | 验证器彻底零污染（对标 `pass-auth`） | `DEF-03`/`05`, `RUN-06`/`07`, `CTL-24` | 移除 `hibernate-validator` 与 24 个全局 `@Singleton` 校验 Bean；字段级保留标准 Jakarta 注解（兼容 Schema 导出），结构/标量/`Property<T>` 解包与外部插件兜底全部收口至纯 Java `FlowValidationService` + `FlowNodeValidator` SPI |
| **变更** | `runtime` 零跨仓纯净依赖 | `TRG-01`/`02`, `REC-01`~`05` | Pulsar 复用 `paas-pulsar` 并在 `flow` 侧用原生 `PulsarClient` 实现同步 ACK；Temporal 仅引纯净 `io.temporal:temporal-sdk`（零 Redisson），自动复用宿主 `paas-temporal` Bean |
| **废弃** | 数据库历史日志查询与宿主文件存储验收 | Non-Goals | 延续 ADR 0142/0141，日志走 slf4j，默认 `NoopStorage`，排除文件存储场景 |

### 1.2 限界上下文、写聚合归属与模块收敛

系统划分为 **2 个核心业务边界 + 1 个 PaaS 传输防腐层**，项目注册子模块由现行 11 个收敛为 **7 个职责纯粹模块组**（按 Gradle 子模块计为 7 个生产/可选模块 + 1 个离线隔离 `tooling`，共 8 个子模块）：

| 目标模块 | 限界上下文 / 职责边界 | 写聚合归属 | 变化说明 |
| --- | --- | --- | --- |
| `plugin-api` | 插件注解（`@Plugin`/`@PluginSubGroup`/`@PluginProperty`）与统一异常 `FlowNodeException` | 无 | 零 Micronaut 依赖，新增 `FlowNodeException` |
| `gen` | 基于 `jooq-paas` 的 4 表生成对象（`Table`/`Field`/`Record`/`JooqPojo`）及离线 codegen | 无 | 按 4 张核心表重跑 `generate-jooq.sh`，移除 8 张退役表生成物 |
| `jdbc` | `datasources.flow`、`@FlowDatasourceEnabled`、`JooqDSLContextWrapper` | 无 | 删除强制关闭 `pulsar.consumer.enabled=false` 的历史兜底 |
| `core` | 领域模型、无锁状态机（`FlowAdvanceEngine`）、节点执行器（`FlowTaskRunner`）、启动协调器（`ExecutionStartCoordinator`）、公开门面（`FlowService`/`ExecutionService`/`FlowWebhookService`/`FlowCatalogService`/`FlowValidationService`）、端口接口（`FlowTransportPort`/`FlowTimerPort`）、宿主 SPI 与 4 表 `jooq-paas` 仓储 | `FlowDefinition`（`flows`）、`Execution`（`executions` + `task_outputs`）、`TriggerBinding`（`triggers`） | 吸收重构后的编排状态机与单任务执行逻辑；彻底删除 `FlowEngine`/`ServiceRegistry`/`ServiceLivenessManager` |
| `runtime` | **外部基础设施防腐层（Adapter）**：实现 `FlowTransportPort`（复用 `paas-pulsar`，基于 `PulsarClient` 实现同步强一致 ACK、`ackTimeout` 与停机等待）与 `FlowTimerPort`（仅依赖纯净 `io.temporal:temporal-sdk`，自动 `@Inject` 复用宿主 `paas-temporal` 的 `WorkflowClient`/`ScheduleClient` Bean，并在内部托管 Flow 专属私有 `WorkerFactory`，缺失时按 `temporal.uri` 自动兜底创建） | 无 | 新增极薄适配模块，零 Redisson/Redis 依赖、无需跨仓改 `paas`、不含业务编排语义 |
| `http` | 复用宿主 PaaS Web 暴露插件目录、Schema、静态预校验与执行轨迹查询 | 无 | 可配开关 `flow.http.plugins.enabled` |
| `script` / `tooling` | 可选脚本基类 / 离线 Schema 导出 | 无 | 保持可选与离线隔离 |

**跨聚合协同规则**：
- **定义 ↔ 触发同步**：`FlowService` 在同一本地事务内写 `flows` 与 `triggers`，随后通过 `FlowTransportPort` 异步投递 `CRON_SYNC` 由 `FlowTimerPort` 幂等回查 `triggers` 表同步至 Temporal。
- **父执行 ↔ 子流程 / 循环子执行**：独立 `Execution` 聚合，彼此仅通过 `parent_execution_id`、`original_execution_id`、`parent_task_run_id` 建立稳定 ID 关联；状态联动全部经 `flow_advance` 事件异步协作，绝不跨聚合加双行锁。
- **跨实例流程级并发配额**：多个同 `(tenant_id, flow_id)` 的 `Execution` 共享并发上限，不单建聚合表，通过 PG 事务级顾问锁 `pg_advisory_xact_lock` + `executions` 活跃态部分索引在同一短事务内原子完成占槽与终态释放出队。

### 1.3 写/读指令校验分工表

| 操作入口 | 入口层纯内存校验（零 DB 访问） | 应用 / 领域 / 仓储层查库与状态校验 |
| --- | --- | --- |
| `FlowService.create` / `update` / `delete` | 会话非空及 `companyId`/`actorId` 非空（`DEF-10`/`SEC-03`）；YAML 解析、`flowId` 格式、`tasks` 非空、步骤重名、DAG 环路与孤立依赖校验（`DEF-03`）；`update` 比对 `targetFlowId == parsed.id`（`DEF-05`）；强制剥离伪造租户（`DEF-09`） | 同企业唯一性冲突检测（`DEF-02`）；`update` 基于 `expectedRevision` 乐观锁比对（`DEF-04`）；宿主 `FlowNodeValidator` SPI 业务预检 |
| `ExecutionService.create` | 会话校验（`SEC-03`）；自定义 `executionId` 非空格式校验 | 查目标正式/历史/草稿版本存在且未禁用未删除（`RUN-01`~`05`）；非法草稿拒绝（`RUN-03`）；`FlowInputOutput` 16 类已声明非文件输入解析与必填/枚举校验，未声明的调用方传入入参原样保留透传（`RUN-06`~`07`）；`Check` 前检求值按优先级裁决（`RUN-08`~`11`）；同企业自定义编号查重（`RUN-16`）；并发限流占槽判定（`CON-01`~`07`） |
| `ExecutionService.pause` / `resume` / `restart` / `replay` / `kill` | 会话校验（`SEC-03`）；入参非空校验 | 按 `(tenantId, executionId)` 加载快照（越权/不存在同步抛异常 `SEC-02`）；同步状态前置校验（`pause` 仅 `RUNNING`；`resume` 仅 `PAUSED` + 目标 `TaskRun` 为 `PAUSED` + `onResume` 输入校验；`restart` 仅 `FAILED` + 新版本结构兼容性校验；`INT-01`~`03`/`15`/`18`/`21`/`25`）；并发 CAS 写入过渡态 |
| `FlowWebhookService.handle` | 路径/请求体/凭证格式非空校验 | 查同企业启用非草稿正式版本及对应 Webhook 触发配置 + 常量时间凭证比对（`TRG-07`）；复用 `ExecutionStartCoordinator` 完成输入解析、前检与并发限流（`TRG-05`/`06`/`08`） |

### 1.4 宿主影响面与 SPI 契约

- **业务胶水下沉至 `flow` 框架**：`FlowNodeContext`（原生 Micronaut `@Inject` + 自动防缓存串值渲染 `render` + 幂等键 `idempotencyKey`）、`FlowNodeException`（区分业务永久错与瞬时可重试错）、`FlowCatalogService`、`FlowValidationService`、`ExecutionService.findNodeTraces`。
- **宿主仅需提供最多 3 个极薄 SPI**：
  1. `FlowSessionResolver<S, U>`：异步节点执行时按 `(tenantId, actorId, labels)` 还原宿主完整 Session；
  2. `FlowNodeValidator`（按需）：业务域保存/发布前存在性校验；
  3. `StorageInterface`（已有，默认 `NoopStorage`）。

### 1.5 零污染验证器架构（对标 `pass-auth`，彻底根治宿主 `cses` 冲突）

针对此前在宿主 `cses` 中出现的校验器替换、参数退化与全局 Bean 污染问题，本次重构在 ADR 0139 基础上进一步彻底治本：

1. **彻底移除 `hibernate-validator` 与全局校验 Bean**：
   - 从 `gradle/libs.versions.toml` 和 `core/build.gradle` 删除 `org.hibernate.validator:hibernate-validator`，并在根 `build.gradle` 的 `verifyRuntimeIsolation` 中**同时禁止 `micronaut-hibernate-validator` 与 `org.hibernate.validator:hibernate-validator`**，彻底消除 `ValidationProvider` SPI 冲突与版本/EL 冲突。
   - 剥离原 24 个 `core/validations/validator/*` 类上的 `@Singleton` 与 `io.micronaut.validation.validator.constraints.ConstraintValidator`，使宿主 `ApplicationContext` 对 `Validator`、`ValidatorFactory`、`ConstraintValidator`、`ValueExtractor`、`ParameterNameProvider` 做到 **0 新增、0 替换**。
2. **双层统一校验架构**：
   - **字段级基础约束（保留标准注解声明）**：入口命令与 `@Plugin` 业务节点继续使用标准 Jakarta 注解（`@NotNull`/`@NotBlank`/`@NotEmpty`/`@Min`/`@Positive`/`@PositiveOrZero`/`@Size`/`@Pattern`/`@Digits`/`@AssertTrue`/`@Null`/`@Valid`）及 Flow 标量注解（`@DurationMin`/`@DurationMax`/`@TimezoneId`/`@Regex`/`@SafeRegexValidation`/`@Rfc1123Label`/`@JsonString`/`@DateFormat`/`@NoSystemLabelValidation`），零开发学习成本，且 100% 兼容 `tooling` 的 `jsonschema-module-jakarta-validation` 自动导出前端 Schema。入口命令由宿主 Micronaut 原生 `@Introspected` + `DefaultValidator` 校验；模型对象树与外部插件（含未标注 `@Introspected` 的第三方插件 JAR 以及 `Property<T>` 静态值解包与动态表达式跳过）由 `FlowValidationService` 统一遍历执行，不再依赖 Hibernate Validator，并修复现行 `@DurationMin` 参数退化缺陷。
   - **结构级 / 跨字段 / 业务域规则（纯 Java 管线）**：原 13 类跨字段/结构校验（重名步骤/触发器、禁止自递归、DAG 成环与孤立依赖、输入依赖图、声明默认值类型、`Switch`/`Schedule`/`FlowTrigger`/`Webhook`/`Window` 结构合法性、`targetFlowId` 防篡改）全部收口为 `FlowValidationService` 内的纯 Java 规则链；宿主业务域通过实现 `FlowNodeValidator` SPI 挂入同一管线。
3. **自动化隔离守卫**：
   - 强化 `ValidatorIsolationTest`：除断言宿主默认 `DefaultValidator`/`DefaultValidatorFactory` 未被替换外，新增断言宿主容器内所有 `io.micronaut.validation.validator.constraints.ConstraintValidator` 与 `jakarta.validation.ConstraintValidator` Bean 集合中**不包含任何 `org.flow.*` 类**。

---

## 2. 双视角类图、状态机图与关键决策流

### 2.1 领域模型与持久化凭据分离类图

```mermaid
classDiagram
    class FlowDefinition {
        <<AggregateRoot>>
        +String tenantId
        +String flowId
        +int revision "业务递增版本 (人工编辑乐观锁)"
        +String sourceYaml
        +boolean draft
        +boolean disabled
        +boolean deleted
        +ConcurrencyPolicy concurrency
        +List~CheckRule~ checks
        +List~Task~ tasks
        +List~Task~ errors
        +List~Task~ finallyTasks
        +List~Task~ afterExecution
        +RetryPolicy retry
        +List~TriggerDef~ triggers
        +long updatedAt
    }

    class Execution {
        <<AggregateRoot>>
        +String id "StringUtil.newId() 或企业内自定义编号"
        +String tenantId
        +String flowId
        +int flowRevision
        +ExecutionKind kind "NORMAL / SUBFLOW / LOOP"
        +String parentExecutionId "直接父/重放来源"
        +String originalExecutionId "最初源实例"
        +String parentTaskRunId
        +LoopRunMeta loopRun "多层循环祖先栈"
        +State state
        +Map inputs
        +Map variables
        +Map outputs "终态1:1流程级输出"
        +List~TaskRun~ taskRunList
        +Long queuedSeq "排队序号"
        +boolean awaitingCaller "同步回调等待标记"
        +long startDate
        +Long endDate
    }

    class TaskRun {
        <<Entity>>
        +String id
        +String taskId
        +String parentTaskRunId
        +State state
        +int latestAttempt
        +String activeDelayId "Temporal 防重名挂起ID"
        +List~TaskRunAttempt~ attempts
    }

    class Snapshot {
        <<ConcurrencyCredential>>
        +String xmin "PG 隐藏列 xmin::text (不进领域对象/不外泄)"
    }

    class ExecutionEnvelope {
        <<PersistenceSnapshot>>
        +Execution execution
        +Snapshot snapshot
        +Map~String,List~OutboundAction~~ pendingActions "按eventId分键待发动作"
        +List~String~ recentEventIds "最近32条已完结事件去重窗"
    }

    class TaskOutputReceipt {
        <<ValueObject>>
        +String tenantId
        +String executionId
        +String taskId
        +String taskRunId
        +int attempt "重试/轮询防误短路维度"
        +StateType outcomeState
        +Map values
        +String errorMessage
        +long createdAt
        +Map businessValues()
    }

    class TriggerRecord {
        <<AggregateRoot>>
        +String tenantId
        +String flowId
        +String triggerId
        +TriggerRecordType recordType "CONFIG / WINDOW"
        +String windowKey "CONFIG时为固定值"
        +String temporalScheduleId
        +boolean disabled
        +Long lastTriggeredAt
        +Long windowExpireAt
        +Map statePayload
    }

    class FlowNodeContext {
        <<DomainSupport>>
        +String tenantId()
        +String actorId()
        +String executionId()
        +String taskRunId()
        +int attempt()
        +String idempotencyKey(String action)
        +String taskRunIdempotencyKey(String action)
        +T render(Property~T~ prop)
        +Optional~Object~ hostSession()
    }

    FlowDefinition "1" --> "*" Execution : spawns
    FlowDefinition "1" --> "*" TriggerRecord : configures
    ExecutionEnvelope "1" *-- "1" Execution : wraps
    ExecutionEnvelope "1" *-- "1" Snapshot : carries xmin
    Execution "1" *-- "*" TaskRun : contains
    TaskRun "1" o-- "*" TaskOutputReceipt : produces per attempt
    TaskRun ..> FlowNodeContext : executes with
```

### 2.2 应用入口、无锁状态机与 PaaS 通道协作类图

```mermaid
classDiagram
    class FlowService {
        <<ApplicationService>>
        +create(Session, yaml) FlowDefinition
        +update(Session, targetFlowId, expectedRev, yaml) FlowDefinition
        +delete(Session, flowId) FlowDefinition
        +findById(Session, flowId) Optional~FlowDefinition~
        +findById(Session, flowId, rev) Optional~FlowDefinition~
        +findAll(Session) List~FlowDefinition~
    }

    class ExecutionService {
        <<ApplicationService>>
        +create(Session, flowId, rev, customId, inputs) CreateResult
        +pause(Session, executionId) ControlResult
        +resume(Session, executionId, taskRunId, inputs) ResumeResult
        +kill(Session, executionId) ControlResult
        +restart(Session, executionId, newRevision) ControlResult
        +replay(Session, executionId, taskRunId, newRevision) CreateResult
        +findById(Session, executionId) Optional~Execution~
        +getOutputs(Session, executionId) Map
        +findNodeTraces(Session, executionId) List~NodeTrace~
    }

    class FlowWebhookService {
        <<ApplicationService>>
        +handle(tenantId, flowId, triggerId, key, request) WebhookResponse
    }

    class ExecutionStartCoordinator {
        <<DomainService>>
        +startSync(StartRequest) StartOutcome
        +dequeueNextOnTerminal(DSLContext, tenantId, flowId) Optional~OutboundAction~
    }

    class FlowAdvanceEngine {
        <<DomainService>>
        +advance(Execution, FlowDefinition, FlowAdvanceEvent) AdvanceResult
        +applyControl(Execution, FlowDefinition, ControlIntent) AdvanceResult
    }

    class OutboundDispatchCoordinator {
        <<ApplicationSupport>>
        +dispatchAndClearPending(tenantId, executionId, eventId, actions)
        +recoverStalePendingActions()
    }

    class FlowTaskRunner {
        <<DomainService>>
        +execute(FlowTaskDispatchEvent) TaskOutcome
        +markExecutionKilled(tenantId, executionId)
        +interruptLocal(tenantId, executionId, taskRunIds)
    }

    class ExecutionCasRepository {
        <<Repository>>
        +loadEnvelope(tenantId, executionId) Optional~ExecutionEnvelope~
        +insertIfAbsent(DSLContext, ExecutionEnvelope) boolean
        +compareAndSwap(DSLContext, ExecutionEnvelope, Snapshot expected) Optional~Snapshot~
        +countActiveForFlow(DSLContext, tenantId, flowId) int
        +lockFlowConcurrency(DSLContext, tenantId, flowId)
        +pollOldestQueued(DSLContext, tenantId, flowId) Optional~ExecutionEnvelope~
        +findOpenChildren(tenantId, parentExecutionId) List~String~
    }

    class TaskOutputRepository {
        <<Repository>>
        +findReceipt(tenantId, taskRunId, attempt) Optional~TaskOutputReceipt~
        +upsertReceipt(TaskOutputReceipt)
        +findLatestByTaskIds(tenantId, executionId, Set~String~ taskIds) Map
    }

    class TriggerRepository {
        <<Repository>>
        +upsertConfigs(DSLContext, tenantId, flowId, List~TriggerRecord~)
        +findConfig(tenantId, flowId, triggerId) Optional~TriggerRecord~
        +mergeMultiConditionWindow(DSLContext, TriggerRecord) WindowMatchResult
    }

    class FlowTransportPort {
        <<Port>>
        +publishAdvanceSync(FlowAdvanceEvent)
        +publishCronSync(CronSyncEvent)
        +publishTaskSync(FlowTaskDispatchEvent)
        +publishTaskDelayedSync(FlowTaskDispatchEvent, deliverAtMillis)
        +broadcastControlSync(FlowControlEvent)
    }

    class FlowTimerPort {
        <<Port>>
        +scheduleDelaySync(DelayRequest)
        +cancelDelaySync(workflowId)
        +syncCronSchedule(TriggerRecord)
        +syncDateTriggers(tenantId, flowId, triggerId, List~Long~ dates)
    }

    class FlowAdvancePulsarConsumer {
        <<PaaSAdapter · SyncAck>>
        +onTopicMessage(FlowAdvanceEvent) boolean
    }

    class FlowTaskPulsarConsumer {
        <<PaaSAdapter · SyncAck>>
        +onTopicMessage(FlowTaskDispatchEvent) boolean
    }

    class FlowControlPulsarConsumer {
        <<PaaSAdapter · Broadcast>>
        +onTopicMessage(FlowControlEvent) boolean
    }

    class FlowDelayWorkflowImpl {
        <<TemporalWorkflow>>
        +awaitAndWakeup(FlowDelayRequest)
    }

    FlowService --> TriggerRepository : same tx upsert
    FlowService --> FlowTransportPort : sync CRON_SYNC
    ExecutionService --> ExecutionStartCoordinator : sync create/replay
    ExecutionService --> FlowAdvanceEngine : sync pause/resume/kill/restart
    ExecutionService --> ExecutionCasRepository : sync xmin CAS
    ExecutionService --> OutboundDispatchCoordinator : dispatch + clear CAS
    FlowWebhookService --> ExecutionStartCoordinator : sync start
    FlowWebhookService --> FlowControlPulsarConsumer : await terminal Future

    ExecutionStartCoordinator --> ExecutionCasRepository : advisory lock + insert
    ExecutionStartCoordinator --> OutboundDispatchCoordinator : dispatch START

    FlowAdvancePulsarConsumer --> ExecutionCasRepository : no-lock load + CAS
    FlowAdvancePulsarConsumer --> FlowAdvanceEngine : pure memory FSM
    FlowAdvancePulsarConsumer --> ExecutionStartCoordinator : dequeue on terminal
    FlowAdvancePulsarConsumer --> TriggerRepository : upstream/multi-condition
    FlowAdvancePulsarConsumer --> OutboundDispatchCoordinator : dispatch + clear CAS

    OutboundDispatchCoordinator --> FlowTransportPort : sync publish
    OutboundDispatchCoordinator --> FlowTimerPort : sync timer/cron
    OutboundDispatchCoordinator --> ExecutionCasRepository : clear pending CAS

    FlowTaskPulsarConsumer --> FlowTaskRunner : execute
    FlowTaskRunner --> TaskOutputRepository : receipt guard + upsert
    FlowTaskPulsarConsumer --> FlowTransportPort : sync TASK_RESULT
    FlowControlPulsarConsumer --> FlowTaskRunner : kill cache + interrupt
    FlowDelayWorkflowImpl --> FlowTransportPort : DELAY_FIRED / CRON_TRIGGER
```

### 2.3 `Execution` 全生命周期状态机图（覆盖全部状态与禁止跃迁）

```mermaid
stateDiagram-v2
    [*] --> CREATED : 占槽成功 / 无限流创建
    [*] --> QUEUED : 超限策略=QUEUE (CON-01)
    [*] --> CANCELLED : 超限策略=CANCEL (CON-03)
    [*] --> FAILED : 超限策略=FAIL / 前检FAIL_EXECUTION (CON-04, RUN-10)

    QUEUED --> CREATED : 前序终态释放名额按序出队 (CON-01)
    QUEUED --> KILLED : 排队中途终止 (CON-02)

    CREATED --> RUNNING : 首个步骤派发
    CREATED --> KILLING : 刚创建即终止 (INT-05)
    CREATED --> KILLED : 无在途直接收敛 (INT-05)

    RUNNING --> PAUSED : 命中Pause节点 / 主动pause() (CTL-22, INT-01)
    RUNNING --> RETRYING : 原位重试退避等待 (ERR-04)
    RUNNING --> KILLING : 主动kill() / 并行Exit(KILLED) (INT-04, CMB-35)
    RUNNING --> SUCCESS : 全树非失败终结 (RUN-01)
    RUNNING --> WARNING : 含allowFailure/warningOnRetry终结 (CMB-32, ERR-05)
    RUNNING --> FAILED : 不可恢复失败且兜底完成 (ERR-01)
    RUNNING --> CANCELLED : Exit(CANCELLED) / Pause超时CANCEL (CMB-34, CTL-28)
    RUNNING --> RETRIED : CREATE_NEW_EXECUTION退避待派生 (ERR-08)

    PAUSED --> RESTARTED : 合法resume() / 定时到期自动恢复 (CTL-23, INT-01)
    PAUSED --> KILLING : 暂停态收到kill() (INT-06)
    PAUSED --> CANCELLED : Pause超时behavior=CANCEL (CTL-28)
    PAUSED --> FAILED : 并行兄弟失败触发CANCEL/FAIL或超时FAIL (CMB-06, CTL-27)

    RESTARTED --> RUNNING : 推进恢复后或重启后步骤 (CTL-23, INT-15)
    RESTARTED --> KILLING : 过渡态收到kill()

    RETRYING --> RUNNING : 退避到期重新派发 (ERR-04)
    RETRYING --> KILLING : 退避窗口内收到kill() (INT-11)

    RETRIED --> KILLED : 派生新实例退避窗口内被kill()并取消延迟 (INT-11, ERR-08)

    KILLING --> KILLED : 全树TaskRun/子流程/循环子执行均终结 (INT-09, INT-12)

    FAILED --> RESTARTED : 合法原位restart() (INT-15)

    SUCCESS --> [*]
    WARNING --> [*]
    KILLED --> [*]
    CANCELLED --> [*]
    FAILED --> [*]
    RETRIED --> [*]
```

> **终态绝对不可变守卫（`INT-24`、`REC-05`）**：进入 `SUCCESS`/`WARNING`/`KILLED`/`CANCELLED` 后禁止一切状态变更；`FAILED` 仅响应合法同步 `restart()`；`RETRIED` 仅在派生新实例前响应 `kill()` 取消延迟并转 `KILLED`。所有迟到的 `TASK_RESULT`、`SUBFLOW_ENDED`、`LOOP_ENDED`、`DELAY_FIRED` 均在状态机入口直接丢弃（仅允许已标记的 `afterExecution` 尾步在终态后收敛自身记录）。

### 2.4 `Parallel` / `Dag` 子步骤失败判定与收敛决策流（彻底修复 P0-3 / P0-4 / P0-5）

```mermaid
flowchart TD
    FAIL_EVT["子步骤 T 失败回报"] --> RETRY_CHK{"按 步骤 > 父容器 > 流程 优先级<br/>是否仍有剩余重试? (ERR-07)"}
    RETRY_CHK -->|是| SCHEDULE_RETRY["优先进入重试退避(RETRYING/RETRIED)<br/>绝不先触发onEnd/errors/兄弟中断 (ERR-09)"]
    RETRY_CHK -->|否| ALLOW_CHK{"步骤或外层是否开启<br/>allowFailure? (CMB-32/33)"}
    ALLOW_CHK -->|是| DEGRADE["降级为 WARNING 或 SUCCESS<br/>继续正常推进兄弟与下游"]
    ALLOW_CHK -->|否| POLICY{"读取父 Parallel/Dag 的<br/>onChildFailure 策略"}

    POLICY -->|"默认: CONTINUE<br/>(CMB-04, CMB-05, CMB-25)"| CONT_BLOCK["Dag: 仅阻断依赖T的下游<br/>Parallel/Dag: 保持运行中与PAUSED兄弟可继续运行与恢复"]
    CONT_BLOCK --> ALL_DONE{"其余所有无阻碍兄弟<br/>是否全部到达终态?"}
    ALL_DONE -->|否| KEEP_WAIT["保持外层 RUNNING 或 PAUSED<br/>等待剩余兄弟完成或被人工恢复"]
    ALL_DONE -->|是| RUN_HANDLERS["按内向外依次执行 errors -> finally<br/>父容器与实例最终收敛为 FAILED"]

    POLICY -->|"显式: CANCEL / FAIL<br/>(CMB-06, CMB-07, CMB-26)"| INT_SIB["立即中断全部未终结兄弟:<br/>1) PAUSED兄弟立即置CANCELLED/FAILED<br/>2) 在途Worker叶子发flow_control中断<br/>3) 在途Subflow/Loop发CHILD_KILL级联终止"]
    INT_SIB --> WAIT_INT{"所有被中断兄弟<br/>是否全部回报终态?"}
    WAIT_INT -->|否| STAY_WAIT["容器保持中断收敛中<br/>绝不提前执行errors/finally或终结"]
    WAIT_INT -->|是| RUN_HANDLERS
```

---

## 3. 核心真实场景端到端时序演练（动静互验）

### 场景 1：同步创建（前检 + 并发限流）→ 纯 CAS 4 步推进（零丢单）→ `attempt` 幂等执行 → 终态释放名额唤醒排队

覆盖：`RUN-04`/`06`~`11`/`15`/`16`、`CON-01`、`ERR-04`、`INT-24`、`REC-02`/`03`

```mermaid
sequenceDiagram
    autonumber
    participant Caller as 宿主调用方
    participant ExecSvc as ExecutionService
    participant StartC as ExecutionStartCoordinator
    participant Repo as ExecutionCasRepository
    participant Disp as OutboundDispatchCoordinator
    participant Pulsar as paas-pulsar (flow_advance / flow_task)
    participant AdvC as FlowAdvancePulsarConsumer
    participant TaskC as FlowTaskPulsarConsumer
    participant Runner as FlowTaskRunner
    participant OutRepo as TaskOutputRepository

    Caller->>ExecSvc: create(session, flowId, rev, customId, inputs)
    ExecSvc->>StartC: startSync(StartRequest)
    StartC->>StartC: 查版本/校验非禁用非删/解析16类输入/求值Check前检
    rect rgb(235, 245, 255)
        Note over StartC,Repo: 短PG事务 (<2ms): 有并发限流时加 pg_advisory_xact_lock
        StartC->>Repo: lockFlowConcurrency(tenantId, flowId) & countActiveForFlow
        StartC->>Repo: insertIfAbsent(Execution[CREATED/QUEUED], pendingActions={e0:[START]})
    end
    Note over StartC,Caller: 同企业自定义编号冲突/前检硬阻断 -> 立即同步抛异常
    StartC->>Disp: dispatchAndClearPending(tenantId, execId, e0, [START])
    Disp->>Pulsar: 同步 sendWithKey(flow_advance, tenant:execId, START e0)
    Disp->>Repo: CAS 销账 pendingActions.remove(e0) & recentEventIds.add(e0)
    ExecSvc-->>Caller: 返回 CreateResult(executionId, state)

    Pulsar->>AdvC: 投递 START (eventId=e1)
    AdvC->>Repo: 无锁 loadEnvelope(tenantId, execId) -> Snapshot(xmin_1)
    AdvC->>AdvC: 查 recentEventIds/pendingActions 去重 -> 内存折叠控制流算出 [T1, T2]
    AdvC->>Repo: Step1 CAS UPDATE(WHERE xmin::text=xmin_1, pendingActions.put(e1,[T1,T2]))
    AdvC->>Disp: Step2 同步发 T1, T2 到 flow_task -> Step3 CAS 销账 e1 进 recentEventIds
    AdvC->>Pulsar: Step4 同步 acknowledge(e1)

    Pulsar->>TaskC: 投递 T1 (taskRunId=tr1, attempt=1)
    TaskC->>Runner: 先入本机在途表 -> 查 killedCache -> 查 DB 预检非 KILLING/KILLED
    Runner->>OutRepo: findReceipt(tenantId, tr1, attempt=1) (防C6重复执行且防重试误短路)
    Runner->>Runner: DI执行业务节点(受 task.timeout 限时中断)
    Runner->>OutRepo: upsertReceipt(tenantId, execId, taskId, tr1, attempt=1, SUCCESS, values)
    TaskC->>Pulsar: 同步 sendWithKey(flow_advance, tenant:execId, TASK_RESULT e2)
    TaskC->>Pulsar: 同步 acknowledge(T1)

    Pulsar->>AdvC: 投递末步 TASK_RESULT (e_end)
    rect rgb(245, 240, 255)
        Note over AdvC,Repo: 终态收敛短事务: 计算outputs + CAS置SUCCESS + 若有限流则出队下一QUEUED
        AdvC->>Repo: CAS UPDATE(state=SUCCESS, outputs=..., pendingActions.put(e_end,[DEQUEUE/UPSTREAM]))
        AdvC->>StartC: dequeueNextOnTerminal -> 捞队头QUEUED改CREATED并追加START动作
    end
    AdvC->>Disp: 同步发下游(队头START / 上游完成事件 / 同步回调唤醒) -> CAS销账 -> 同步ACK
```

### 场景 2：并行多 `Pause` 定向同步恢复（含并发重复恢复拦截）+ 超时定时器竞态取消

覆盖：`CTL-22`~`29`、`CMB-01`~`03`、`INT-21`、`INT-22`

```mermaid
sequenceDiagram
    autonumber
    participant Caller as 宿主操作者A / 操作者B
    participant ExecSvc as ExecutionService
    participant Engine as FlowAdvanceEngine
    participant Repo as ExecutionCasRepository
    participant Disp as OutboundDispatchCoordinator
    participant Pulsar as paas-pulsar (flow_advance)
    participant Temp as paas-temporal (FlowDelayWorkflow)

    Note over ExecSvc,Temp: 前置: 并行分支 pause_a(delayId=d1) 与 pause_b(delayId=d2) 均处于 PAUSED

    Caller->>ExecSvc: resume(session, execId, taskRunId=pause_b, onResumeInputs)
    ExecSvc->>Repo: 无锁 loadEnvelope(tenantId, execId) -> Snapshot(xmin_3)
    ExecSvc->>Engine: applyControl(RESUME pause_b, onResumeInputs)
    Note over Engine: 校验 Execution==PAUSED & pause_b==PAUSED & onResume输入合法<br/>记录 resumed.by=actorId；若外层仍有pause_a在PAUSED，外层维持PAUSED
    alt 并发重复恢复 pause_b (已被他人推进, pause_b!=PAUSED)
        ExecSvc-->>Caller: 同步抛出明确拒绝异常 (零DB变更、零消息发送)
    end
    ExecSvc->>Repo: CAS UPDATE(WHERE xmin::text=xmin_3, pause_b->RESTARTED, pendingActions.put(e_res,[ADVANCE, CANCEL_TIMER(d2)]))
    ExecSvc->>Disp: 同步发 RESUME_ADVANCE 到 flow_advance + 同步 cancelDelaySync(d2) (忽略NOT_FOUND)
    Disp->>Repo: CAS 销账 e_res 移入 recentEventIds
    ExecSvc-->>Caller: 返回 ResumeResult(pause_b)

    Note over Temp,Pulsar: 若 d2 恰好在取消前触发 DELAY_FIRED(d2) 打回 flow_advance
    Temp->>Pulsar: DELAY_FIRED(execId, taskRunId=pause_b, delayId=d2)
    Pulsar->>Repo: 消费者读快照见 pause_b != PAUSED 或 activeDelayId != d2 -> 幂等丢弃并同步ACK
```

### 场景 3：运行中 / 暂停中主动 `KILL` + `Subflow`/`Loop` 级联终止 + `flow_control` 双保险防漏杀

覆盖：`INT-04`~`14`、`CMB-35`

```mermaid
sequenceDiagram
    autonumber
    participant Caller as 宿主操作者
    participant ExecSvc as ExecutionService
    participant Repo as ExecutionCasRepository
    participant Disp as OutboundDispatchCoordinator
    participant Pulsar as paas-pulsar (flow_advance / flow_control)
    participant CtrlC as FlowControlPulsarConsumer (各Pod)
    participant Runner as FlowTaskRunner (各Pod)

    Caller->>ExecSvc: kill(session, parentExecId)
    ExecSvc->>Repo: 无锁 loadEnvelope(tenantId, parentExecId)
    alt 已处于不可变终态 (SUCCESS/WARNING/KILLED/CANCELLED/FAILED)
        ExecSvc-->>Caller: 幂等返回 (不改原终态、不广播)
    end
    ExecSvc->>Repo: findOpenChildren(tenantId, parentExecId) (查全部非终态 Subflow/Loop 子执行)
    ExecSvc->>ExecSvc: 若无在途Worker且无未终结子执行 -> 直接收敛 KILLED；否则置 KILLING
    Note over ExecSvc: 同步中断全部 CREATED/PAUSED/RETRYING 节点，取消全部 activeDelayId；若为 RETRIED 退避态则取消派生延迟并置 KILLED
    ExecSvc->>Repo: CAS UPDATE(state=KILLING/KILLED, pendingActions.put(e_kill,[BROADCAST_KILL, CHILD_KILLs, CANCEL_TIMERs]))
    ExecSvc->>Disp: 同步发 CHILD_KILL 到 flow_advance + 同步广播 KILL 到 flow_control + 取消 Temporal 延迟
    Disp->>Repo: CAS 销账 e_kill
    ExecSvc-->>Caller: 返回 ControlResult

    Pulsar->>CtrlC: 广播投递 KILL(tenantId, parentExecId, taskRunIds)
    CtrlC->>Runner: 1) 先写 killedExecutionCache(TTL=10m)  2) 查本机在途表 Future.cancel(true)
    CtrlC->>Pulsar: acknowledge
```

### 场景 4：宿主侧同步外部回调（`FlowWebhookService`）跨 Pod 终态唤醒

覆盖：`TRG-05`、`TRG-06`、`TRG-07`、`TRG-08`

```mermaid
sequenceDiagram
    autonumber
    participant HostWeb as 宿主网络层 (Pod A)
    participant WhSvc as FlowWebhookService (Pod A)
    participant CtrlC as FlowControlPulsarConsumer (Pod A)
    participant StartC as ExecutionStartCoordinator
    participant AdvC as FlowAdvancePulsarConsumer (Pod B)
    participant Pulsar as paas-pulsar (flow_control)

    HostWeb->>WhSvc: handle(tenantId, flowId, triggerId, key, request)
    WhSvc->>WhSvc: 查最新非草稿启用正式版 -> 常量时间校验 key (非法/禁用/已删/草稿同步拒绝)
    alt wait == true (同步等待返回)
        WhSvc->>CtrlC: 预先注册本地 awaitingFuture(tenantId:execId)
    end
    WhSvc->>StartC: startSync(StartRequest[awaitingCaller=wait, triggerInputs])
    alt wait == false (异步模式)
        WhSvc-->>HostWeb: 立即返回 WebhookResponse(executionId, CREATED)
    else wait == true (同步等待模式)
        Note over AdvC,Pulsar: Pod B 推进至终态时见 awaitingCaller==true -> 广播 EXECUTION_TERMINATED 帧
        AdvC->>Pulsar: broadcastControlSync(EXECUTION_TERMINATED, tenantId, execId, state)
        Pulsar->>CtrlC: 投递至 Pod A -> complete awaitingFuture
        Note over WhSvc: 兜底: 若注册前已极速终结，查一次 DB 终态防止丢失信号
        WhSvc-->>HostWeb: 返回 WebhookResponse(executionId, finalState, outputs)
    end
```

### 常规 CRUD 与单原语操作速查表

| 场景类别 | 覆盖 `<ID>` | 核心执行路径与事务边界 |
| --- | --- | --- |
| 流程定义新建/更新/草稿/禁用/删除 | `DEF-01`~`10` | `FlowService` 入口校验 + 单事务写 `flows` & `triggers`（`update` 用 `revision` 乐观锁；`draft=true` 不发 `CRON_SYNC`；`disabled`/`deleted` 发 `CRON_SYNC` 暂停/移除 Temporal Schedule） |
| 顺序/条件/多路分支/变量/跳过/日志 | `CTL-01`~`07`, `RUN-12`~`14` | 在 `FlowAdvanceEngine` 单次 CAS 周期内纯内存折叠连续控制流，跳过 `runIf=false`/`disabled` 节点，仅对真实业务/IO 叶子节点派发 `flow_task` |
| 失败原位重启 / 指定步骤重放 | `INT-15`~`20`, `INT-25` | `ExecutionService.restart` 同步校验 `FAILED` 与新版结构兼容性，原位 CAS 置 `RESTARTED` 并复用编号；`replay` 同步校验并派生新编号（记录 `parent_execution_id` + `original_execution_id`），复用未受影响兄弟产出并重设未终结兄弟状态 |
| 定时触发 / 指定日期 / 上游触发 | `TRG-01`~`04`, `TRG-08` | Temporal Cron / `FlowDelayWorkflow` 发 `CRON_TRIGGER` 至 `flow_advance` 走 `ExecutionStartCoordinator`；上游终态仅在**同企业**内评估单上游与 `triggers(WINDOW)` 多上游汇聚 |

---

## 4. 4 表存储架构、索引、查询模式与对外契约

### 4.1 极致 4 表 ER 图（`jooq-paas` + `gen`）

```mermaid
erDiagram
    flows ||--o{ executions : "tenant_id + flow_id + revision"
    flows ||--o{ triggers : "tenant_id + flow_id"
    executions ||--o{ task_outputs : "tenant_id + execution_id"

    flows {
        varchar key PK "tenantId_flowId_revision"
        varchar tenant_id "NOT NULL"
        varchar id "NOT NULL"
        int revision "NOT NULL (业务版本与人工编辑乐观锁)"
        jsonb value "流程结构与元数据"
        text source_code "原始定义文本"
        bool draft "NOT NULL DEFAULT false"
        bool disabled "NOT NULL DEFAULT false"
        bool deleted "NOT NULL DEFAULT false"
        bigint updated_at "NOT NULL (UTC毫秒)"
    }

    executions {
        varchar key PK "tenantId_executionId (并发走PG隐藏列 xmin::text)"
        varchar tenant_id "NOT NULL"
        varchar id "NOT NULL (StringUtil.newId或企业内自定义编号)"
        varchar flow_id "NOT NULL"
        int flow_revision "NOT NULL"
        varchar kind "NOT NULL (NORMAL/SUBFLOW/LOOP)"
        varchar state_current "NOT NULL (含QUEUED/PAUSED/RETRIED等)"
        varchar parent_execution_id "直接父/重放来源"
        varchar original_execution_id "最初源实例"
        varchar parent_task_run_id "来源步骤记录ID"
        bigint queued_seq "排队序号 (仅QUEUED有值)"
        bool awaiting_caller "NOT NULL DEFAULT false (同步回调标记)"
        jsonb pending_actions "NOT NULL DEFAULT '{}' (按eventId分键待发动作)"
        jsonb recent_event_ids "NOT NULL DEFAULT '[]' (最近32条已完结事件)"
        jsonb value "核心运行状态/taskRunList/inputs/variables"
        jsonb outputs "1:1流程级终态输出 (PG TOAST自动剥离)"
        bigint start_date "NOT NULL (UTC毫秒)"
        bigint end_date "UTC毫秒"
        bigint updated_at "NOT NULL (UTC毫秒)"
        bool deleted "NOT NULL DEFAULT false"
    }

    task_outputs {
        varchar key PK "tenantId_taskRunId_attempt"
        varchar tenant_id "NOT NULL"
        varchar execution_id "NOT NULL"
        varchar task_id "NOT NULL"
        varchar task_run_id "NOT NULL"
        int attempt "NOT NULL (防重试/轮询C6误短路)"
        varchar outcome_state "NOT NULL (SUCCESS/WARNING/FAILED/KILLED)"
        jsonb value "节点输出 JSONB"
        text error_message "失败原因摘要"
        bigint created_at "NOT NULL (UTC毫秒)"
    }

    triggers {
        varchar key PK "tenantId_flowId_triggerId_recordType_windowKey"
        varchar tenant_id "NOT NULL"
        varchar flow_id "NOT NULL"
        varchar trigger_id "NOT NULL"
        varchar record_type "NOT NULL (CONFIG / WINDOW)"
        varchar window_key "NOT NULL (CONFIG固定为'_', WINDOW为窗口键)"
        varchar temporal_schedule_id "仅CONFIG适用"
        bool disabled "NOT NULL DEFAULT false"
        bigint last_triggered_at "仅CONFIG适用 (UTC毫秒)"
        bigint window_expire_at "仅WINDOW适用 (UTC毫秒)"
        jsonb value "CONFIG存触发配置 / WINDOW存已满足上游集合"
        bigint updated_at "NOT NULL (UTC毫秒)"
    }
```

#### `triggers` 多态合表列适用矩阵

| 列名 | `record_type = 'CONFIG'`（触发器配置同步） | `record_type = 'WINDOW'`（多上游汇聚窗口，`TRG-04`） |
| --- | --- | --- |
| `window_key` | 固定 `'_'` | 窗口分片标识（如滚动窗口起始毫秒或实例窗口 ID） |
| `temporal_schedule_id` | 必填（Cron/指定日期对应 Temporal 标识） | `NULL` |
| `disabled` | 同步自流程/触发器启用态 | 固定 `false` |
| `last_triggered_at` | 最近一次触发 UTC 毫秒时间 | `NULL` |
| `window_expire_at` | `NULL` | 窗口过期 UTC 毫秒时间（用于过滤与低频清理） |
| `value` | 触发器期望配置快照 | 已满足上游依赖明细（`Map<depId, upstreamExecutionMeta>`） |

### 4.2 高频查询反推索引与防 N+1 查询模式

| 表名 | 索引定义（均为物理列 + PG 部分索引） | 支撑高频查询 / 写路径 |
| --- | --- | --- |
| `flows` | `UNIQUE (tenant_id, id, revision)`；`INDEX (tenant_id, id, revision DESC) WHERE deleted = false AND draft = false` | 最新正式版启动/查询跳过草稿（`DEF-06`/`RUN-01`），单次 Index Scan 命中 |
| `executions` | 物理参数 `WITH (fillfactor = 75)` | 给高频 `xmin` CAS 更新预留页内 HOT Update 空间，避免索引分裂 |
| `executions` | `INDEX (tenant_id, flow_id) WHERE deleted = false AND state_current IN ('CREATED','RUNNING','PAUSED','RESTARTED','RETRYING','KILLING')` | 并发限流 `COUNT(*)` 走纯 Index-Only Scan（< 0.3ms，`CON-01`~`07`） |
| `executions` | `INDEX (tenant_id, flow_id, queued_seq ASC) WHERE deleted = false AND state_current = 'QUEUED'` | 终态释放名额按 `queued_seq` 精准捞队头（`CON-01`/`02`） |
| `executions` | `INDEX (tenant_id, parent_execution_id) WHERE parent_execution_id IS NOT NULL` | `Subflow`/`Loop` 级联 `KILL` 查找未终态子执行（`INT-10`/`12`） |
| `executions` | `INDEX (updated_at) WHERE pending_actions <> '{}'::jsonb` | **空部分索引**（正常常年 0 行），兜底同步入口 CAS 后崩溃未发出动作 |
| `executions` | `INDEX (tenant_id, flow_id, start_date DESC) WHERE deleted = false`；`INDEX (end_date) WHERE end_date IS NOT NULL` | 列表先过滤后分页（绝不 `SELECT outputs`）；支持后续按期归档 |
| `task_outputs` | `INDEX (tenant_id, execution_id, task_id, attempt DESC)`；`INDEX (tenant_id, execution_id)` | 表达式按静态引用 `taskId` 精准读取最新 `attempt`（消灭 `O(N^2)`）；轨迹详情单 SQL 批量装配（消灭 N+1） |
| `triggers` | `INDEX (tenant_id, record_type, disabled) WHERE record_type = 'CONFIG'`；`INDEX (window_expire_at) WHERE record_type = 'WINDOW'` | 同企业上游完成触发精准扫描（根治跨企业泄漏）；多条件过期窗口清理 |

- **DBChange 隔离**：宿主开启 `jooq.send-event: true` 时，将上述 4 张表加入 `table.db-change.event.exclude`。
- **数据源部署**：默认独立 `@Named("flow") DSLContext`；支持配置 `flow.datasource.name: default` + `schema: flow` 同库异 Schema 复用宿主连接池，使业务节点写业务表与写 `task_outputs` 合并入同一本地 ACID 事务（彻底消除跨库 C8 窗口）。

### 4.3 对外服务契约与错误语义

| 公开门面 | 关键变更/新增契约 | 统一错误语义 |
| --- | --- | --- |
| `FlowService` | `update(Session, targetFlowId, expectedRevision, source)`；`findById`/`findAll` 默认跳过草稿 | 会话无效 → `IllegalArgumentException`；越权/不存在 → `NoSuchElementException`；同企业重名/版本冲突 → `FlowConflictException`；校验/篡改 ID → `ConstraintViolationException` |
| `ExecutionService` | `create(Session, flowId, rev, customId, inputs)`；`resume(Session, execId, taskRunId, inputs)`；`restart(Session, execId, newRevision)`；`replay(Session, execId, taskRunId, newRevision)`；`getOutputs(Session, execId)`；`findNodeTraces(Session, execId)` | 同企业自定义编号冲突 → `FlowConflictException`；前检硬阻断 → `FlowCheckBlockedException`；非法状态操作/并发重复恢复/换新版不兼容 → `IllegalStateException`；输入/`onResume` 校验失败 → `ConstraintViolationException` |
| `FlowWebhookService` | `handle(tenantId, flowId, triggerId, key, WebhookRequest)` | 凭证非法 → `SecurityException`；流程不存在/禁用/已删/草稿/无触发器 → `NoSuchElementException` / `IllegalStateException` |

### 4.4 旧资产退场与 ADR 修订清单

- **退役模块（4 个）**：`queue/`、`scheduler/`、`executor/`（服务外壳并入 `core`）、`worker/`（执行外壳并入 `core`）。
- **退役核心类**：`FlowEngine`、`FlowEngineAutoStarter`、`ServiceRegistry`、`ServiceLivenessManager`、`DefaultServiceLivenessCoordinator`、`VNodeController`、`QueuePoller`、`JdbcQueueCleaner`、`ModelValidator`（私有 Hibernate 封装）及原 24 个全局 `@Singleton` `ConstraintValidator` Bean。
- **退役依赖**：`org.hibernate.validator:hibernate-validator`（同时加入 `verifyRuntimeIsolation` 禁止名单）；`runtime` 严禁引入 `org.redisson` 与 `org.paas:paas-temporal`（改为纯净 `io.temporal:temporal-sdk`）。
- **退役数据表（8 张）**：`queues`、`service_instance`、`worker_job_running`、`executordelayed`、`locks`、`settings`、`execution_outputs`（并入 `executions.outputs`）、`multipleconditions`（并入 `triggers`）。
- **拟新增/修订 ADR**：新建基线 ADR 0145，明确取代或修订 ADR 0120（JDBC 队列 → `paas-pulsar`）、ADR 0136/0137/0144（12 表 → 4 表 + `bigint` 毫秒时间）、ADR 0139（私有 Hibernate 校验 → 彻底移除 Hibernate + `FlowValidationService` 零污染校验）、ADR 0141（单 PG 启动 → PG + Pulsar + Temporal 三件套运行前提）、ADR 0143（3 运行服务角色 → 0 自建服务）。

---

## 5. 事务、并发、纯 CAS 零丢单故障树与可靠性治理

### 5.1 写操作并发策略与冲突分类总表

| 写操作 | 并发控制机制 | 冲突处理策略 | 唯一冲突分类 |
| --- | --- | --- | --- |
| `FlowService.create` | `flows` 唯一键 `(tenant_id, id, revision)` | 唯一冲突直接转业务报错 | **业务报错**（`DEF-02`） |
| `FlowService.update` | 业务版本号 `WHERE revision = expectedRevision`（不用 `xmin`，避免 `VACUUM FREEZE` 跨分钟误报） | **乐观锁快败不重试** | **业务报错**（并发编辑冲突） |
| `ExecutionService.create`（含并发限流） | 同企业主键 `(tenant_id, id)` + 仅限流流程用 `pg_advisory_xact_lock(tenantId:flowId)` | 自定义编号冲突同步报错；限流满额按 `QUEUE`/`CANCEL`/`FAIL` 落库 | 同企业重号为**业务报错**（`RUN-16`）；定时触发确定性 ID 为**技术幂等吸收** |
| `ExecutionService.pause/resume/kill/restart` | `executions` 隐藏列 `WHERE xmin::text = ?` | 系统 CAS 冲突本地重读校验重试最多 3 次；重读发现状态已非法则**立刻快败抛业务异常** | 重复恢复/非法态为**业务报错**（`INT-03`/`21`） |
| `FlowAdvancePulsarConsumer` 推进与销账 | `executions` 隐藏列 `WHERE xmin::text = ?` | 系统竞争原子门控：**本地重读最新 `xmin` 重试最多 3 次**，仍冲突则 NACK 退避重投 | **技术重试**（不报错） |
| `FlowTaskRunner` 写 `task_outputs` | 主键 `(tenant_id, task_run_id, attempt)` `UPSERT` | 幂等覆盖同一 attempt | **技术幂等吸收** |
| `TriggerRepository` 多上游窗口合并 | `triggers(WINDOW)` 行级 `xmin` CAS（冲突重试 3 次） | 窗口达标同事务置已触发并写入下游 `START` 动作 | **技术重试** |

### 5.2 全链路 C1~C9 崩溃故障树校验（纯 CAS + 空部分索引零丢单）

| 窗口 | 精确 `kill -9` 崩溃瞬间 | 物理状态 | 自动恢复路径 | 结果 |
| --- | --- | --- | --- | --- |
| **C1** | 同步入口（`create`/`resume`/`kill`/`restart`）CAS 落库前崩 | DB 无变更、未发 Pulsar | 调用方收到断连直接重试 | 零脏数据 |
| **C2** | **同步入口 CAS 落库成功（已写 `pending_actions[e0]`），但在发 Pulsar 前崩** | DB 已提交且 `pending_actions <> '{}'`（命中空部分索引） | 30s 极低频空索引兜底任务（正常 0 行、耗时 <0.2ms）或 Pod 重启钩子捞出超 10s 未销账记录补发并 CAS 销账 | **100% 续跑（封死原 v2 同步入口盲区）** |
| **C3** | `FlowAdvancePulsarConsumer` Step 1 CAS 前崩 | DB 无变更、`M1` 未 ACK | Broker 立即重投 `M1` | **100% 续跑** |
| **C4** | **Step 1 CAS 成功（写 `pending_actions[M1]=[T1,T2]`），发完 `T1` 崩溃；此时 `T1` 极快完成回流 `M2` 推进了 `executions`** | `M2` 的 CAS 保留了 `pending_actions[M1]` 未覆盖，`M1` 未 ACK | Broker 重投 `M1` → 消费者命中 `pending_actions.containsKey(M1)` → 不重算状态机，补发 `[T1, T2]`（`T1` 靠 `task_outputs(tr1,1)` 幂等跳过，`T2` 正常执行）→ Step 3 销账 `M1` → Step 4 同步 ACK | **100% 零丢单（彻底根治 P0-1）** |
| **C5** | Step 2 全部动作发完、Step 3 CAS 销账前崩 | 动作已发，`pending_actions[M1]` 仍在，`M1` 未 ACK | 重投 `M1` 幂等补发 → Step 3 销账移入 `recent_event_ids` → Step 4 同步 ACK | **100% 续跑** |
| **C6** | Step 3 销账成功（`M1` 已进 `recent_event_ids`）、Step 4 同步 ACK 前崩 | DB 已销账，`M1` 未 ACK | 重投 `M1` 命中 `recent_event_ids.contains(M1)` → 直接跳过算与发 → 同步 ACK | **100% 零重复计算** |
| **C7** | 业务节点执行中或写 `task_outputs` 前崩 | 业务未完、`T1` 未 ACK | Broker 断连重投 `T1`（受 `task.timeout` 与 `ackTimeout` 兜底） | **100% 自动重跑** |
| **C8** | `task_outputs(tr1, attempt)` 已落盘，发 `TASK_RESULT` 或 ACK 前崩 | 该 `attempt` 回执已固化，`T1` 未 ACK | 重投 `T1` → 按 `(tenantId, tr1, attempt)` 精准命中回执跳过重跑，直接补发 `TASK_RESULT` 并同步 ACK（**且绝不误短路 `attempt=2` 重试**） | **100% 不丢产出且不误跳重试** |
| **C9** | `Pause`/`Sleep`/长 `Retry`/`Cron`/`ScheduleOnDates` 期间全集群停机数小时 | 状态稳居 PG、计时稳居 Temporal | 重启后 Temporal 持续退避重投 `FlowWakeupActivity` → `flow_advance` 自动续跑；`QUEUED` 实例稳居 PG 等待出队 | **100% 全员停机续跑** |

### 5.3 PaaS 双通道细化约束与安全护栏

1. **Pulsar 3 Topic 职责与隔离（0 跨仓改 `paas`）**：
   - 发送端复用 `paas-pulsar` 的 `PulsarFactory` / `Pulsar<T>`（`sendWithKey`、`sendAtTime`、`JacksonSchema`、自动 `${app}_` 前缀与 OTel Trace 注入）；消费端在 `runtime` 内直接注入 `paas-pulsar` 已装配的 `org.apache.pulsar.client.api.PulsarClient` 创建消费者，自行实现同步 `consumer.acknowledge(message)`、`ackTimeout`、`receiverQueueSize` 与 `ShutdownEvent` 优雅停机等待，**无需跨仓修改和发布 `paas`**；
   - `flow_advance`（`Key_Shared`，Key = `tenantId:executionId`，强一致同步 ACK）：仅承载实例级推进事件，永久毒丸错落失败并 ACK 防队头阻塞；
   - `flow_task`（`Shared`，Key = `tenantId:taskRunId:attempt`，强一致同步 ACK）：硬性要求 **`ackTimeout >= maxAllowedTaskTimeout + 60s`**，业务超时由 `FlowTaskRunner` 内部定时器先于 `ackTimeout` 触发中断并上报 `FAILED`（`ERR-03`），杜绝正常长任务被误重投双跑；
   - `flow_control`（每 Pod 独立 `Exclusive`，停机自动删订阅）：承载零平时流量的 `KILL` 广播与 `awaitingCaller == true` 的 `EXECUTION_TERMINATED` 同步回调唤醒；`FlowTaskRunner` 严格执行「先登记本机在途表 → 查 `killedExecutionCache` → 查 DB 预检」防漏杀竞态；
   - `CRON_SYNC` 与高耗时外部 Temporal 同步通过独立订阅或专用低频消费协程隔离，绝不阻塞 `flow_advance` 热路径。
2. **Temporal 计时与触发映射（纯净 `io.temporal:temporal-sdk` + 自动复用宿主 `paas-temporal` Bean）**：
   - `runtime` 仅依赖纯净 `io.temporal:temporal-sdk`（不引入带 Redisson 与 `temporal_schedule` 表的 `paas-temporal`）；在已装 `paas-temporal` 的宿主（如 `cses`）中自动 `@Inject` 复用 `TemporalFactory` 创建的 `WorkflowClient`、`ScheduleClient`（共享连接、OTel 拦截器与参数）并在内部托管 Flow 专属私有 `WorkerFactory`；在无宿主 Bean 的环境或独立压测容器中由 `@Requires(missingBeans = ...)` 按 `temporal.uri` 自动创建兜底 Bean，并通过 `ShutdownEvent` 优雅关闭 Flow 自身注册的 Worker；
   - ≤ 30s 短退避重试走 Pulsar `sendAtTime`；> 30s 长延迟 / `Sleep` / `Pause(pauseDuration)` / 延迟 `Subflow` 走通用 `FlowDelayWorkflow`（`workflowId = flow-delay:{tenantId}:{execId}:{taskRunId}:{delayId}`，不暴露 `xmin`）；
   - `Schedule`（Cron）经 `ScheduleClient` 管理（`flow-cron:{tenantId}:{flowId}:{triggerId}`）；
   - `ScheduleOnDates`（`TRG-02`）按每个未来时间点映射独立 `FlowDelayWorkflow`（`flow-date:{tenantId}:{flowId}:{triggerId}:{epochMs}`），流程更新/禁用/删除时按 diff 取消失效时间点。
3. **防吵闹邻居、防恶意 YAML 与测试替身**：
   - 单企业并发槽位占比超限（默认 50%）改走 `Pulsar.sendAtTime(now + 500ms)` 延后投递，**严禁 NACK 误踢 DLQ**；
   - 护栏默认上限：单实例最大 2,000 `TaskRun`、单 `Loop` 最大 500 轮、`Subflow` 最大深度 10、单节点默认超时 `PT5M`、单输出上限 256KB；
   - 单测采用纯内存 `InMemoryFlowTransport` + `InMemoryFlowTimer`；全场景回归与 G3 压测接入真实 Docker PostgreSQL + Pulsar + Temporal 容器。

---

## 6. 关键权衡（Trade-offs）

| 难逆转决策 | 选型理由 | 放弃方案 | 明确接受的代价 |
| --- | --- | --- | --- |
| **1. 强绑定 PG + Pulsar + Temporal 三件套** | 彻底消灭自建 12 条 JDBC 队列轮询、心跳巡检、VNode 分片与多 Pod 脑裂；空载 PG 0 QPS，延迟 P95 压至 80~150ms | 延续 ADR 0141「仅依赖单 PG」内嵌模式 | 宿主生产部署与 G1~G3 集成门禁环境必须同时具备 PG + Pulsar + Temporal，失去纯 PG 零中间件开箱体验（需新 ADR 0145 正式裁决） |
| **2. 纯 CAS 行内 `pending_actions` + `recent_event_ids`（4 表方案）** | 全框架极致 4 表，既彻底根治单槽覆盖丢动作，又省掉 `execution_pending_actions` 表维护 | 独立 `execution_pending_actions` 暂存表（5 表）或全量 Outbox 扫表 | 有下游派发的步骤对 `executions` 为 2 次短 CAS UPDATE（落盘 + 销账），略微增加写次数与大扇出瞬间 `xmin` 重试率（靠 `Key_Shared` + `fillfactor=75` HOT Update 消化） |
| **3. 流程级并发限流采用部分索引 + `pg_advisory_xact_lock`** | 省掉计数表，以真实活跃实例数为单一事实源，物理消灭 `active_count` 计数漂移与永久占槽；普通无限流流程 0 锁开销 | 独立 `flow_concurrency_state` 计数表 | 同一限流流程极高并发创建/终态瞬间在同一 `(tenantId, flowId)` 上短串行排队（事务 <2ms，满足限流业务吞吐诉求） |
| **4. 公开控制入口同步 CAS 落库过渡态** | 100% 满足全部同步拒绝契约（`INT-02`/`03`/`18`/`21`/`25`/`RUN-16`），彻底消灭刚建即杀查无记录（`INT-05`） | 纯异步发 Pulsar 后台吞错 | 同步 HTTP 入口多一次毫秒级 DB 无锁读 + CAS 写，且依赖极低频空部分索引兜底 C2 窗口 |
| **5. 统一采用 `bigint` UTC 毫秒与 `StringUtil.newId()`** | 全面对齐项目 [DEVELOPMENT.md](../DEVELOPMENT.md) 与全局 `development-java` 规范，消灭上游 Kestra 与宿主工程的类型割裂 | 继续保留上游 `timestamptz`/`Instant` 例外 | 需一次性重构原生模型时间/ID 字段与重新生成 `gen`（无存量生产历史数据迁移包袱） |
| **6. `runtime` 依赖纯净 `temporal-sdk` 自动复用宿主 Bean（0 跨仓改 `paas`）** | `paas-temporal` 当前强绑 `redisson-micronaut`（Redis）与 `ScheduleRepository`（`temporal_schedule` 表），无法干净排除；仅引 `temporal-sdk` 既无缝复用 `cses` 宿主的 `WorkflowClient`/`ScheduleClient` Bean 并在内部托管 Flow 专属私有 `WorkerFactory`，又保持 `flow` 零 Redis 依赖与零跨仓发版阻塞 | 直接引入 `org.paas:paas-temporal` 或先拆分改造 `paas` 仓库 | 独立部署未配 `paas-temporal` 时需由 `flow` 侧兜底工厂按 `temporal.uri` 创建标准客户端 Bean（仅约 50 行代码） |
| **7. 对标 `pass-auth` 彻底移除 `hibernate-validator` 与 24 个全局校验 Bean** | 从物理上根除 `ValidationProvider` SPI 冲突与 Micronaut/Hibernate 混用导致的参数退化，同时保留字段级标准 Jakarta 注解兼容 `tooling` Schema 导出与插件开发者习惯 | 保留 `hibernate-validator` 私有封装（ADR 0139 强化版） | 需在 `FlowValidationService` 内维护约百行级轻量反射工具以支持 `Property<T>` 解包与未 `@Introspected` 外部插件的 11 个标准 Jakarta 注解检查 |

---

## 7. 155 条规格闭环校验与分阶段实施路线图

### 7.1 三项闭环校验结论（0 设计缺口）

1. **走不通必改（全部 155 条 `<ID>` 逐域核验通过）**：
   - `DEF-01`~`10`：`FlowService.update(targetFlowId, expectedRevision)` + 默认查询跳过草稿索引 + `CRON_SYNC` 同步禁用/删除全部闭环；
   - `RUN-01`~`16`：`ExecutionStartCoordinator` 统一承接 16 类非文件输入解析、`Check` 三级策略、企业内自定义编号查重与 `executions.outputs` 统一门面；
   - `CTL-01`~`35` & `CMB-01`~`37`：`FlowAdvanceEngine` 全面重写 `Parallel`/`Dag` 默认 `CONTINUE`、三级重试前置、3 层嵌套 `Loop` 上下文穿透与 `Loop × Pause` 统一父级寻址、`LoopUntil` 退出条件优先、并行/循环 `Exit` 全树收敛、`Switch` 无默认分支收敛 `SUCCESS` 与同步子流程 `KILLED`/`CANCELLED` 统一传播 `FAILED`；
   - `CON-01`~`07`：`pg_advisory_xact_lock` + 活跃态/排队部分索引完整承接排队/取消/失败、排队中途终止、暂停占位、重启/重放限流与多企业隔离；
   - `INT-01`~`25`：同步门面 CAS 落库过渡态 + 终态不可变守卫 + `flow_control` 缓存与在途表双锁互锁 + `original_execution_id`/`parent_execution_id` 完整血缘链；
   - `ERR-01`~`09`：`task.timeout < ackTimeout`、三级重试前置、`task_outputs(attempt)` 幂等回执、`RETRIED` 退避可终止；
   - `TRG-01`~`08`：Temporal Cron/`ScheduleOnDates` + 同企业强隔离单/多上游 `triggers(WINDOW)` + `FlowWebhookService` 与跨 Pod 同步回调唤醒；
   - `SEC-01`~`03` & `REC-01`~`05`：全表/全 Topic Key 强制 `tenant_id` 前缀、纯 CAS C1~C9 零丢单、Temporal 耐用计时与 PG 排队持久化。
2. **用不上必删（已执行架构减法）**：
   - 删除原方案中 `executions.last_event_id` 与 `last_outbound_actions` 单槽列（由 `pending_actions` + `recent_event_ids` 取代）；
   - 删除原方案拟留的 `execution_outputs` 独立表（合入 `executions.outputs`）、`multipleconditions` 独立表（合入 `triggers`）及冗余 `flow_concurrency_state` 表；
   - 公开入口同步 CAS 裁决后，删除 `flow_advance` 中为异步非法控制命令准备的复杂错误回执通道。
3. **边界变更回写**：上游 155 条规格 [01-scenarios.md](01-scenarios.md) 已于设计前全部冻结归零，本次闭环校验未发现新的未定义业务边界，无需回写规格。

### 7.2 分阶段实施与验收路线图

| 阶段 | 核心交付范围 | 强制门禁验收 |
| --- | --- | --- |
| **Phase 0：基线协议、4 表 DDL/Gen 与依赖清理** | ① 发布 ADR 0145 确立新架构基线；② 编写 4 表 `tables.sql`（`bigint` 毫秒 + `tenant_id` 复合主键 + 部分索引 + `fillfactor=75`）并重跑 `generate-jooq.sh`；③ 新增 `runtime` 模块骨架（`paas-pulsar` + 纯净 `temporal-sdk`），移除 `hibernate-validator` 并更新 `verifyRuntimeIsolation`（拉黑 `hibernate-validator` 与 `org.redisson`，放行 `io.temporal`） | G0 编译 + `gen` 元数据校验 + 运行隔离全绿 |
| **Phase 1：无锁状态机核心重写 + 纯 CAS 骨架 + 零污染校验管线** | ① 实现 `ExecutionCasRepository`（`xmin::text` CAS + `pending_actions`/`recent_event_ids` + 并发顾问锁）与 `TaskOutputRepository`（带 `attempt`）；② 落地对标 `pass-auth` 的纯 Java `FlowValidationService`（移除 24 个 `@Singleton` 全局校验 Bean，保留标准字段注解 + `Property<T>` 解包 + 外部插件兜底）并强化 `ValidatorIsolationTest`；③ 从根重写 `FlowAdvanceEngine`（覆盖 `CTL-*`/`CMB-*`/`ERR-*`/`INT-*` 全部已暴露 P0 缺陷）与 `ExecutionStartCoordinator`（输入校验 + 前检 + 并发限流）；④ 落地 `FlowTaskRunner` 与同步 `FlowService`/`ExecutionService` | 内存替身全量状态机单测 + `ValidatorIsolationTest` + 真实 PG 端到端通过核心用例 + **C1~C8 故障注入 100% 续跑** |
| **Phase 2：`runtime` 双通道落地 + 外部回调 + 删除 4 个退役模块** | ① 在 `runtime` 落地 Pulsar 3 消费者（内置同步 ACK、`ackTimeout` 与停机等待）与 Temporal `FlowDelayWorkflow`/`ScheduleClient`/`ScheduleOnDates`（无缝复用宿主 Bean + 缺失兜底）；② 落地同企业强隔离上游触发与 `triggers(WINDOW)`；③ 落地 `FlowWebhookService` + `flow_control` 跨 Pod 同步回调唤醒；④ 删除 `queue/`、`scheduler/`、`executor/`、`worker/` 4 个退役模块与旧多服务外壳 | 域 H（`TRG-01`~`08`）与域 I2（`REC-01`~`05`）全绿，零死代码与零兼容残骸 |
| **Phase 3：编程模型下沉、性能优化与全场景真实压测** | ① 落地 `FlowNodeContext`、`FlowNodeException`、`FlowSessionResolver`、`FlowNodeValidator` SPI、`FlowCatalogService`、`findNodeTraces`；② 落地 `FlowDefinition` 有界 LRU 缓存、`task_outputs` 按引用精准读与控制流单周期内存折叠；③ 在 Docker 真实 PG + Pulsar + Temporal 环境下跑完 155 条全场景回归与 G3（`P-01`~`P-06`）高并发压力测试 | G0 + G1 + G2 全量 155 条规格绿灯；G3 压测首步 P95 ≤ 150ms、步间 P95 ≤ 80ms、PG 死锁 = 0、DLQ = 0 |
