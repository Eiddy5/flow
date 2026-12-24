# ADR 0143 收敛内嵌运行时角色、强化多 Pod 失活与宿主隔离

## 状态

Accepted。修订 ADR 0141 与 ADR 0142 的局部条款。

## 背景

在完成配置收敛（ADR 0141）与日志链路移除（ADR 0142）后，对外接入边界已收敛为单一内嵌框架库，但进程内仍残留多处上游独立服务端/微服务遗留设计：

1. **多 Pod 失活脑裂风险**：`ServerInstanceFactory` 固定返回 `ServerInstance.Type.STANDALONE`，而 `ServiceLivenessManager.DefaultStateTransitionFailureCallback` 对 `STANDALONE` 节点会强行将失活状态覆写回 `RUNNING`。当宿主横向扩展为多个对等 Pod 时，若某节点因长时 GC/网络中断被其它节点标为 `DISCONNECTED`/`NOT_RUNNING` 并重投其任务，该节点恢复后仍强行覆写为 `RUNNING`，存在重复执行风险。
2. **宿主容器生命周期与监控侵入**：`FlowContext.Initializer.shutdown()` 在 `FlowEngine` 未启动时仍保留调用 `applicationContext.close()` 的兜底分支；同时 `GlobalTagsConfigurer` 向宿主 `SimpleMeterRegistry` 全局打 `server_type=STANDALONE` 标签，`MeterRegistryBinderFactory` 以 `@Primary` 抢占注册 JVM/VirtualThread 指标 Binder。
3. **双 Worker 与独立进程空壳残留**：内嵌模式下全部任务共享同一 JVM 与 `datasources.flow` 连接池，为“不可信独立 Worker 进程隔离”设计的 `SystemWorker` + `__system__` 队列已无安全边界意义，反而使每个 Pod 额外多出 2 套线程池、1 条数据库队列轮询和 1 条心跳记录；同时还残留了 `ServerType`、`ServerInstance.Type`、`MaintenanceService`（仅 `NoopMaintenanceService`）、`EditionProvider`（OSS/EE）、重复队列保护配置（`MessageProtectionConfiguration`）、`RunContext.sdk()` 反向 HTTP SDK 与零调用方的在线 Maven 插件下载器（`LocalPluginManager`/`MavenPluginDownloader`）。

## 选项

1. 保持现状，仅在文档中提醒宿主规避。缺点：多 Pod STW 恢复脑裂与异常兜底误关宿主均属于生产级风险，双 Worker 与空壳也会持续带来线程和 DB 轮询浪费。
2. 直接从结构上修复多 Pod 失活与宿主隔离、合并 `SystemWorker` 到 `WorkerAgent` 并清理上述多服务空壳与重复配置；保留文件预览渲染器（`FileRenderer` 与 `ServerConfig.preview`）、`flow.url`/`UriProvider`（Webhook 链接生成）以及多 Pod 协同必需的三角色心跳、任务重投、VNodes 分片与广播取消能力。采用。

## 决定

- **多 Pod 失活防脑裂与禁止关闭宿主容器**：
  - `ServiceLivenessManager.DefaultStateTransitionFailureCallback` 移除 `STANDALONE` 强行覆写 `RUNNING` 分支；心跳状态转换失败时统一按多 Pod 失活语义处理，标记跳过优雅等待（当远端已 `NOT_RUNNING`/`INACTIVE`）并调用 `flowContext.shutdown()` 仅停止本节点引擎。
  - `FlowContext.Initializer.shutdown()` 彻底移除 `applicationContext.close()` 兜底调用；仅当 `FlowEngine` 存在且已启动时请求停止引擎，任何场景下绝不关闭宿主 `ApplicationContext`。
  - 删除 `GlobalTagsConfigurer` 与 `MeterRegistryBinderFactory`，避免污染宿主全局 Micrometer 标签或抢占 `@Primary` JVM Binder。
- **合并 `SystemWorker` 到 `WorkerAgent`**：
  - 删除 `org.flow.core.runners.SystemWorker`、`org.flow.worker.systemworker.SystemWorker`、`SystemTask`、`ServiceType.SYSTEM_WORKER`、`WorkerQueues.SYSTEM_ID` 与 `WorkerQueueRouting.forSystem()/isSystem()`。
  - `PurgeExecutions`、`PurgeFlows`、`PurgeStorage` 与 `PurgeTask` 改为普通 `RunnableTask`，由 `WorkerAgent` 在默认队列统一消费。
  - `FlowEngine` 协调的运行角色从 4 类收敛为 3 类（`Executor`、`Worker`、`Scheduler`）。
- **移除多进程类型枚举、运维/商业版空壳与重复配置**：
  - 删除 `ServerType` 枚举与 `FlowContext.getServerType()`；`ServerInstance` 移除 `Type` 枚举字段并增加 `@JsonIgnoreProperties(ignoreUnknown = true)` 容忍既有表记录中的旧字段；`ServerInstanceFactory` 移除硬编码 `micronaut.server.port` / `endpoints.all.port` 元数据。
  - 删除 `MaintenanceService` 及其在 `DefaultExecutor`、`DefaultScheduler`、`AbstractWorker`、`WorkerAgent` 中的空监听代码；删除 `EditionProvider` 与 `FlowContext.getEdition()`。
  - 删除重复的 `MessageProtectionConfiguration`（统一归口 `flow.queue.message-protection.*`）、`FlowContext` 中遗留的 `flow.worker.max-num-threads`/`getWorkerMaxNumThreads()`/`injectWorkerConfigs()`（统一归口 `flow.engine.worker-threads`）以及 `ServerConfig.Standalone`。
- **清理零调用方的独立服务端扩展**：
  - 删除反向 HTTP `SDK`、`RunContextSDKFactory` 与 `RunContext.sdk()`。
  - 删除在线 Maven 插件下载器（`PluginManager`、`LocalPluginManager`、`MavenPluginDownloader`、`MavenPluginRepositoryConfig`、`PluginArtifactMetadata`、`PluginResolutionResult`），保留供 Schema 打包与文件预览使用的 `PluginArtifact`、文件预览渲染器（`FileRenderer`/`FilePreview`/`ServerConfig.preview`）及 `flow.url`/`UriProvider`。

## 理由

- 彻底消除多 Pod 场景下 `STANDALONE` 强行复活导致的重复执行风险，并从代码结构上保证嵌入式框架绝不关闭宿主应用容器或篡改宿主监控注册表。
- 每个 Pod 减少 `SystemWorker` 对应的 2 套线程池、1 条持续轮询数据库的 JDBC 队列和 1 条定时心跳写入，资源更轻量且语义更聚焦。

## 后果与验证

- `FlowEngine` 启动与停止顺序收敛为 `Scheduler` → `Worker` → `Executor` 三类角色。
- `FlowContext.shutdown()` 在任何情况下均保持宿主 `ApplicationContext` 运行状态。
- 需通过 `FlowContextTest`、`ServiceLivenessManagerTest`、`FlowEngineTest`、`WorkerQueueServiceTest` 及 `bash docs/harness/verify-flow.sh --full-regression` 全量回归验证。
