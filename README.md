# Flow

`org.flow:flow` 是对标 `pass-authx` 的嵌入式底层流程编排与执行框架：由 `flow` 持有纯粹编排语义、PG `xmin` 无锁 CAS 状态机、零污染校验与插件 SPI；由 `paas-pulsar` 与 Temporal 承担即时流转、强一致同步 ACK、定时与长延迟基础设施；全框架收敛至 **4 张核心表**，无流量时对 PostgreSQL **0 轮询**。

## 文档入口（一跳直达）

| 目标 | 文档 |
| --- | --- |
| Agent 入口、同步规范与验收门禁 | [AGENTS.md](AGENTS.md) |
| 开发规范（5 条第一性原理工程公理与架构红线） | [DEVELOPMENT.md](DEVELOPMENT.md) |
| 业务行为与验收规格真源（155 条已冻结原子条款） | [docs/01-scenarios.md](docs/01-scenarios.md) |
| v3 框架级技术与架构设计（双视角类图/状态机/时序/ER/故障树） | [docs/02-design.md](docs/02-design.md) |
| G0~G3 编排回归门禁与高并发压测红线 | [docs/orchestration-gate.md](docs/orchestration-gate.md) |
| 架构决策基线（ADR 0114–0145） | [docs/adr/README.md](docs/adr/README.md) |
| 插件查询 HTTP 契约与离线 Schema 导出工具 | [http/api/README.md](http/api/README.md) · [tooling/README.md](tooling/README.md) |

## 核心调用链

```text
宿主应用（AuthxSession / 业务节点 @Plugin / SPI）
  ├─ 定义管理：FlowService（入口校验 + FlowValidationService + revision 乐观锁）
  │    → 写 flows & triggers → 同步发 CRON_SYNC → flow_cron_sync → Temporal Schedule / Delay
  ├─ 同步控制：ExecutionService / FlowWebhookService（+ ExecutionTerminalWaiter）
  │    → ExecutionStartCoordinator（16 类输入解析 + Check 前检 + 并发限流占槽）
  │    → 无锁读 + 业务状态前置校验 + 同步 xmin CAS 落库过渡态（pending_actions）
  │    → 同步发推进事件至 flow_advance → CAS 销账 → 立即返回或同步抛业务异常
  └─ 异步推进：runtime（Pulsar 原生客户端同步 ACK + Temporal 计时桥接，0 自建常驻服务）
       ├─ flow_advance（Key_Shared, tenantId:executionId）→ FlowAdvanceProcessor / FlowAdvanceEngine 纯内存折叠 + xmin CAS 4 步推进
       ├─ flow_task（Shared, tenantId:taskRunId:attempt）→ FlowTaskRunner 幂等回执检查 + DI 执行 + 限时中断
       ├─ flow_control（每 Pod 独立 Exclusive 广播）→ KILL 缓存/线程中断 + 同步回调终态唤醒
       └─ flow_cron_sync（独立低频消费）→ 回查 triggers 幂等同步至 Temporal，不阻塞热路径
```

## 模块结构与依赖边界

架构收敛为 **7 个职责模块组**（按 Gradle 子模块计为 **7 个生产/可选模块 + 1 个离线工具 `tooling`，共 8 个子模块**；旧 `queue`/`executor`/`worker`/`scheduler` 4 个自建服务模块在 Phase 2 收尾退役，0 自建常驻服务）：

| 模块 | 定位与核心职责 | 依赖与隔离边界 |
| --- | --- | --- |
| `plugin-api` | 插件注解（`@Plugin`/`@PluginSubGroup`/`@PluginProperty`）与统一异常 `FlowNodeException` | 零 Micronaut 依赖，不反向依赖 `core` |
| `gen` | 基于 `jooq-paas` 的 4 表生成对象（`Table`/`Field`/`Record`/`JooqPojo`）及离线 codegen | 普通编译不连数据库，改 `tables.sql` 后由 `scripts/generate-jooq.sh` 重生成 |
| `jdbc` | `datasources.flow`、`@FlowDatasourceEnabled`、`JooqDSLContextWrapper` 与默认 DBChange 4 表排除 | 不依赖 `core`；已移除强制关闭 `pulsar.consumer.enabled=false` 的历史兜底 |
| `core` | 领域模型、无锁状态机 `FlowAdvanceEngine`、`FlowAdvanceProcessor`、`ExecutionStartCoordinator`、`FlowTaskRunner`、4 表纯 CAS 仓储、纯 Java `FlowValidationService`、公开门面与端口/SPI | 零 `hibernate-validator`、零全局 `ConstraintValidator` Bean |
| `runtime` | `FlowTransportPort`（复用 `paas-pulsar` + 原生 `PulsarClient` 同步 ACK）与 `FlowTimerPort`（纯净 `io.temporal:temporal-sdk`）防腐层 | 零编排语义；严禁引入 `org.redisson` 与 `org.paas:paas-temporal` |
| `http` | 复用宿主 PaaS Web 暴露 `/flow/plugins/**` 路由，聚合进根制品 | 默认开启，可配 `flow.http.plugins.enabled: false` 关闭 |
| `script` | 可选脚本基类与执行器封装 | 保持可选 |
| `tooling` | 离线插件与配置 Schema 导出（读取标准 Jakarta 字段注解，无需 Hibernate） | 保持离线隔离，不进入根制品生产依赖 |

> **运行时依赖红线（`verifyRuntimeIsolation` 自动守卫）**：拉黑 `hibernate-validator`、`micronaut-hibernate-validator`、`org.redisson`、`io.micronaut.grpc`、非 PostgreSQL 驱动与 jOOQ codegen；仅放行 `paas-{common,json,sql,exception,pulsar,session}`、纯净 `io.temporal:{temporal-sdk,temporal-serviceclient}` 及其必需的 10 个 `io.grpc:*` 客户端组件。

## 公开服务与 HTTP 入口

| 入口 | 所属模块 | 核心职责 |
| --- | --- | --- |
| `FlowService` | `core` | 流程定义版本化新建/更新（显式 `targetFlowId` + `revision` 乐观锁）/草稿/禁用/删除/查询（默认跳草稿） |
| `ExecutionService` | `core` | 启动（含企业内自定义编号）、主动暂停、定向恢复（含 `onResume` 校验）、强行终止、兼容换版原位重启、指定步骤重放、流程输出与节点轨迹查询 |
| `FlowWebhookService` | `core` | 宿主侧外部回调统一受理（常量时间凭证鉴权、失效拦截、异步/跨 Pod 同步等待终态返回） |
| `FlowCatalogService` / `FlowValidationService` | `core` | `@Plugin` 目录/Schema 聚合（原 `PluginService` 保持兼容签名并委托至 `FlowCatalogService`）、零污染双层纯 Java 校验与宿主 `FlowNodeValidator` SPI 调度 |
| `/flow/plugins/**` | `http` | 复用宿主 PaaS Web 暴露插件目录、Schema 与轨迹查询（`flow.http.plugins.enabled` 控制） |

## 4 张核心数据表（`core/src/main/resources/db/postgres/tables.sql`）

全部使用 `bigint` UTC 毫秒时间戳与 `tenant_id NOT NULL` 强隔离，无数据库自定义类型与函数：

| 表名 | 职责 | 关键设计 |
| --- | --- | --- |
| `flows` | 流程定义与历史版本快照 | `UNIQUE(tenant_id, id, revision)`；人工编辑用 `revision` 乐观锁；正式版部分索引跳过草稿 |
| `executions` | 运行实例、状态树与 1:1 流程输出 | 主键 `tenantId_executionId`、`fillfactor=75`、`xmin::text` CAS、`pending_actions`/`recent_event_ids`、活跃态与 `QUEUED` 部分索引 |
| `task_outputs` | 节点输出与幂等执行回执 | 主键 `tenantId_taskRunId_attempt` + `outcome_state`，防重试/轮询误短路并支撑按引用精准读 |
| `triggers` | 定时配置与多上游汇聚窗口状态 | `record_type`（`CONFIG`/`WINDOW`）多态合表，强制 `tenant_id` 隔离 |

## 宿主接入与 SPI

宿主引入单一根依赖 `org.flow:flow:<version>`，配置 `datasources.flow`（由业务侧预建 4 表，默认自动排除 DBChange 监听）、Pulsar 与 Temporal（已装 `paas-temporal` 时自动复用宿主 `WorkflowClient`/`ScheduleClient` Bean，并在内部托管 Flow 专属私有 `WorkerFactory`，未装时按 `flow.runtime.temporal-uri` 或 `temporal.uri` 自动兜底，零 Redis/Redisson 侵入；运行期通道参数统一归口 `flow.runtime.*`，并强制校验 `taskAckTimeoutMillis >= maxAllowedTaskTimeoutMillis + 60s`）；按需提供最多 3 个极薄 SPI：

1. `FlowSessionResolver<S, U>`：异步节点执行时按 `(tenantId, actorId, labels)` 还原宿主 Session；
2. `FlowNodeValidator`（可选）：业务域保存/发布前存在性预校验；
3. `StorageInterface`（可选，默认 `NoopStorage`）：大对象或文件溢写存储。

## 常用构建与验证命令

使用固定 Gradle Wrapper 9.7.1 与环境 JDK（当前 Java 25）：

```bash
# 编译、打包与依赖隔离守卫（禁止 hibernate-validator / org.redisson 等违规依赖）
./gradlew classes jar verifyRuntimeIsolation
# 重新生成 4 表 jOOQ 对象（自动拉起并清理临时 PG 17 容器）
bash scripts/generate-jooq.sh
# 运行隔离门禁验证（自动拉起并清理临时 PG 17 容器）
bash scripts/verify-flow.sh
bash scripts/verify-flow.sh --full-regression
# 离线导出插件 Schema（显式指定外部插件目录，空目录仅导内置插件）
./gradlew :tooling:exportPluginSchemas -PschemaPlugins=/absolute/path/plugins
```
