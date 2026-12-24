package org.flow.core.runtime.runner;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.flow.core.models.Label;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.models.tasks.Output;
import org.flow.core.models.tasks.RunnableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.runners.RunContext;
import org.flow.core.runners.RunContextFactory;
import org.flow.core.runtime.engine.support.EngineStateStore;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.LoopRunMeta;
import org.flow.core.runtime.model.TaskOutputReceipt;
import org.flow.core.runtime.persistence.ExecutionCasRepository;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.persistence.TaskOutputRepository;
import org.flow.core.runtime.ports.FlowSessionResolver;
import org.flow.core.runtime.ports.FlowTransportPort;
import org.flow.core.serializers.JacksonMapper;
import org.flow.plugin.api.exceptions.FlowNodeException;
import org.paas.common.util.StringUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Requires;
import jakarta.annotation.Nullable;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 单任务隔离执行器，负责在工作节点上以尝试级幂等、按需上游输出加载、限时中断与双保险防漏杀机制
 * 执行单个叶子/业务 {@link RunnableTask}，落盘 {@link TaskOutputReceipt} 并同步回报 {@code TASK_RESULT}。
 */
@Singleton
@Requires(beans = { TaskOutputRepository.class, ExecutionCasRepository.class, FlowTransportPort.class })
public class FlowTaskRunner implements AutoCloseable {
    /** {@code taskPayload} 中存放任务定义（Map / Task / JSON 字符串）的标准键名。 */
    public static final String PAYLOAD_KEY_TASK = "task";
    /** {@code taskPayload} 中存放任务 JSON 字符串的可选键名。 */
    public static final String PAYLOAD_KEY_TASK_JSON = "taskJson";
    /** {@code taskPayload} 中存放静态引用上游步骤标识集合的可选键名。 */
    public static final String PAYLOAD_KEY_REFERENCED_TASK_IDS = "referencedTaskIds";
    /** {@code taskPayload} 中存放执行标签映射的可选键名。 */
    public static final String PAYLOAD_KEY_LABELS = "labels";
    /** {@code taskPayload} 中存放步骤运行值（循环/分支）的可选键名。 */
    public static final String PAYLOAD_KEY_TASK_RUN_VALUE = "taskRunValue";
    /** {@code taskPayload} 中存放步骤迭代次数的可选键名。 */
    public static final String PAYLOAD_KEY_TASK_RUN_ITERATION = "taskRunIteration";
    /** {@code taskPayload} 中存放父步骤运行记录标识的可选键名。 */
    public static final String PAYLOAD_KEY_PARENT_TASK_RUN_ID = "parentTaskRunId";
    /** {@code taskPayload} 中标记是否允许在终态后继续执行（如 {@code afterExecution}）的可选键名。 */
    public static final String PAYLOAD_KEY_FORCE_EXECUTION = "forceExecution";

    /** {@code TASK_RESULT} 的 {@code triggerMeta} 中标记失败是否可重试的键名。 */
    public static final String RESULT_META_RETRYABLE = "retryable";
    /** {@code TASK_RESULT} 的 {@code triggerMeta} 中透传业务或技术错误码的键名。 */
    public static final String RESULT_META_ERROR_CODE = "errorCode";
    /** {@code TASK_RESULT} 的 {@code triggerMeta} 中标记是否超时的键名。 */
    public static final String RESULT_META_TIMED_OUT = "timedOut";
    /** 失败回执在 {@code task_outputs.value} 中持久化错误元数据的受控内置键名（绝不暴露给业务输出）。 */
    public static final String RECEIPT_FAILURE_META_KEY = "__flow_failure_meta";

    /** 超时失败错误码。 */
    public static final String ERROR_CODE_TIMEOUT = "TASK_TIMEOUT";
    /** 输出超过字节上限错误码。 */
    public static final String ERROR_CODE_OUTPUT_TOO_LARGE = "OUTPUT_SIZE_EXCEEDED";
    /** 任务定义缺失或非可执行叶子节点错误码。 */
    public static final String ERROR_CODE_TASK_NOT_RUNNABLE = "TASK_NOT_RUNNABLE";
    /** 任务被外部终止错误码。 */
    public static final String ERROR_CODE_KILLED = "TASK_KILLED";

    private static final long SHUTDOWN_AWAIT_SECONDS = 5L;

    private static Logger log = LoggerFactory.getLogger(FlowTaskRunner.class);
    private static Pattern OUTPUT_REFERENCE_PATTERN = Pattern.compile(
        "\\boutputs\\s*(?:\\.\\s*([A-Za-z0-9_-]+)|\\[\\s*['\"]([^'\"]+)['\"]\\s*\\])"
    );
    private static ConcurrentHashMap<Class<?>, List<Field>> INJECTABLE_FIELDS_CACHE = new ConcurrentHashMap<>();

    private TaskOutputRepository taskOutputRepository;
    private ExecutionCasRepository executionCasRepository;
    private FlowTransportPort flowTransportPort;
    private RunContextFactory runContextFactory;
    private FlowClock clock;
    private FlowSessionResolver<?, ?> sessionResolver;
    private ApplicationContext applicationContext;
    private FlowDefinitionRepository flowDefinitionRepository;
    private FlowTaskRunnerProperties properties;
    private ExecutorService executorService;
    private boolean ownsExecutor;
    private Cache<String, Boolean> killedExecutionCache;
    private Cache<String, Boolean> killedTaskRunCache;
    private ConcurrentHashMap<String, InFlightHandle> inFlightTasks;

    /**
     * Micronaut 容器注入构造器，按配置参数初始化内部工作线程池与 Caffeine 终止缓存。
     *
     * @param taskOutputRepository 节点尝试产出回执仓储；不能为 {@code null}
     * @param executionCasRepository 执行实例 CAS 仓储；不能为 {@code null}
     * @param flowTransportPort 同步消息传输端口；不能为 {@code null}
     * @param runContextFactory 任务运行上下文工厂；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     * @param sessionResolver 可选宿主会话解析器；允许为 {@code null}
     * @param applicationContext 可选 Micronaut 应用上下文，用于向业务节点注入 {@code @Inject} 依赖；允许为 {@code null}
     * @param flowDefinitionRepository 可选流程定义仓储，用于在载荷未携带任务定义时兜底查库；允许为 {@code null}
     * @param properties 可选运行器配置；为 {@code null} 时使用默认配置
     */
    @Inject
    public FlowTaskRunner(
        TaskOutputRepository taskOutputRepository,
        ExecutionCasRepository executionCasRepository,
        FlowTransportPort flowTransportPort,
        RunContextFactory runContextFactory,
        FlowClock clock,
        @Nullable FlowSessionResolver<?, ?> sessionResolver,
        @Nullable ApplicationContext applicationContext,
        @Nullable FlowDefinitionRepository flowDefinitionRepository,
        @Nullable FlowTaskRunnerProperties properties
    ) {
        this(
            taskOutputRepository,
            executionCasRepository,
            flowTransportPort,
            runContextFactory,
            clock,
            sessionResolver,
            applicationContext,
            flowDefinitionRepository,
            properties,
            null
        );
    }

    /**
     * 完整构造器，允许单测或高级场景注入自定义 {@link ExecutorService} 与自定义运行参数。
     *
     * @param taskOutputRepository 节点尝试产出回执仓储；不能为 {@code null}
     * @param executionCasRepository 执行实例 CAS 仓储；不能为 {@code null}
     * @param flowTransportPort 同步消息传输端口；不能为 {@code null}
     * @param runContextFactory 任务运行上下文工厂；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     * @param sessionResolver 可选宿主会话解析器；允许为 {@code null}
     * @param applicationContext 可选 Micronaut 应用上下文；允许为 {@code null}
     * @param flowDefinitionRepository 可选流程定义仓储；允许为 {@code null}
     * @param properties 可选运行器配置；为 {@code null} 时使用 {@link FlowTaskRunnerProperties#defaults()}
     * @param customExecutorService 可选外部线程池；为 {@code null} 时由运行器内部创建并在 {@link #close()} 时关闭
     * @throws NullPointerException 当必填核心依赖为 {@code null} 时抛出
     */
    public FlowTaskRunner(
        TaskOutputRepository taskOutputRepository,
        ExecutionCasRepository executionCasRepository,
        FlowTransportPort flowTransportPort,
        RunContextFactory runContextFactory,
        FlowClock clock,
        @Nullable FlowSessionResolver<?, ?> sessionResolver,
        @Nullable ApplicationContext applicationContext,
        @Nullable FlowDefinitionRepository flowDefinitionRepository,
        @Nullable FlowTaskRunnerProperties properties,
        @Nullable ExecutorService customExecutorService
    ) {
        this.taskOutputRepository = Objects.requireNonNull(taskOutputRepository, "taskOutputRepository must not be null");
        this.executionCasRepository = Objects.requireNonNull(executionCasRepository, "executionCasRepository must not be null");
        this.flowTransportPort = Objects.requireNonNull(flowTransportPort, "flowTransportPort must not be null");
        this.runContextFactory = Objects.requireNonNull(runContextFactory, "runContextFactory must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.sessionResolver = sessionResolver;
        this.applicationContext = applicationContext;
        this.flowDefinitionRepository = flowDefinitionRepository;
        this.properties = properties == null ? FlowTaskRunnerProperties.defaults() : properties;
        if (customExecutorService == null) {
            this.executorService = createDefaultExecutor(this.properties.getWorkerThreads());
            this.ownsExecutor = true;
        } else {
            this.executorService = customExecutorService;
            this.ownsExecutor = false;
        }
        this.killedExecutionCache = Caffeine.newBuilder()
            .expireAfterWrite(this.properties.getKilledCacheTtlMillis(), TimeUnit.MILLISECONDS)
            .maximumSize(this.properties.getKilledCacheMaxSize())
            .build();
        this.killedTaskRunCache = Caffeine.newBuilder()
            .expireAfterWrite(this.properties.getKilledCacheTtlMillis(), TimeUnit.MILLISECONDS)
            .maximumSize(this.properties.getKilledCacheMaxSize())
            .build();
        this.inFlightTasks = new ConcurrentHashMap<>();
    }

    /**
     * 将目标执行实例写入本机 Caffeine 终止缓存，阻断尚未启动或随后到达的同实例任务。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @throws IllegalArgumentException 当 {@code tenantId} 或 {@code executionId} 为空白时抛出
     */
    public void markExecutionKilled(String tenantId, String executionId) {
        requireText(tenantId, "tenantId");
        requireText(executionId, "executionId");
        killedExecutionCache.put(executionKey(tenantId, executionId), Boolean.TRUE);
    }

    /**
     * 判断指定执行实例是否已命中本机终止缓存。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 已在终止缓存中返回 {@code true}，否则返回 {@code false}
     */
    public boolean isExecutionKilled(String tenantId, String executionId) {
        requireText(tenantId, "tenantId");
        requireText(executionId, "executionId");
        return Boolean.TRUE.equals(killedExecutionCache.getIfPresent(executionKey(tenantId, executionId)));
    }

    /**
     * 将目标步骤运行记录写入本机局部终止缓存，用于局部兄弟定向 {@code KILL} 先于任务派发到达时阻断后续执行。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @throws IllegalArgumentException 当任意标识为空白时抛出
     */
    public void markTaskRunKilled(String tenantId, String executionId, String taskRunId) {
        requireText(tenantId, "tenantId");
        requireText(executionId, "executionId");
        requireText(taskRunId, "taskRunId");
        killedTaskRunCache.put(taskRunKey(tenantId, executionId, taskRunId), Boolean.TRUE);
    }

    /**
     * 判断指定步骤运行记录是否已命中本机局部终止缓存。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @return 已在局部终止缓存中返回 {@code true}，否则返回 {@code false}
     */
    public boolean isTaskRunKilled(String tenantId, String executionId, String taskRunId) {
        requireText(tenantId, "tenantId");
        requireText(executionId, "executionId");
        requireText(taskRunId, "taskRunId");
        return Boolean.TRUE.equals(killedTaskRunCache.getIfPresent(taskRunKey(tenantId, executionId, taskRunId)));
    }

    /**
     * 响应 {@code flow_control} 的 {@code KILL} 广播：
     * 全实例终止时先写入 {@code killedExecutionCache}；局部兄弟定向终止时逐一写入 {@code killedTaskRunCache}，
     * 再精准中断匹配的本机在途任务线程并触发 {@link RunnableTask#kill()} 钩子，彻底消除乱序漏杀窗口。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskRunIds 指定需要中断的步骤运行记录标识集合；为 {@code null} 或空集合表示全实例终止
     * @return 本次实际触发中断的本机在途任务数量
     * @throws IllegalArgumentException 当 {@code tenantId} 或 {@code executionId} 为空白时抛出
     */
    public int interruptLocal(String tenantId, String executionId, @Nullable Set<String> taskRunIds) {
        requireText(tenantId, "tenantId");
        requireText(executionId, "executionId");
        boolean killWholeExecution = taskRunIds == null || taskRunIds.isEmpty();
        if (killWholeExecution) {
            markExecutionKilled(tenantId, executionId);
        } else {
            for (String targetTaskRunId : taskRunIds) {
                if (targetTaskRunId != null && !targetTaskRunId.isBlank()) {
                    markTaskRunKilled(tenantId, executionId, targetTaskRunId);
                }
            }
        }

        int interruptedCount = 0;
        for (InFlightHandle handle : inFlightTasks.values()) {
            if (!tenantId.equals(handle.tenantId()) || !executionId.equals(handle.executionId())) {
                continue;
            }
            if (!killWholeExecution && !taskRunIds.contains(handle.taskRunId())) {
                continue;
            }
            if (handle.cancelForKill()) {
                interruptedCount++;
            }
        }
        return interruptedCount;
    }

    /**
     * 返回当前本机在途任务数量，供监控或测试核验在途表严格清理。
     *
     * @return 在途任务计数
     */
    public int inFlightCount() {
        return inFlightTasks.size();
    }

    /**
     * 按 9 步防漏杀、尝试级幂等与限时中断流水线执行单个叶子任务派发事件，
     * 落盘 {@link TaskOutputReceipt} 并同步回报 {@code TASK_RESULT}。
     *
     * @param event 叶子任务派发事件；不能为 {@code null}
     * @return 本次尝试的结构化执行结果 {@link TaskExecutionOutcome}
     * @throws NullPointerException 当 {@code event} 为 {@code null} 时抛出
     */
    public TaskExecutionOutcome execute(FlowTaskDispatchEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        String tenantId = event.tenantId();
        String executionId = event.executionId();
        String taskId = event.taskId();
        String taskRunId = event.taskRunId();
        int attempt = event.attempt();
        boolean forceExecution = readForceExecution(event.taskPayload());

        // Step 1: 先登记本机在途表，避免错过并发到达的 KILL 广播
        InFlightHandle handle = new InFlightHandle(tenantId, executionId, taskRunId, attempt);
        String inFlightKey = event.messageKey();
        inFlightTasks.put(inFlightKey, handle);

        try {
            // Step 2: 检查本地整实例/步骤级终止缓存与在途句柄终止标记；命中跳过业务并落 KILLED 回执回报收敛
            if (!forceExecution && isKilledLocally(tenantId, executionId, taskRunId, handle)) {
                return persistAndPublishKilled(event, "Task already marked killed locally");
            }

            // Step 3: 查询数据库 ExecutionEnvelope 预检实例状态
            Optional<ExecutionEnvelope> maybeEnvelope = executionCasRepository.loadEnvelope(tenantId, executionId);
            if (maybeEnvelope.isEmpty()) {
                long now = clock.nowMillis();
                log.debug("Dropping task dispatch for missing execution {}:{}", tenantId, executionId);
                return TaskExecutionOutcome.dropped(
                    tenantId,
                    executionId,
                    taskId,
                    taskRunId,
                    attempt,
                    State.Type.KILLED,
                    "Execution not found",
                    now
                );
            }
            ExecutionEnvelope envelope = maybeEnvelope.get();
            Execution execution = envelope.execution();
            State.Type currentExecState = resolveExecutionState(execution);
            if (!forceExecution) {
                if (currentExecState == State.Type.KILLING || currentExecState == State.Type.KILLED) {
                    markExecutionKilled(tenantId, executionId);
                    return persistAndPublishKilled(event, "Execution is in " + currentExecState + " state");
                }
                if (currentExecState.isTerminated()) {
                    long now = clock.nowMillis();
                    log.debug("Dropping stale task dispatch for terminated execution {}:{} ({})", tenantId, executionId, currentExecState);
                    return TaskExecutionOutcome.dropped(
                        tenantId,
                        executionId,
                        taskId,
                        taskRunId,
                        attempt,
                        currentExecState,
                        "Execution already terminated in state " + currentExecState,
                        now
                    );
                }
            }

            // Step 3b: 无论执行是否终态，均预检目标 TaskRun 状态：
            // 1) 若目标 TaskRun 为 KILLING（被局部兄弟定向中断），写入本地缓存并落 KILLED 回执同步回报收敛；
            // 2) 若目标 TaskRun 已处于终态，直接丢弃防止被显式中断的短退避兄弟复活。
            TaskRun targetTaskRun = findTaskRun(execution, taskRunId);
            if (targetTaskRun != null && targetTaskRun.getState() != null) {
                State.Type taskRunState = targetTaskRun.getState().getCurrent();
                if (!forceExecution && taskRunState == State.Type.KILLING) {
                    markTaskRunKilled(tenantId, executionId, taskRunId);
                    return persistAndPublishKilled(event, "TaskRun is in KILLING state");
                }
                if (targetTaskRun.getState().isTerminated()) {
                    long now = clock.nowMillis();
                    log.debug(
                        "Dropping stale task dispatch for already terminated taskRun {} in execution {}:{} ({})",
                        taskRunId,
                        tenantId,
                        executionId,
                        taskRunState
                    );
                    return TaskExecutionOutcome.dropped(
                        tenantId,
                        executionId,
                        taskId,
                        taskRunId,
                        attempt,
                        taskRunState,
                        "TaskRun already terminated in state " + taskRunState,
                        now
                    );
                }
            }

            // Step 4: C8 精准 (tenantId, taskRunId, attempt) 回执检查，命中直接补发（含还原失败元数据）并跳过业务执行
            Optional<TaskOutputReceipt> existingReceipt = taskOutputRepository.findReceipt(tenantId, taskRunId, attempt);
            if (existingReceipt.isPresent()) {
                return replayExistingReceipt(event, existingReceipt.get());
            }

            // Step 5 & 6a: 解析任务定义、静态抽取引用上游并按需查询最新上游输出，合并内联步骤产出
            Task task;
            try {
                task = resolveTask(event);
            } catch (Exception e) {
                return persistAndPublishFailure(
                    event,
                    resolveErrorMessage(e, "Failed to deserialize task definition"),
                    ERROR_CODE_TASK_NOT_RUNNABLE,
                    false,
                    false
                );
            }
            if (!(task instanceof RunnableTask<?> runnableTask)) {
                return persistAndPublishFailure(
                    event,
                    "Task '" + taskId + "' is not a RunnableTask",
                    ERROR_CODE_TASK_NOT_RUNNABLE,
                    false,
                    false
                );
            }

            injectTaskDependencies(runnableTask);
            handle.attachTask(runnableTask);

            if (!forceExecution && isKilledLocally(tenantId, executionId, taskRunId, handle)) {
                return persistAndPublishKilled(event, "Task killed before start");
            }

            Set<String> referencedTaskIds = collectReferencedTaskIds(event, task);
            Map<String, TaskOutputReceipt> upstreamOutputs = referencedTaskIds.isEmpty()
                ? Collections.emptyMap()
                : taskOutputRepository.findLatestByTaskIds(tenantId, executionId, referencedTaskIds);
            Map<String, Map<String, Object>> inlineOutputs = EngineStateStore.load(execution).inlineOutputs();

            Map<String, String> labels = resolveLabels(event, execution);
            Map<String, Object> variables = buildRunVariables(event, envelope, task, inlineOutputs, upstreamOutputs, labels);
            RunContext runContext = runContextFactory.of(task, variables);
            DefaultFlowNodeContext nodeContext = DefaultFlowNodeContext.create(
                tenantId,
                event.actorId(),
                executionId,
                taskRunId,
                attempt,
                runContext,
                labels,
                sessionResolver
            );

            // Step 6b: 提交受控线程池并以 effectiveTimeoutMillis 限时等待
            long effectiveTimeoutMillis = event.timeoutMillis() != null
                ? event.timeoutMillis()
                : properties.getDefaultTaskTimeoutMillis();

            return runWithTimeoutAndPublish(event, handle, runnableTask, runContext, nodeContext, effectiveTimeoutMillis, forceExecution);
        } finally {
            // Step 9: 严格清理本机在途表
            inFlightTasks.remove(inFlightKey, handle);
        }
    }

    /**
     * 优雅关闭由本运行器创建的内部工作线程池；若使用外部传入的线程池则不主动关闭。
     */
    @Override
    @PreDestroy
    public void close() {
        if (!ownsExecutor) {
            return;
        }
        executorService.shutdown();
        try {
            if (!executorService.awaitTermination(SHUTDOWN_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                executorService.shutdownNow();
            }
        } catch (InterruptedException e) {
            executorService.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 在受控线程池内限时执行业务任务，处理正常完成、输出大小护栏、超时中断、终止中断与异常分类，
     * 随后落盘回执并同步回报 {@code TASK_RESULT}。
     *
     * @param event 派发事件
     * @param handle 本机在途句柄
     * @param runnableTask 待执行叶子任务实例
     * @param runContext 当前任务独立运行上下文
     * @param nodeContext 当前任务业务节点上下文
     * @param effectiveTimeoutMillis 生效超时毫秒数
     * @param forceExecution 是否忽略实例终止标记
     * @return 结构化任务执行结果
     */
    private TaskExecutionOutcome runWithTimeoutAndPublish(
        FlowTaskDispatchEvent event,
        InFlightHandle handle,
        RunnableTask<?> runnableTask,
        RunContext runContext,
        DefaultFlowNodeContext nodeContext,
        long effectiveTimeoutMillis,
        boolean forceExecution
    ) {
        Future<Output> future = executorService.submit(() -> {
            try (FlowNodeContextHolder.Scope scope = FlowNodeContextHolder.bind(nodeContext)) {
                return runnableTask.run(runContext);
            } finally {
                safeCleanupRunContext(runContext);
            }
        });
        handle.attachFuture(future);

        try {
            Output output = future.get(effectiveTimeoutMillis, TimeUnit.MILLISECONDS);
            if (!forceExecution && isKilledLocally(event.tenantId(), event.executionId(), event.taskRunId(), handle)) {
                return persistAndPublishKilled(event, "Task execution killed");
            }

            State.Type outcomeState = (output != null && output.finalState().isPresent())
                ? output.finalState().get()
                : State.Type.SUCCESS;
            Map<String, Object> outputMap = convertOutputToMap(output);

            // 输出字节上限护栏校验（默认 256KB）
            int serializedSize = measureOutputBytes(outputMap);
            if (serializedSize > properties.getMaxOutputBytes()) {
                return persistAndPublishFailure(
                    event,
                    "Task output size " + serializedSize + " bytes exceeds max limit of "
                        + properties.getMaxOutputBytes() + " bytes",
                    ERROR_CODE_OUTPUT_TOO_LARGE,
                    false,
                    false
                );
            }

            long completedAt = clock.nowMillis();
            TaskOutputReceipt receipt = TaskOutputReceipt.from(
                event.tenantId(),
                event.executionId(),
                event.taskId(),
                event.taskRunId(),
                event.attempt(),
                outcomeState,
                outputMap,
                null,
                completedAt
            );
            taskOutputRepository.upsertReceipt(receipt);
            FlowAdvanceEvent advanceEvent = FlowAdvanceEvent.taskResult(
                StringUtil.newId(),
                event.tenantId(),
                event.executionId(),
                event.taskRunId(),
                event.attempt(),
                outcomeState,
                outputMap,
                null,
                completedAt
            );
            flowTransportPort.publishAdvanceSync(advanceEvent);
            return TaskExecutionOutcome.completed(
                event.tenantId(),
                event.executionId(),
                event.taskId(),
                event.taskRunId(),
                event.attempt(),
                outcomeState,
                outputMap,
                completedAt
            );
        } catch (TimeoutException e) {
            handle.cancelForTimeout();
            if (!forceExecution && isKilledLocally(event.tenantId(), event.executionId(), event.taskRunId(), handle)) {
                return persistAndPublishKilled(event, "Task execution killed");
            }
            return persistAndPublishFailure(
                event,
                "Task '" + event.taskId() + "' timed out after " + effectiveTimeoutMillis + " ms",
                ERROR_CODE_TIMEOUT,
                true,
                true
            );
        } catch (CancellationException e) {
            if (!forceExecution && isKilledLocally(event.tenantId(), event.executionId(), event.taskRunId(), handle)) {
                return persistAndPublishKilled(event, "Task execution killed");
            }
            return persistAndPublishFailure(
                event,
                "Task '" + event.taskId() + "' was cancelled",
                null,
                true,
                false
            );
        } catch (InterruptedException e) {
            handle.cancelForKill();
            if (!forceExecution && isKilledLocally(event.tenantId(), event.executionId(), event.taskRunId(), handle)) {
                return persistAndPublishKilled(event, "Task execution killed");
            }
            Thread.currentThread().interrupt();
            return persistAndPublishFailure(
                event,
                "Task '" + event.taskId() + "' interrupted while awaiting completion",
                null,
                true,
                false
            );
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (!forceExecution && isKilledLocally(event.tenantId(), event.executionId(), event.taskRunId(), handle)) {
                return persistAndPublishKilled(event, "Task execution killed");
            }
            FlowNodeException nodeException = unwrapFlowNodeException(cause);
            if (nodeException != null) {
                return persistAndPublishFailure(
                    event,
                    nodeException.getMessage(),
                    nodeException.getErrorCode(),
                    nodeException.isRetryable(),
                    false
                );
            }
            return persistAndPublishFailure(
                event,
                resolveErrorMessage(cause, "Task execution failed"),
                null,
                true,
                false
            );
        }
    }

    /**
     * 判断目标任务在当前节点是否已命中任一本地终止标记（整实例终止缓存、步骤级局部终止缓存或在途句柄标记）。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param taskRunId 步骤运行记录标识
     * @param handle 本机在途任务控制句柄
     * @return 命中任一本地终止标记返回 {@code true}，否则返回 {@code false}
     */
    private boolean isKilledLocally(String tenantId, String executionId, String taskRunId, InFlightHandle handle) {
        return handle.isKilled()
            || isExecutionKilled(tenantId, executionId)
            || isTaskRunKilled(tenantId, executionId, taskRunId);
    }

    /**
     * 落盘 {@link State.Type#KILLED} 尝试回执（保留内置错误元数据以便 C8 精确重放）并同步回报 {@code TASK_RESULT(KILLED)}。
     *
     * @param event 原始派发事件
     * @param reason 终止原因说明
     * @return {@link State.Type#KILLED} 结果对象
     */
    private TaskExecutionOutcome persistAndPublishKilled(FlowTaskDispatchEvent event, String reason) {
        long completedAt = clock.nowMillis();
        Map<String, Object> receiptValues = encodeFailureMetaValues(ERROR_CODE_KILLED, false, false);
        TaskOutputReceipt receipt = TaskOutputReceipt.from(
            event.tenantId(),
            event.executionId(),
            event.taskId(),
            event.taskRunId(),
            event.attempt(),
            State.Type.KILLED,
            receiptValues,
            reason,
            completedAt
        );
        taskOutputRepository.upsertReceipt(receipt);
        FlowAdvanceEvent advanceEvent = buildResultAdvanceEvent(
            event,
            State.Type.KILLED,
            Collections.emptyMap(),
            reason,
            ERROR_CODE_KILLED,
            false,
            false,
            completedAt
        );
        flowTransportPort.publishAdvanceSync(advanceEvent);
        return TaskExecutionOutcome.killed(
            event.tenantId(),
            event.executionId(),
            event.taskId(),
            event.taskRunId(),
            event.attempt(),
            reason,
            completedAt
        );
    }

    /**
     * 落盘 {@link State.Type#FAILED} 尝试回执（保留 {@code retryable}/{@code errorCode}/{@code timedOut} 供 C8 精确重放）
     * 并同步回报携带错误语义元数据的 {@code TASK_RESULT(FAILED)}。
     *
     * @param event 原始派发事件
     * @param errorMessage 错误描述摘要
     * @param errorCode 可选错误码；允许为 {@code null}
     * @param retryable 是否允许重试
     * @param timedOut 是否超时失败
     * @return {@link State.Type#FAILED} 结果对象
     */
    private TaskExecutionOutcome persistAndPublishFailure(
        FlowTaskDispatchEvent event,
        String errorMessage,
        @Nullable String errorCode,
        boolean retryable,
        boolean timedOut
    ) {
        long completedAt = clock.nowMillis();
        Map<String, Object> receiptValues = encodeFailureMetaValues(errorCode, retryable, timedOut);
        TaskOutputReceipt receipt = TaskOutputReceipt.from(
            event.tenantId(),
            event.executionId(),
            event.taskId(),
            event.taskRunId(),
            event.attempt(),
            State.Type.FAILED,
            receiptValues,
            errorMessage,
            completedAt
        );
        taskOutputRepository.upsertReceipt(receipt);
        FlowAdvanceEvent advanceEvent = buildResultAdvanceEvent(
            event,
            State.Type.FAILED,
            Collections.emptyMap(),
            errorMessage,
            errorCode,
            retryable,
            timedOut,
            completedAt
        );
        flowTransportPort.publishAdvanceSync(advanceEvent);
        return TaskExecutionOutcome.failed(
            event.tenantId(),
            event.executionId(),
            event.taskId(),
            event.taskRunId(),
            event.attempt(),
            errorMessage,
            errorCode,
            retryable,
            timedOut,
            completedAt
        );
    }

    /**
     * 基于已有 {@link TaskOutputReceipt} 执行 C8 幂等重放：剥离内置失败元数据键防止泄漏至业务输出，
     * 完整还原 {@code retryable}/{@code errorCode}/{@code timedOut} 并同步补发 {@code TASK_RESULT}。
     *
     * @param event 原始派发事件
     * @param receipt 已落盘的尝试回执
     * @return {@code replayedFromReceipt=true} 的结果对象
     */
    private TaskExecutionOutcome replayExistingReceipt(FlowTaskDispatchEvent event, TaskOutputReceipt receipt) {
        long now = clock.nowMillis();
        Map<String, Object> businessOutputs = stripInternalReceiptMeta(receipt.values());
        ReceiptFailureMeta failureMeta = extractFailureMeta(receipt.values());
        FlowAdvanceEvent replayEvent;
        if (failureMeta != null) {
            replayEvent = buildResultAdvanceEvent(
                event,
                receipt.outcomeState(),
                businessOutputs,
                receipt.errorMessage(),
                failureMeta.errorCode(),
                failureMeta.retryable(),
                failureMeta.timedOut(),
                now
            );
            flowTransportPort.publishAdvanceSync(replayEvent);
            return TaskExecutionOutcome.replayed(
                receipt,
                businessOutputs,
                failureMeta.errorCode(),
                failureMeta.retryable(),
                failureMeta.timedOut(),
                now
            );
        }
        replayEvent = FlowAdvanceEvent.taskResult(
            StringUtil.newId(),
            receipt.tenantId(),
            receipt.executionId(),
            receipt.taskRunId(),
            receipt.attempt(),
            receipt.outcomeState(),
            businessOutputs,
            receipt.errorMessage(),
            now
        );
        flowTransportPort.publishAdvanceSync(replayEvent);
        return TaskExecutionOutcome.replayed(receipt, businessOutputs, null, false, false, now);
    }

    /**
     * 将失败元数据编码为带内置保留键的回执值映射，供写入 {@code task_outputs.value}。
     *
     * @param errorCode 可选错误码
     * @param retryable 是否允许重试
     * @param timedOut 是否超时
     * @return 含 {@value #RECEIPT_FAILURE_META_KEY} 的不可变映射
     */
    private static Map<String, Object> encodeFailureMetaValues(
        @Nullable String errorCode,
        boolean retryable,
        boolean timedOut
    ) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(RESULT_META_RETRYABLE, retryable);
        if (errorCode != null && !errorCode.isBlank()) {
            meta.put(RESULT_META_ERROR_CODE, errorCode);
        }
        if (timedOut) {
            meta.put(RESULT_META_TIMED_OUT, true);
        }
        return Collections.unmodifiableMap(Map.of(RECEIPT_FAILURE_META_KEY, Collections.unmodifiableMap(meta)));
    }

    /**
     * 从回执值映射中解析内置失败元数据；若不存在内置元数据则返回 {@code null}。
     *
     * @param receiptValues 回执值映射；允许为 {@code null}
     * @return 解析得到的失败元数据，无元数据时返回 {@code null}
     */
    private static ReceiptFailureMeta extractFailureMeta(@Nullable Map<String, Object> receiptValues) {
        if (receiptValues == null || !receiptValues.containsKey(RECEIPT_FAILURE_META_KEY)) {
            return null;
        }
        Object raw = receiptValues.get(RECEIPT_FAILURE_META_KEY);
        if (!(raw instanceof Map<?, ?> metaMap)) {
            return null;
        }
        boolean retryable = Boolean.TRUE.equals(metaMap.get(RESULT_META_RETRYABLE));
        Object codeObj = metaMap.get(RESULT_META_ERROR_CODE);
        String errorCode = codeObj instanceof String code && !code.isBlank() ? code : null;
        boolean timedOut = Boolean.TRUE.equals(metaMap.get(RESULT_META_TIMED_OUT));
        return new ReceiptFailureMeta(errorCode, retryable, timedOut);
    }

    /**
     * 从回执值映射中剥离内置失败元数据键，确保业务可见的 {@code outputs} 映射干净无污染。
     *
     * @param receiptValues 原始回执值映射；允许为 {@code null}
     * @return 不含 {@value #RECEIPT_FAILURE_META_KEY} 的不可变业务输出映射
     */
    private static Map<String, Object> stripInternalReceiptMeta(@Nullable Map<String, Object> receiptValues) {
        if (receiptValues == null || receiptValues.isEmpty()) {
            return Collections.emptyMap();
        }
        if (!receiptValues.containsKey(RECEIPT_FAILURE_META_KEY)) {
            return receiptValues;
        }
        if (receiptValues.size() == 1) {
            return Collections.emptyMap();
        }
        Map<String, Object> cleaned = new LinkedHashMap<>(receiptValues.size());
        for (Map.Entry<String, Object> entry : receiptValues.entrySet()) {
            if (!RECEIPT_FAILURE_META_KEY.equals(entry.getKey())) {
                cleaned.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(cleaned);
    }

    /**
     * 构造携带错误可重试性与错误码元数据的 {@code TASK_RESULT} 推进事件。
     *
     * @param event 原始派发事件
     * @param outcomeState 结果状态
     * @param outputs 输出映射
     * @param errorMessage 错误摘要
     * @param errorCode 可选错误码
     * @param retryable 是否可重试
     * @param timedOut 是否超时
     * @param occurredAt 事件产生 UTC 毫秒时间戳
     * @return {@link FlowAdvanceEvent.Type#TASK_RESULT} 事件
     */
    private FlowAdvanceEvent buildResultAdvanceEvent(
        FlowTaskDispatchEvent event,
        State.Type outcomeState,
        Map<String, Object> outputs,
        @Nullable String errorMessage,
        @Nullable String errorCode,
        boolean retryable,
        boolean timedOut,
        long occurredAt
    ) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put(RESULT_META_RETRYABLE, retryable);
        if (errorCode != null && !errorCode.isBlank()) {
            meta.put(RESULT_META_ERROR_CODE, errorCode);
        }
        if (timedOut) {
            meta.put(RESULT_META_TIMED_OUT, true);
        }
        return FlowAdvanceEvent.from(
            StringUtil.newId(),
            event.tenantId(),
            event.executionId(),
            FlowAdvanceEvent.Type.TASK_RESULT,
            event.taskRunId(),
            event.attempt(),
            null,
            null,
            null,
            outcomeState,
            outputs,
            errorMessage,
            meta,
            occurredAt
        );
    }

    /**
     * 按优先级从 {@code taskPayload} 或兜底 {@link FlowDefinitionRepository} 解析当前步骤对应的 {@link Task} 实例。
     *
     * @param event 叶子任务派发事件
     * @return 解析并实例化得到的 {@link Task} 对象
     * @throws Exception 当任务定义缺失或反序列化失败时抛出
     */
    private Task resolveTask(FlowTaskDispatchEvent event) throws Exception {
        Map<String, Object> payload = event.taskPayload();
        if (payload != null && !payload.isEmpty()) {
            if (payload.containsKey(PAYLOAD_KEY_TASK)) {
                Object rawTask = payload.get(PAYLOAD_KEY_TASK);
                if (rawTask instanceof Task directTask) {
                    return directTask;
                }
                if (rawTask instanceof String taskJson) {
                    return deserializeTaskJson(taskJson);
                }
                if (rawTask instanceof Map<?, ?> taskMap) {
                    return deserializeTaskMap(taskMap);
                }
            }
            Object rawTaskJson = payload.get(PAYLOAD_KEY_TASK_JSON);
            if (rawTaskJson instanceof String taskJson && !taskJson.isBlank()) {
                return deserializeTaskJson(taskJson);
            }
            if (payload.get("type") instanceof String) {
                return deserializeTaskMap(payload);
            }
        }

        if (flowDefinitionRepository != null) {
            Optional<FlowWithSource> flowOpt = flowDefinitionRepository.findByRevision(
                event.tenantId(),
                event.flowId(),
                event.flowRevision(),
                true
            );
            if (flowOpt.isPresent()) {
                Task found = flowOpt.get().findTaskByTaskId(event.taskId());
                if (found != null) {
                    return cloneTaskViaJsonIfPossible(found);
                }
            }
        }

        throw new IllegalStateException(
            "Unable to resolve task definition for taskId='" + event.taskId() + "' in flow '" + event.flowId() + "'"
        );
    }

    /**
     * 将 JSON 字符串反序列化为具体 {@link Task} 实例；若插件注册表未收录该类型则按全限定类名兜底加载。
     *
     * @param taskJson 任务定义 JSON 文本；不能为 {@code null}
     * @return 反序列化后的 {@link Task} 实例
     * @throws Exception 当 JSON 解析或类型加载失败时抛出
     */
    private Task deserializeTaskJson(String taskJson) throws Exception {
        try {
            return JacksonMapper.ofJson().readValue(taskJson, Task.class);
        } catch (JsonProcessingException primaryFailure) {
            Map<String, Object> rawMap = JacksonMapper.toMap(taskJson);
            return deserializeTaskMapByClassName(rawMap, primaryFailure);
        }
    }

    /**
     * 将键值映射反序列化为具体 {@link Task} 实例；若插件注册表未收录该类型则按全限定类名兜底加载。
     *
     * @param rawMap 任务定义映射；不能为 {@code null}
     * @return 反序列化后的 {@link Task} 实例
     * @throws Exception 当映射转换或类型加载失败时抛出
     */
    private Task deserializeTaskMap(Map<?, ?> rawMap) throws Exception {
        try {
            return JacksonMapper.ofJson().convertValue(rawMap, Task.class);
        } catch (IllegalArgumentException primaryFailure) {
            return deserializeTaskMapByClassName(rawMap, primaryFailure);
        }
    }

    /**
     * 按映射中的 {@code type} 全限定类名直接反序列化为 {@link Task} 子类，兼容未注册到全局插件注册表的宿主或测试任务类。
     *
     * @param rawMap 任务属性映射
     * @param primaryFailure 首次经由插件注册表反序列化时的异常
     * @return 反序列化后的具体 {@link Task} 实例
     * @throws Exception 当 {@code type} 缺失、类不存在或非 {@link Task} 子类时抛出原始异常或加载异常
     */
    @SuppressWarnings("unchecked")
    private Task deserializeTaskMapByClassName(Map<?, ?> rawMap, Exception primaryFailure) throws Exception {
        Object typeObj = rawMap.get("type");
        if (!(typeObj instanceof String typeName) || typeName.isBlank()) {
            throw primaryFailure;
        }
        try {
            Class<?> loaded = Class.forName(typeName);
            if (!Task.class.isAssignableFrom(loaded)) {
                throw primaryFailure;
            }
            return JacksonMapper.ofJson().convertValue(rawMap, (Class<? extends Task>) loaded);
        } catch (ClassNotFoundException | IllegalArgumentException fallbackFailure) {
            primaryFailure.addSuppressed(fallbackFailure);
            throw primaryFailure;
        }
    }

    /**
     * 通过 JSON 往返克隆从流程定义缓存中读取的任务对象，隔离不同任务尝试间的属性缓存；若不可序列化则退回原对象。
     *
     * @param task 原始任务实例
     * @return 独立克隆后的任务实例或原实例
     */
    private Task cloneTaskViaJsonIfPossible(Task task) {
        try {
            String json = JacksonMapper.ofJson().writeValueAsString(task);
            return deserializeTaskJson(json);
        } catch (Exception ignored) {
            return task;
        }
    }

    /**
     * 使用 Micronaut {@link ApplicationContext} 向已实例化的 {@link RunnableTask} 注入 {@code @Inject} 依赖，
     * 并借助按类缓存的反射字段元数据对未经过 Micronaut 编译期注解处理的插件字段提供轻量注入兜底。
     *
     * @param runnableTask 待注入依赖的任务实例；不能为 {@code null}
     */
    private void injectTaskDependencies(RunnableTask<?> runnableTask) {
        if (applicationContext == null) {
            return;
        }
        applicationContext.inject(runnableTask);

        List<Field> injectableFields = INJECTABLE_FIELDS_CACHE.computeIfAbsent(
            runnableTask.getClass(),
            FlowTaskRunner::scanInjectableFields
        );
        for (Field field : injectableFields) {
            try {
                if (field.get(runnableTask) != null) {
                    continue;
                }
                Optional<?> bean = applicationContext.findBean(field.getType());
                if (bean.isPresent()) {
                    field.set(runnableTask, bean.get());
                }
            } catch (Exception e) {
                log.debug("Fallback @Inject skipped for field {} on {}", field.getName(), runnableTask.getClass().getName(), e);
            }
        }
    }

    /**
     * 扫描指定类型及其父类层次上全部标注了 {@link Inject} 的字段并预先开放访问权限，供缓存复用。
     *
     * @param taskClass 待扫描的任务类；不能为 {@code null}
     * @return 不可变的可注入字段列表
     */
    private static List<Field> scanInjectableFields(Class<?> taskClass) {
        List<Field> fields = new ArrayList<>();
        Class<?> cursor = taskClass;
        while (cursor != null && cursor != Object.class) {
            for (Field field : cursor.getDeclaredFields()) {
                if (!field.isAnnotationPresent(Inject.class)) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    fields.add(field);
                } catch (Exception e) {
                    log.debug("Unable to open @Inject field {} on {}", field.getName(), cursor.getName(), e);
                }
            }
            cursor = cursor.getSuperclass();
        }
        return List.copyOf(fields);
    }

    /**
     * 收集当前任务静态引用的上游步骤标识集合：
     * 优先直接消费 {@code taskPayload.referencedTaskIds}（若上游状态机已显式预抽取则跳过重复扫描与 JSON 序列化）；
     * 未显式提供时先扫描 {@code taskPayload} 中已有载荷，仅在载荷为直接传入的内存 {@link Task} 对象时回退扫描任务序列化文本。
     *
     * @param event 任务派发事件
     * @param task 已解析的任务对象
     * @return 去重后的上游步骤标识集合；无任何引用时返回空集合
     */
    private Set<String> collectReferencedTaskIds(FlowTaskDispatchEvent event, Task task) {
        Map<String, Object> payload = event.taskPayload();
        if (payload != null && payload.containsKey(PAYLOAD_KEY_REFERENCED_TASK_IDS)) {
            Object explicit = payload.get(PAYLOAD_KEY_REFERENCED_TASK_IDS);
            if (explicit instanceof Collection<?> explicitCollection) {
                Set<String> explicitIds = new LinkedHashSet<>();
                for (Object item : explicitCollection) {
                    if (item instanceof String id && !id.isBlank()) {
                        explicitIds.add(id);
                    }
                }
                return explicitIds;
            }
        }

        Set<String> referenced = new LinkedHashSet<>();
        boolean payloadContainedSerializedTask = false;
        if (payload != null && !payload.isEmpty()) {
            Object rawTask = payload.get(PAYLOAD_KEY_TASK);
            payloadContainedSerializedTask = (rawTask instanceof Map<?, ?> || rawTask instanceof String)
                || payload.get(PAYLOAD_KEY_TASK_JSON) instanceof String
                || payload.get("type") instanceof String;
            scanObjectForOutputReferences(payload, referenced);
        }
        if (!payloadContainedSerializedTask) {
            try {
                String taskJson = JacksonMapper.ofJson().writeValueAsString(task);
                extractOutputReferences(taskJson, referenced);
            } catch (Exception ignored) {
                // 不可序列化测试桩任务跳过 JSON 扫描，仍保留载荷扫描结果
            }
        }
        return referenced;
    }

    /**
     * 递归扫描映射、集合或字符串中的 Pebble {@code outputs} 引用并加入目标集合。
     *
     * @param node 待扫描对象；允许为 {@code null}
     * @param target 收集引用步骤标识的目标集合
     */
    private static void scanObjectForOutputReferences(@Nullable Object node, Set<String> target) {
        if (node == null) {
            return;
        }
        if (node instanceof String text) {
            extractOutputReferences(text, target);
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (PAYLOAD_KEY_REFERENCED_TASK_IDS.equals(entry.getKey())) {
                    continue;
                }
                scanObjectForOutputReferences(entry.getValue(), target);
            }
            return;
        }
        if (node instanceof Collection<?> collection) {
            for (Object item : collection) {
                scanObjectForOutputReferences(item, target);
            }
        }
    }

    /**
     * 从单段文本中正则提取 {@code outputs.<taskId>} 与 {@code outputs['<taskId>']} 形式的上游步骤标识。
     *
     * @param text 待扫描文本；允许为 {@code null}
     * @param target 收集引用步骤标识的目标集合
     */
    private static void extractOutputReferences(@Nullable String text, Set<String> target) {
        if (text == null || !text.contains("outputs")) {
            return;
        }
        Matcher matcher = OUTPUT_REFERENCE_PATTERN.matcher(text);
        while (matcher.find()) {
            String dotId = matcher.group(1);
            String bracketId = matcher.group(2);
            if (dotId != null && !dotId.isBlank()) {
                target.add(dotId);
            } else if (bracketId != null && !bracketId.isBlank()) {
                target.add(bracketId);
            }
        }
    }

    /**
     * 拼装任务独立 {@link RunContext} 变量映射，包含流程、执行（{@code startDate}/{@code endDate} 统一为 {@link Instant}）、
     * 任务、步骤运行记录、输入、用户变量、合并后的内联与持久化上游输出、标签及多层循环 {@code item} 栈。
     *
     * @param event 派发事件
     * @param envelope 数据库执行信封
     * @param task 任务对象
     * @param inlineOutputs 来自 {@link EngineStateStore} 的内联步骤产出映射
     * @param upstreamOutputs 按需查询到的持久化上游输出回执映射
     * @param labels 归一化标签映射
     * @return 供当前任务独享的变量映射
     */
    private Map<String, Object> buildRunVariables(
        FlowTaskDispatchEvent event,
        ExecutionEnvelope envelope,
        Task task,
        Map<String, Map<String, Object>> inlineOutputs,
        Map<String, TaskOutputReceipt> upstreamOutputs,
        Map<String, String> labels
    ) {
        Map<String, Object> variables = new LinkedHashMap<>();

        Map<String, Object> flowVar = new LinkedHashMap<>();
        flowVar.put("tenantId", event.tenantId());
        flowVar.put("id", event.flowId());
        flowVar.put("revision", event.flowRevision());
        variables.put("flow", Collections.unmodifiableMap(flowVar));

        Execution execution = envelope.execution();
        Map<String, Object> executionVar = new LinkedHashMap<>();
        executionVar.put("id", event.executionId());
        if (envelope.originalExecutionId() != null) {
            executionVar.put("originalId", envelope.originalExecutionId());
        } else if (execution.getOriginalId() != null) {
            executionVar.put("originalId", execution.getOriginalId());
        }
        executionVar.put("startDate", Instant.ofEpochMilli(envelope.startDate()));
        if (envelope.endDate() != null) {
            executionVar.put("endDate", Instant.ofEpochMilli(envelope.endDate()));
        }
        executionVar.put("state", resolveExecutionState(execution).name());
        variables.put("execution", Collections.unmodifiableMap(executionVar));

        Map<String, Object> taskVar = new LinkedHashMap<>();
        taskVar.put("id", event.taskId());
        taskVar.put("type", task.getType() != null ? task.getType() : task.getClass().getName());
        variables.put("task", Collections.unmodifiableMap(taskVar));

        Map<String, Object> taskRunVar = new LinkedHashMap<>();
        taskRunVar.put("id", event.taskRunId());
        taskRunVar.put("attemptsCount", event.attempt());
        Map<String, Object> payload = event.taskPayload();
        if (payload != null) {
            Object taskRunValue = payload.get(PAYLOAD_KEY_TASK_RUN_VALUE);
            if (taskRunValue != null) {
                taskRunVar.put("value", taskRunValue);
            }
            Object taskRunIteration = payload.get(PAYLOAD_KEY_TASK_RUN_ITERATION);
            if (taskRunIteration != null) {
                taskRunVar.put("iteration", taskRunIteration);
            }
            Object parentTaskRunId = payload.get(PAYLOAD_KEY_PARENT_TASK_RUN_ID);
            if (parentTaskRunId != null) {
                taskRunVar.put("parentId", parentTaskRunId);
            }
        }
        variables.put("taskrun", Collections.unmodifiableMap(taskRunVar));

        variables.put("inputs", event.inputs());
        variables.put("vars", filterUserVariables(event.variables()));
        variables.put("labels", labels);

        Map<String, Object> outputsVar = new LinkedHashMap<>();
        if (inlineOutputs != null && !inlineOutputs.isEmpty()) {
            for (Map.Entry<String, Map<String, Object>> entry : inlineOutputs.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    outputsVar.put(entry.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(entry.getValue())));
                }
            }
        }
        if (upstreamOutputs != null && !upstreamOutputs.isEmpty()) {
            for (Map.Entry<String, TaskOutputReceipt> entry : upstreamOutputs.entrySet()) {
                outputsVar.put(entry.getKey(), stripInternalReceiptMeta(entry.getValue().values()));
            }
        }
        variables.put("outputs", Collections.unmodifiableMap(outputsVar));

        LoopRunMeta loopRun = event.loopRun() != null ? event.loopRun() : envelope.loopRun();
        if (loopRun != null) {
            variables.put("item", buildLoopItemVariables(loopRun));
        }

        return Collections.unmodifiableMap(variables);
    }

    /**
     * 过滤掉用户变量映射中可能残留的引擎内部状态保留键，避免污染表达式 {@code vars} 作用域。
     *
     * @param source 原始变量映射；允许为 {@code null}
     * @return 不含 {@link EngineStateStore#INTERNAL_STATE_KEY} 的不可变用户变量映射
     */
    private static Map<String, Object> filterUserVariables(@Nullable Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        if (!source.containsKey(EngineStateStore.INTERNAL_STATE_KEY)) {
            return source;
        }
        Map<String, Object> filtered = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            if (!EngineStateStore.INTERNAL_STATE_KEY.equals(entry.getKey())) {
                filtered.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(filtered);
    }

    /**
     * 在执行对象的步骤运行列表中按 {@code taskRunId} 查找对应 {@link TaskRun} 记录。
     *
     * @param execution 领域执行对象；允许为 {@code null}
     * @param taskRunId 步骤运行记录标识；不能为 {@code null}
     * @return 命中的 {@link TaskRun}；不存在时返回 {@code null}
     */
    private static TaskRun findTaskRun(@Nullable Execution execution, String taskRunId) {
        if (execution == null || execution.getTaskRunList() == null) {
            return null;
        }
        for (TaskRun taskRun : execution.getTaskRunList()) {
            if (taskRun != null && taskRunId.equals(taskRun.getId())) {
                return taskRun;
            }
        }
        return null;
    }

    /**
     * 将 {@link LoopRunMeta} 转换为模板表达式可见的 {@code item} 嵌套变量树。
     *
     * @param loopRun 循环祖先栈元数据；不能为 {@code null}
     * @return 不可变 {@code item} 变量映射
     */
    private static Map<String, Object> buildLoopItemVariables(LoopRunMeta loopRun) {
        Map<String, Object> itemMap = new LinkedHashMap<>();
        itemMap.put("index", loopRun.index());
        if (loopRun.key() != null) {
            itemMap.put("key", loopRun.key());
        }
        itemMap.put("value", loopRun.value());
        List<LoopRunMeta.Ancestor> ancestors = loopRun.parents();
        if (!ancestors.isEmpty()) {
            List<Map<String, Object>> parentMaps = new ArrayList<>(ancestors.size());
            for (LoopRunMeta.Ancestor ancestor : ancestors) {
                Map<String, Object> ancestorMap = new LinkedHashMap<>();
                ancestorMap.put("index", ancestor.index());
                if (ancestor.key() != null) {
                    ancestorMap.put("key", ancestor.key());
                }
                ancestorMap.put("value", ancestor.value());
                parentMaps.add(Collections.unmodifiableMap(ancestorMap));
            }
            itemMap.put("parent", parentMaps.get(parentMaps.size() - 1));
            itemMap.put("parents", Collections.unmodifiableList(parentMaps));
        }
        return Collections.unmodifiableMap(itemMap);
    }

    /**
     * 合并事件载荷与执行对象上的标签映射，供 {@link FlowSessionResolver} 与上下文变量使用。
     *
     * @param event 任务派发事件
     * @param execution 执行领域对象
     * @return 不可变标签映射
     */
    private static Map<String, String> resolveLabels(FlowTaskDispatchEvent event, Execution execution) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (execution != null && execution.getLabels() != null) {
            for (Label label : execution.getLabels()) {
                if (label != null && label.key() != null) {
                    merged.put(label.key(), label.value());
                }
            }
        }
        Map<String, Object> payload = event.taskPayload();
        if (payload != null && payload.get(PAYLOAD_KEY_LABELS) instanceof Map<?, ?> payloadLabels) {
            for (Map.Entry<?, ?> entry : payloadLabels.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    merged.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                }
            }
        }
        return Collections.unmodifiableMap(merged);
    }

    /**
     * 将业务节点返回的 {@link Output} 归一化为不可变键值映射。
     *
     * @param output 节点输出对象；允许为 {@code null}
     * @return 不可变输出映射；输入为 {@code null} 时返回空映射
     */
    private static Map<String, Object> convertOutputToMap(@Nullable Output output) {
        if (output == null) {
            return Collections.emptyMap();
        }
        Map<String, Object> raw = output.toMap();
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(raw));
    }

    /**
     * 将节点输出映射序列化为 UTF-8 JSON 字节并测量其长度，用于校验单输出大小护栏。
     *
     * @param outputMap 待测量的输出映射；不能为 {@code null}
     * @return JSON 序列化后的字节长度
     * @throws IllegalStateException 当输出映射无法序列化为 JSON 时抛出
     */
    private static int measureOutputBytes(Map<String, Object> outputMap) {
        if (outputMap.isEmpty()) {
            return 2;
        }
        try {
            return JacksonMapper.ofJson().writeValueAsBytes(outputMap).length;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize task output to JSON", e);
        }
    }

    /**
     * 读取载荷中的 {@code forceExecution} 布尔标记。
     *
     * @param payload 任务载荷映射；允许为 {@code null}
     * @return 显式为 {@code true} 时返回 {@code true}，否则返回 {@code false}
     */
    private static boolean readForceExecution(@Nullable Map<String, Object> payload) {
        if (payload == null) {
            return false;
        }
        return Boolean.TRUE.equals(payload.get(PAYLOAD_KEY_FORCE_EXECUTION));
    }

    /**
     * 安全提取执行对象的当前状态枚举。
     *
     * @param execution 领域执行对象
     * @return 当前 {@link State.Type}；状态对象为空时默认返回 {@link State.Type#CREATED}
     */
    private static State.Type resolveExecutionState(Execution execution) {
        if (execution == null || execution.getState() == null || execution.getState().getCurrent() == null) {
            return State.Type.CREATED;
        }
        return execution.getState().getCurrent();
    }

    /**
     * 沿异常因果链提取最内层或直接抛出的 {@link FlowNodeException}。
     *
     * @param throwable 捕获到的异常；允许为 {@code null}
     * @return 命中的 {@link FlowNodeException}；不存在时返回 {@code null}
     */
    private static FlowNodeException unwrapFlowNodeException(@Nullable Throwable throwable) {
        Throwable cursor = throwable;
        int depth = 0;
        while (cursor != null && depth < 16) {
            if (cursor instanceof FlowNodeException nodeException) {
                return nodeException;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return null;
    }

    /**
     * 提取可读的非空错误摘要文本。
     *
     * @param throwable 异常对象；允许为 {@code null}
     * @param fallback 异常无消息时的回退说明
     * @return 非空错误摘要
     */
    private static String resolveErrorMessage(@Nullable Throwable throwable, String fallback) {
        if (throwable == null) {
            return fallback;
        }
        if (throwable.getMessage() != null && !throwable.getMessage().isBlank()) {
            return throwable.getMessage();
        }
        return throwable.getClass().getSimpleName();
    }

    /**
     * 安全清理任务运行上下文，捕获并忽略清理过程中的非致命异常。
     *
     * @param runContext 待清理的运行上下文；允许为 {@code null}
     */
    private static void safeCleanupRunContext(@Nullable RunContext runContext) {
        if (runContext == null) {
            return;
        }
        try {
            if (runContext.workingDir() != null) {
                runContext.cleanup();
            }
        } catch (Exception e) {
            log.debug("Failed to cleanup RunContext", e);
        }
    }

    /**
     * 构造本地整实例终止缓存使用的复合键（{@code tenantId:executionId}）。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @return 复合缓存键
     */
    private static String executionKey(String tenantId, String executionId) {
        return tenantId + ":" + executionId;
    }

    /**
     * 构造本地步骤级局部终止缓存使用的复合键（{@code tenantId:executionId:taskRunId}）。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param taskRunId 步骤运行记录标识
     * @return 复合缓存键
     */
    private static String taskRunKey(String tenantId, String executionId, String taskRunId) {
        return tenantId + ":" + executionId + ":" + taskRunId;
    }

    /**
     * 校验字符串参数非空且非空白。
     *
     * @param value 待校验文本
     * @param fieldName 参数名
     * @return 原始文本
     * @throws IllegalArgumentException 当文本为空白时抛出
     */
    private static String requireText(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value;
    }

    /**
     * 创建命名清晰的守护工作线程池用于隔离执行业务任务。
     *
     * @param workerThreads 线程池大小；必须大于 0
     * @return 新建的固定大小线程池
     */
    private static ExecutorService createDefaultExecutor(int workerThreads) {
        AtomicInteger counter = new AtomicInteger(1);
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "flow-task-runner-" + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
        return Executors.newFixedThreadPool(workerThreads, factory);
    }

    /**
     * 失败回执内置元数据载体，用于从 {@code task_outputs.value} 中解析并还原错误码、可重试性与超时标记。
     */
    private static class ReceiptFailureMeta {
        private String errorCode;
        private boolean retryable;
        private boolean timedOut;

        /**
         * 构造回执失败元数据载体。
         *
         * @param errorCode 可选错误码
         * @param retryable 是否允许重试
         * @param timedOut 是否超时
         */
        private ReceiptFailureMeta(@Nullable String errorCode, boolean retryable, boolean timedOut) {
            this.errorCode = errorCode;
            this.retryable = retryable;
            this.timedOut = timedOut;
        }

        /**
         * 返回还原后的错误码。
         *
         * @return 错误码或 {@code null}
         */
        private String errorCode() {
            return errorCode;
        }

        /**
         * 返回还原后的可重试标记。
         *
         * @return 允许重试返回 {@code true}
         */
        private boolean retryable() {
            return retryable;
        }

        /**
         * 返回还原后的超时标记。
         *
         * @return 因超时失败返回 {@code true}
         */
        private boolean timedOut() {
            return timedOut;
        }
    }

    /**
     * 本机在途任务控制句柄，负责在任务登记、任务实例绑定、Future 绑定与并发终止之间实现无竞态中断闭环。
     */
    private static class InFlightHandle {
        private String tenantId;
        private String executionId;
        private String taskRunId;
        private int attempt;
        private AtomicBoolean killed;
        private volatile RunnableTask<?> runningTask;
        private volatile Future<?> future;

        /**
         * 创建在途任务控制句柄。
         *
         * @param tenantId 企业标识
         * @param executionId 执行实例编号
         * @param taskRunId 步骤运行记录标识
         * @param attempt 尝试序号
         */
        private InFlightHandle(String tenantId, String executionId, String taskRunId, int attempt) {
            this.tenantId = tenantId;
            this.executionId = executionId;
            this.taskRunId = taskRunId;
            this.attempt = attempt;
            this.killed = new AtomicBoolean(false);
        }

        /**
         * 返回企业标识。
         *
         * @return 企业标识
         */
        private String tenantId() {
            return tenantId;
        }

        /**
         * 返回执行实例编号。
         *
         * @return 执行实例编号
         */
        private String executionId() {
            return executionId;
        }

        /**
         * 返回步骤运行记录标识。
         *
         * @return 步骤运行记录标识
         */
        private String taskRunId() {
            return taskRunId;
        }

        /**
         * 返回当前尝试序号。
         *
         * @return 尝试序号
         */
        private int attempt() {
            return attempt;
        }

        /**
         * 判断当前句柄是否已被外部终止信号标记。
         *
         * @return 已被终止标记返回 {@code true}，否则返回 {@code false}
         */
        private boolean isKilled() {
            return killed.get();
        }

        /**
         * 绑定当前执行中的任务对象；若在绑定前已收到终止信号则立即触发 {@link RunnableTask#kill()}。
         *
         * @param task 待绑定的任务对象；不能为 {@code null}
         */
        private void attachTask(RunnableTask<?> task) {
            this.runningTask = task;
            if (killed.get()) {
                invokeTaskKill(task);
            }
        }

        /**
         * 绑定异步执行句柄；若在提交前已收到终止信号则立即触发 {@link Future#cancel(boolean)} 消除竞态盲区。
         *
         * @param taskFuture 提交到线程池返回的 {@link Future}；不能为 {@code null}
         */
        private void attachFuture(Future<?> taskFuture) {
            this.future = taskFuture;
            if (killed.get()) {
                taskFuture.cancel(true);
            }
        }

        /**
         * 因外部 {@code KILL} 信号中断本机在途任务：先置位终止标记，再调用任务钩子与线程中断。
         *
         * @return 首次触发终止中断返回 {@code true}；已被中断过返回 {@code false}
         */
        private boolean cancelForKill() {
            boolean first = killed.compareAndSet(false, true);
            invokeTaskKill(runningTask);
            Future<?> currentFuture = this.future;
            if (currentFuture != null) {
                currentFuture.cancel(true);
            }
            return first;
        }

        /**
         * 因单任务超时中断业务线程并触发任务清理钩子，但不设置外部终止标记。
         */
        private void cancelForTimeout() {
            invokeTaskKill(runningTask);
            Future<?> currentFuture = this.future;
            if (currentFuture != null) {
                currentFuture.cancel(true);
            }
        }

        /**
         * 安全触发业务任务的 {@link RunnableTask#kill()} 钩子，防止钩子异常阻断中断流程。
         *
         * @param task 业务任务对象；允许为 {@code null}
         */
        private static void invokeTaskKill(@Nullable RunnableTask<?> task) {
            if (task == null) {
                return;
            }
            try {
                task.kill();
            } catch (Exception e) {
                log.warn("Failed to invoke kill() hook on task {}", task.getClass().getName(), e);
            }
        }
    }
}
