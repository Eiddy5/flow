package org.flow.core.scenarios;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.flow.core.jdbc.postgres.PostgresSchema;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.State;
import org.flow.core.models.tasks.RunnableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.runners.RunContext;
import org.flow.core.runtime.engine.ExecutionStartCoordinator;
import org.flow.core.runtime.engine.FlowAdvanceProcessor;
import org.flow.core.runtime.events.DelayRequest;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.persistence.ExecutionCasRepository;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.persistence.OutboundDispatchCoordinator;
import org.flow.core.runtime.persistence.TaskOutputRepository;
import org.flow.core.runtime.persistence.TriggerRepository;
import org.flow.core.runtime.ports.ExecutionTerminalWaiter;
import org.flow.core.runtime.ports.FlowNodeContext;
import org.flow.core.runtime.runner.FlowNodeContextHolder;
import org.flow.core.runtime.runner.FlowTaskRunner;
import org.flow.core.runtime.support.InMemoryFlowTimer;
import org.flow.core.runtime.support.InMemoryFlowTransport;
import org.flow.core.services.ExecutionService;
import org.flow.core.services.FlowCatalogService;
import org.flow.core.services.FlowService;
import org.flow.core.services.FlowWebhookService;
import org.flow.core.utils.ListUtils;
import org.flow.core.validations.FlowValidationService;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.flow.plugin.api.annotations.Plugin;
import org.paas.common.util.StringUtil;
import org.paas.session.Session;
import org.paas.session.SessionUser;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Replaces;
import io.micronaut.context.annotation.Requires;
import io.micronaut.inject.qualifiers.Qualifiers;
import jakarta.inject.Singleton;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 PostgreSQL 17 端到端场景测试公共基座（零 Mock 核心持久层与主链路）：
 * <ul>
 *   <li>读取 {@code FLOW_UPSTREAM_TEST_URL}/{@code USER}/{@code PASSWORD}（支持环境变量与系统属性，未配置时自动检测默认本地库并给出明确错误提示）；</li>
 *   <li>为每个基座实例分配独立随机 PostgreSQL schema（{@code scn_...}），调用 {@link PostgresSchema#initialize()} 执行权威 {@code tables.sql}，
 *       关闭时自动 {@code DROP SCHEMA ... CASCADE} 确保 100% 用例隔离；</li>
 *   <li>启动真实 Micronaut {@link ApplicationContext}（{@code pulsar.consumer.enabled=false}），仅以纯内存端口替身
 *       {@link InMemoryFlowTransport}、{@link InMemoryFlowTimer} 与可控时钟 {@link FlowClock.MutableFlowClock} 接入基础设施端口，
 *       完整装配全部真实生产服务、推进器、执行器与 4 张真实 PG 仓储；</li>
 *   <li>支持队列闭环泵动（{@link #drainAll()}）、时间推进与长短延迟触发（{@link #advanceClockAndFireDueDelays(long)}）、
 *       定时触发（{@link #fireCron}）、崩溃恢复（{@link #runPendingActionRecovery()} 与 {@link #restartKeepingSchema()}）及全局不变式核验。</li>
 * </ul>
 */
public class RealPostgresFlowScenarioHarness implements AutoCloseable {
    /** 默认测试初始 UTC 毫秒时间戳（2025-01-01T00:00:00Z）。 */
    public static final long DEFAULT_INITIAL_EPOCH_MILLIS = 1_735_689_600_000L;
    /** 默认事件队列最大泵动步数护栏，防止测试中出现死循环。 */
    public static final int DEFAULT_MAX_DRAIN_STEPS = 10_000;

    private static final String ENV_JDBC_URL = "FLOW_UPSTREAM_TEST_URL";
    private static final String ENV_JDBC_USER = "FLOW_UPSTREAM_TEST_USER";
    private static final String ENV_JDBC_PASSWORD = "FLOW_UPSTREAM_TEST_PASSWORD";
    private static final String DEFAULT_JDBC_URL = "jdbc:postgresql://127.0.0.1:5432/flow_unit";
    private static final String DEFAULT_JDBC_USER = "flow";
    private static final String DEFAULT_JDBC_PASSWORD = "flow";
    private static final String HARNESS_ENABLED_PROPERTY = "flow.scenario.harness.enabled";

    private String jdbcUrl;
    private String jdbcUser;
    private String jdbcPassword;
    private String schemaName;
    private boolean ownsSchema;

    private ApplicationContext applicationContext;
    private FlowClock.MutableFlowClock clock;
    private InMemoryFlowTransport transport;
    private InMemoryFlowTimer timer;

    private FlowService flowService;
    private ExecutionService executionService;
    private FlowWebhookService webhookService;
    private FlowValidationService validationService;
    private FlowCatalogService catalogService;
    private FlowAdvanceProcessor advanceProcessor;
    private FlowTaskRunner taskRunner;
    private ExecutionStartCoordinator startCoordinator;
    private OutboundDispatchCoordinator outboundDispatchCoordinator;
    private ExecutionTerminalWaiter terminalWaiter;

    private FlowDefinitionRepository flowRepository;
    private ExecutionCasRepository executionRepository;
    private TaskOutputRepository taskOutputRepository;
    private TriggerRepository triggerRepository;
    private JooqDSLContextWrapper dslContextWrapper;
    private DataSource dataSource;

    private ConcurrentLinkedQueue<FlowAdvanceEvent> pendingAdvanceQueue;
    private ConcurrentLinkedQueue<FlowTaskDispatchEvent> pendingTaskQueue;
    private ConcurrentLinkedQueue<FlowControlEvent> pendingControlQueue;
    private Set<InMemoryFlowTransport.DelayedTaskDelivery> firedDelayedTasks;

    /**
     * 内部构造方法，请通过 {@link #start()}、{@link #start(long)} 或 {@link #openExistingSchema(String, long)} 创建基座。
     *
     * @param jdbcUrl PostgreSQL JDBC 地址
     * @param jdbcUser 数据库用户名
     * @param jdbcPassword 数据库密码
     * @param schemaName 独立测试 schema 名称
     * @param ownsSchema 关闭基座时是否清理该 schema
     * @param initialEpochMillis 初始可控时钟 UTC 毫秒时间戳
     */
    private RealPostgresFlowScenarioHarness(
        String jdbcUrl,
        String jdbcUser,
        String jdbcPassword,
        String schemaName,
        boolean ownsSchema,
        long initialEpochMillis
    ) {
        this.jdbcUrl = jdbcUrl;
        this.jdbcUser = jdbcUser;
        this.jdbcPassword = jdbcPassword;
        this.schemaName = schemaName;
        this.ownsSchema = ownsSchema;
        this.pendingAdvanceQueue = new ConcurrentLinkedQueue<>();
        this.pendingTaskQueue = new ConcurrentLinkedQueue<>();
        this.pendingControlQueue = new ConcurrentLinkedQueue<>();
        this.firedDelayedTasks = ConcurrentHashMap.newKeySet();
        bootContext(initialEpochMillis, true);
    }

    /**
     * 启动带有独立随机 PostgreSQL schema 的端到端场景测试基座（使用默认初始时钟）。
     *
     * @return 初始化完毕的真实 PG 场景基座
     */
    public static RealPostgresFlowScenarioHarness start() {
        return start(DEFAULT_INITIAL_EPOCH_MILLIS);
    }

    /**
     * 启动带有独立随机 PostgreSQL schema 与指定初始时钟的端到端场景测试基座。
     *
     * @param initialEpochMillis 初始可控时钟 UTC 毫秒时间戳
     * @return 初始化完毕的真实 PG 场景基座
     */
    public static RealPostgresFlowScenarioHarness start(long initialEpochMillis) {
        String url = resolveConfig(ENV_JDBC_URL, DEFAULT_JDBC_URL);
        String user = resolveConfig(ENV_JDBC_USER, DEFAULT_JDBC_USER);
        String password = resolveConfig(ENV_JDBC_PASSWORD, DEFAULT_JDBC_PASSWORD);
        verifyPostgresReachable(url, user, password);
        String schema = "scn_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        return new RealPostgresFlowScenarioHarness(url, user, password, schema, true, initialEpochMillis);
    }

    /**
     * 在既有 PostgreSQL schema 上接入全新 Micronaut 应用上下文（关闭时不删除该 schema），
     * 用于模拟多节点接管或进程重启后读取已持久化数据。
     *
     * @param existingSchemaName 已存在的 schema 名称；不能为 {@code null} 或空白
     * @param initialEpochMillis 新上下文的初始 UTC 毫秒时间戳
     * @return 绑定至既有 schema 的基座实例
     */
    public static RealPostgresFlowScenarioHarness openExistingSchema(String existingSchemaName, long initialEpochMillis) {
        if (existingSchemaName == null || existingSchemaName.isBlank()) {
            throw new IllegalArgumentException("existingSchemaName must not be blank");
        }
        String url = resolveConfig(ENV_JDBC_URL, DEFAULT_JDBC_URL);
        String user = resolveConfig(ENV_JDBC_USER, DEFAULT_JDBC_USER);
        String password = resolveConfig(ENV_JDBC_PASSWORD, DEFAULT_JDBC_PASSWORD);
        verifyPostgresReachable(url, user, password);
        return new RealPostgresFlowScenarioHarness(url, user, password, existingSchemaName, false, initialEpochMillis);
    }

    /**
     * 构造合法的可信宿主会话（租户与操作者均非空）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param actorId 操作者标识；不能为 {@code null} 或空白
     * @return 可直接传入 {@link FlowService} 与 {@link ExecutionService} 的宿主会话
     */
    public static HostSession session(String tenantId, String actorId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (actorId == null || actorId.isBlank()) {
            throw new IllegalArgumentException("actorId must not be blank");
        }
        return rawSession(tenantId, actorId);
    }

    /**
     * 构造允许包含 {@code null} 或空白租户/操作者的原始会话，用于测试 {@code SEC-03} 无效会话同步拦截。
     *
     * @param tenantId 企业标识（可为 {@code null} 或空白）
     * @param actorId 操作者标识（可为 {@code null} 或空白）
     * @return 宿主会话对象
     */
    public static HostSession rawSession(String tenantId, String actorId) {
        HostSession hostSession = new HostSession();
        HostUser user = new HostUser();
        user.setId(actorId);
        user.setCompanyId("untrusted-user-company");
        hostSession.setUser(user);
        hostSession.setCompanyId(tenantId);
        return hostSession;
    }

    /**
     * 原地模拟节点有序停止或非正常崩溃后的重启：
     * 关闭当前 Micronaut {@link ApplicationContext}（彻底清空所有内存传输队列、延迟表、终止缓存与同步等待器），
     * 保留 PostgreSQL schema 中的真实持久化数据，并以相同时间戳重新启动全新的生产上下文。
     */
    public void restartKeepingSchema() {
        long currentTime = clock != null ? clock.nowMillis() : DEFAULT_INITIAL_EPOCH_MILLIS;
        if (applicationContext != null) {
            applicationContext.close();
            applicationContext = null;
        }
        pendingAdvanceQueue.clear();
        pendingTaskQueue.clear();
        pendingControlQueue.clear();
        firedDelayedTasks.clear();
        bootContext(currentTime, false);
    }

    /**
     * 循环泵动 {@code control}、{@code advance} 与 {@code task} 三个内存队列直至全部清空收敛。
     *
     * @return 实际处理的事件总步数
     * @throws IllegalStateException 当超过 {@value #DEFAULT_MAX_DRAIN_STEPS} 步仍未收敛时抛出
     */
    public int drainAll() {
        return drainAll(DEFAULT_MAX_DRAIN_STEPS);
    }

    /**
     * 循环泵动 {@code control}、{@code advance} 与 {@code task} 三个内存队列直至全部清空收敛，附显式防死循环上限。
     *
     * @param maxSteps 允许执行的最大事件处理步数；必须大于 0
     * @return 实际处理的事件总步数
     * @throws IllegalArgumentException 当 {@code maxSteps <= 0} 时抛出
     * @throws IllegalStateException 当超过 {@code maxSteps} 步仍未收敛时抛出
     */
    public int drainAll(int maxSteps) {
        if (maxSteps <= 0) {
            throw new IllegalArgumentException("maxSteps must be > 0");
        }
        int steps = 0;
        while (true) {
            FlowControlEvent controlEvent = pendingControlQueue.poll();
            if (controlEvent != null) {
                dispatchControlEvent(controlEvent);
                steps = incrementSteps(steps, maxSteps);
                continue;
            }
            FlowAdvanceEvent advanceEvent = pendingAdvanceQueue.poll();
            if (advanceEvent != null) {
                advanceProcessor.process(advanceEvent);
                steps = incrementSteps(steps, maxSteps);
                continue;
            }
            FlowTaskDispatchEvent taskEvent = pendingTaskQueue.poll();
            if (taskEvent != null) {
                taskRunner.execute(taskEvent);
                steps = incrementSteps(steps, maxSteps);
                continue;
            }
            return steps;
        }
    }

    /**
     * 仅泵动当前待处理的广播控制队列（{@code KILL} 中断本机在途任务与 {@code EXECUTION_TERMINATED} 唤醒等待者）。
     *
     * @return 消费的控制事件数量
     */
    public int drainControlOnly() {
        int count = 0;
        FlowControlEvent event = pendingControlQueue.poll();
        while (event != null) {
            dispatchControlEvent(event);
            count++;
            event = pendingControlQueue.poll();
        }
        return count;
    }

    /**
     * 仅泵动当前待处理的推进事件队列（不执行叶子任务，便于故障注入与中间态观测）。
     *
     * @return 消费的推进事件数量
     */
    public int drainAdvanceOnly() {
        int count = 0;
        FlowAdvanceEvent event = pendingAdvanceQueue.poll();
        while (event != null) {
            advanceProcessor.process(event);
            count++;
            event = pendingAdvanceQueue.poll();
        }
        return count;
    }

    /**
     * 仅泵动当前待处理的叶子任务队列（执行任务并回发 {@code TASK_RESULT} 到推进队列，但不自动推进状态机）。
     *
     * @return 执行的叶子任务数量
     */
    public int drainTasksOnly() {
        int count = 0;
        FlowTaskDispatchEvent event = pendingTaskQueue.poll();
        while (event != null) {
            taskRunner.execute(event);
            count++;
            event = pendingTaskQueue.poll();
        }
        return count;
    }

    /**
     * 从待处理推进队列弹出下一条推进事件（不消费），用于故障注入拦截。
     *
     * @return 队头推进事件；队列为空时返回 {@link Optional#empty()}
     */
    public Optional<FlowAdvanceEvent> pollNextAdvance() {
        return Optional.ofNullable(pendingAdvanceQueue.poll());
    }

    /**
     * 从待处理叶子任务队列弹出下一条任务事件（不执行），用于 C8/节点接管等故障注入。
     *
     * @return 队头任务派发事件；队列为空时返回 {@link Optional#empty()}
     */
    public Optional<FlowTaskDispatchEvent> pollNextTask() {
        return Optional.ofNullable(pendingTaskQueue.poll());
    }

    /**
     * 将自定义或拦截后的推进事件重新投入待处理推进队列。
     *
     * @param event 推进事件；不能为 {@code null}
     */
    public void enqueueAdvance(FlowAdvanceEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        pendingAdvanceQueue.add(event);
    }

    /**
     * 将自定义或拦截后的任务事件重新投入待处理任务队列。
     *
     * @param event 任务派发事件；不能为 {@code null}
     */
    public void enqueueTask(FlowTaskDispatchEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        pendingTaskQueue.add(event);
    }

    /**
     * 清空尚未被消费的三个内存待处理队列（不影响数据库状态与 {@link InMemoryFlowTransport} 历史记录）。
     */
    public void clearPendingQueues() {
        pendingAdvanceQueue.clear();
        pendingTaskQueue.clear();
        pendingControlQueue.clear();
    }

    /**
     * 向前推进可控时钟 {@code deltaMillis} 毫秒，依次触发所有已到期的耐用延迟（{@link InMemoryFlowTimer}）
     * 与短退避延迟任务（{@link InMemoryFlowTransport#delayedTaskEvents()}），随后调用 {@link #drainAll()} 直至收敛。
     *
     * @param deltaMillis 推进的毫秒数；必须大于等于 0
     * @return 本次触发的延迟项总数（耐用延迟 + 短退避任务）
     * @throws IllegalArgumentException 当 {@code deltaMillis < 0} 时抛出
     */
    public int advanceClockAndFireDueDelays(long deltaMillis) {
        if (deltaMillis < 0) {
            throw new IllegalArgumentException("deltaMillis must be >= 0");
        }
        long now = clock.advanceMillis(deltaMillis);
        int firedCount = 0;

        List<DelayRequest> dueDelays = timer.pollDueDelays(now);
        for (DelayRequest delay : dueDelays) {
            enqueueDelayFired(delay, now);
            firedCount++;
        }

        List<InMemoryFlowTransport.DelayedTaskDelivery> delayedTasks = transport.delayedTaskEvents();
        for (InMemoryFlowTransport.DelayedTaskDelivery delivery : delayedTasks) {
            if (delivery.deliverAtMillis() <= now && firedDelayedTasks.add(delivery)) {
                pendingTaskQueue.add(delivery.event());
                firedCount++;
            }
        }

        if (firedCount > 0 || hasPendingEvents()) {
            drainAll();
        }
        return firedCount;
    }

    /**
     * 精准触发指定 {@code workflowId} 对应的活跃延迟请求（必要时自动将时钟推进至其 {@code fireAtMillis}）并驱动收敛。
     *
     * @param workflowId 延迟工作流标识；不能为 {@code null} 或空白
     * @return 找到并成功触发返回 {@code true}，未找到活跃延迟返回 {@code false}
     */
    public boolean fireDelay(String workflowId) {
        if (workflowId == null || workflowId.isBlank()) {
            throw new IllegalArgumentException("workflowId must not be blank");
        }
        DelayRequest target = timer.activeDelays().get(workflowId);
        if (target == null) {
            return false;
        }
        long effectiveNow = Math.max(clock.nowMillis(), target.fireAtMillis());
        clock.setMillis(effectiveNow);
        timer.cancelDelaySync(workflowId);
        enqueueDelayFired(target, effectiveNow);
        drainAll();
        return true;
    }

    /**
     * 模拟系统定时调度器触发一次 {@code CRON_TRIGGER} 事件（自动生成确定性执行编号）并驱动队列收敛。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 目标流程标识；不能为 {@code null} 或空白
     * @param triggerId 触发器标识；不能为 {@code null} 或空白
     * @param inputs 触发透传输入；允许为 {@code null}
     * @return 本次定时触发使用的确定性执行编号
     */
    public String fireCron(String tenantId, String flowId, String triggerId, Map<String, Object> inputs) {
        String deterministicExecId = "cron_" + StringUtil.newId();
        fireCron(tenantId, flowId, triggerId, deterministicExecId, inputs);
        return deterministicExecId;
    }

    /**
     * 模拟系统定时调度器按指定幂等执行编号触发一次 {@code CRON_TRIGGER} 事件并驱动队列收敛。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 目标流程标识；不能为 {@code null} 或空白
     * @param triggerId 触发器标识；不能为 {@code null} 或空白
     * @param deterministicExecutionId 确定性幂等执行编号；不能为 {@code null} 或空白
     * @param inputs 触发透传输入；允许为 {@code null}
     */
    public void fireCron(
        String tenantId,
        String flowId,
        String triggerId,
        String deterministicExecutionId,
        Map<String, Object> inputs
    ) {
        long now = clock.nowMillis();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("flowId", flowId);
        meta.put("triggerId", triggerId);
        meta.put("triggerType", "org.flow.plugin.core.trigger.Schedule");
        meta.put("fireAtMillis", now);
        if (inputs != null && !inputs.isEmpty()) {
            meta.put("inputs", new LinkedHashMap<>(inputs));
        }
        FlowAdvanceEvent cronEvent = FlowAdvanceEvent.cronTrigger(
            StringUtil.newId(),
            tenantId,
            deterministicExecutionId,
            meta,
            now
        );
        pendingAdvanceQueue.add(cronEvent);
        drainAll();
    }

    /**
     * 执行 C2/C4 滞留 {@code pending_actions} 恢复扫描，并在补发后驱动全部事件队列收敛。
     *
     * @return 本次成功补发并销账的滞留事件总数
     */
    public int runPendingActionRecovery() {
        int recovered = outboundDispatchCoordinator.recoverStalePendingActions();
        if (recovered > 0 || hasPendingEvents()) {
            drainAll();
        }
        return recovered;
    }

    /**
     * 严格核验指定执行实例的全局不变式：
     * <ol>
     *   <li><strong>全局不变式 #1（终态树一致）</strong>：实例已进入终态时，{@code endDate} 存在且全部嵌套步骤记录均为终态、
     *       具备结束时间且耗时非负；</li>
     *   <li><strong>全局不变式 #2（状态轨迹合法）</strong>：实例与每个步骤记录的历史时间戳均严格单调非递减；</li>
     *   <li><strong>全局不变式 #3（企业归属准确）</strong>：实例与全部步骤记录的 {@code tenantId} 均严格等于目标企业。</li>
     * </ol>
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 目标执行实例编号；不能为 {@code null} 或空白
     */
    public void assertGlobalInvariants(String tenantId, String executionId) {
        ExecutionEnvelope envelope = executionRepository.loadEnvelope(tenantId, executionId)
            .orElseThrow(() -> new AssertionError(
                "Execution not found while verifying global invariants: tenant=" + tenantId + ", id=" + executionId
            ));
        Execution execution = envelope.execution();
        assertThat(execution.getTenantId())
            .as("Global invariant #3: execution tenantId matches session tenant")
            .isEqualTo(tenantId);

        State execState = execution.getState();
        assertThat(execState).as("Execution state must not be null").isNotNull();
        assertMonotonicHistories("execution:" + executionId, execState);

        List<TaskRun> taskRuns = ListUtils.emptyOnNull(execution.getTaskRunList());
        for (TaskRun run : taskRuns) {
            assertThat(run.getTenantId())
                .as("Global invariant #3: taskRun %s tenantId matches execution tenant", run.getId())
                .isEqualTo(tenantId);
            assertThat(run.getState())
                .as("TaskRun %s state must not be null", run.getId())
                .isNotNull();
            assertMonotonicHistories("taskRun:" + run.getTaskId() + "#" + run.getId(), run.getState());
        }

        if (execState.isTerminated()) {
            assertThat(envelope.endDate())
                .as("Global invariant #1: terminal execution %s must have endDate", executionId)
                .isNotNull();
            assertThat(envelope.endDate())
                .as("Global invariant #1: execution %s endDate >= startDate", executionId)
                .isGreaterThanOrEqualTo(envelope.startDate());
            for (TaskRun run : taskRuns) {
                State runState = run.getState();
                assertThat(runState.isTerminated())
                    .as(
                        "Global invariant #1: terminal execution %s (%s) must not have non-terminal taskRun %s (%s)",
                        executionId,
                        execState.getCurrent(),
                        run.getTaskId(),
                        runState.getCurrent()
                    )
                    .isTrue();
                Instant start = runState.getStartDate();
                Instant end = runState.getEndDate().orElse(null);
                assertThat(end)
                    .as("Global invariant #1: terminal taskRun %s must have endDate", run.getTaskId())
                    .isNotNull();
                if (start != null && end != null) {
                    assertThat(end.toEpochMilli() - start.toEpochMilli())
                        .as("Global invariant #1: taskRun %s duration must be non-negative", run.getTaskId())
                        .isGreaterThanOrEqualTo(0L);
                }
            }
        }
    }

    /**
     * 关闭当前基座：释放 Micronaut {@link ApplicationContext} 并在拥有该 schema 时清理临时 PostgreSQL schema。
     */
    @Override
    public void close() {
        if (applicationContext != null) {
            applicationContext.close();
            applicationContext = null;
        }
        if (ownsSchema && schemaName != null && !schemaName.isBlank()) {
            dropSchemaQuietly(jdbcUrl, jdbcUser, jdbcPassword, schemaName);
        }
    }

    /**
     * 返回当前基座绑定的独立 PostgreSQL schema 名称。
     *
     * @return PostgreSQL schema 名称
     */
    public String schemaName() {
        return schemaName;
    }

    /**
     * 返回真实生产 {@link FlowService} Bean。
     *
     * @return {@link FlowService} 实例
     */
    public FlowService flowService() {
        return flowService;
    }

    /**
     * 返回真实生产 {@link ExecutionService} Bean。
     *
     * @return {@link ExecutionService} 实例
     */
    public ExecutionService executionService() {
        return executionService;
    }

    /**
     * 返回真实生产 {@link FlowWebhookService} Bean。
     *
     * @return {@link FlowWebhookService} 实例
     */
    public FlowWebhookService webhookService() {
        return webhookService;
    }

    /**
     * 返回真实生产 {@link FlowValidationService} Bean。
     *
     * @return {@link FlowValidationService} 实例
     */
    public FlowValidationService validationService() {
        return validationService;
    }

    /**
     * 返回真实生产 {@link FlowCatalogService} Bean。
     *
     * @return {@link FlowCatalogService} 实例
     */
    public FlowCatalogService catalogService() {
        return catalogService;
    }

    /**
     * 返回真实生产 {@link FlowAdvanceProcessor} Bean。
     *
     * @return {@link FlowAdvanceProcessor} 实例
     */
    public FlowAdvanceProcessor advanceProcessor() {
        return advanceProcessor;
    }

    /**
     * 返回真实生产 {@link FlowTaskRunner} Bean。
     *
     * @return {@link FlowTaskRunner} 实例
     */
    public FlowTaskRunner taskRunner() {
        return taskRunner;
    }

    /**
     * 返回真实生产 {@link ExecutionStartCoordinator} Bean。
     *
     * @return {@link ExecutionStartCoordinator} 实例
     */
    public ExecutionStartCoordinator startCoordinator() {
        return startCoordinator;
    }

    /**
     * 返回真实生产 {@link OutboundDispatchCoordinator} Bean。
     *
     * @return {@link OutboundDispatchCoordinator} 实例
     */
    public OutboundDispatchCoordinator outboundDispatchCoordinator() {
        return outboundDispatchCoordinator;
    }

    /**
     * 返回真实生产 {@link ExecutionTerminalWaiter} Bean。
     *
     * @return {@link ExecutionTerminalWaiter} 实例
     */
    public ExecutionTerminalWaiter terminalWaiter() {
        return terminalWaiter;
    }

    /**
     * 返回真实 PostgreSQL {@link FlowDefinitionRepository} Bean。
     *
     * @return {@link FlowDefinitionRepository} 实例
     */
    public FlowDefinitionRepository flowRepository() {
        return flowRepository;
    }

    /**
     * 返回真实 PostgreSQL {@link ExecutionCasRepository} Bean。
     *
     * @return {@link ExecutionCasRepository} 实例
     */
    public ExecutionCasRepository executionRepository() {
        return executionRepository;
    }

    /**
     * 返回真实 PostgreSQL {@link TaskOutputRepository} Bean。
     *
     * @return {@link TaskOutputRepository} 实例
     */
    public TaskOutputRepository taskOutputRepository() {
        return taskOutputRepository;
    }

    /**
     * 返回真实 PostgreSQL {@link TriggerRepository} Bean。
     *
     * @return {@link TriggerRepository} 实例
     */
    public TriggerRepository triggerRepository() {
        return triggerRepository;
    }

    /**
     * 返回真实 PostgreSQL {@link JooqDSLContextWrapper} Bean。
     *
     * @return {@link JooqDSLContextWrapper} 实例
     */
    public JooqDSLContextWrapper dslContextWrapper() {
        return dslContextWrapper;
    }

    /**
     * 返回绑定 {@code datasources.flow} 的真实 {@link DataSource}。
     *
     * @return {@link DataSource} 实例
     */
    public DataSource dataSource() {
        return dataSource;
    }

    /**
     * 返回当前 Micronaut {@link ApplicationContext}。
     *
     * @return {@link ApplicationContext} 实例
     */
    public ApplicationContext applicationContext() {
        return applicationContext;
    }

    /**
     * 返回当前上下文的纯内存传输端口 {@link InMemoryFlowTransport}。
     *
     * @return {@link InMemoryFlowTransport} 实例
     */
    public InMemoryFlowTransport transport() {
        return transport;
    }

    /**
     * 返回当前上下文的纯内存耐用计时端口 {@link InMemoryFlowTimer}。
     *
     * @return {@link InMemoryFlowTimer} 实例
     */
    public InMemoryFlowTimer timer() {
        return timer;
    }

    /**
     * 返回当前上下文的可控毫秒时钟 {@link FlowClock.MutableFlowClock}。
     *
     * @return {@link FlowClock.MutableFlowClock} 实例
     */
    public FlowClock.MutableFlowClock clock() {
        return clock;
    }

    /**
     * 返回当前待处理推进事件队列深度。
     *
     * @return 推进队列元素数量
     */
    public int pendingAdvanceCount() {
        return pendingAdvanceQueue.size();
    }

    /**
     * 返回当前待处理叶子任务队列深度。
     *
     * @return 任务队列元素数量
     */
    public int pendingTaskCount() {
        return pendingTaskQueue.size();
    }

    /**
     * 返回当前待处理广播控制队列深度。
     *
     * @return 控制队列元素数量
     */
    public int pendingControlCount() {
        return pendingControlQueue.size();
    }

    /**
     * 启动真实 Micronaut {@link ApplicationContext}，初始化或复用 PostgreSQL schema 并绑定全部生产 Bean 与队列监听器。
     *
     * @param initialEpochMillis 可控时钟初始 UTC 毫秒时间戳
     * @param initializeSchema 是否执行权威 {@code tables.sql} 建表
     */
    private void bootContext(long initialEpochMillis, boolean initializeSchema) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("pulsar.consumer.enabled", false);
        properties.put("flow.test.initialize-schema", false);
        properties.put(HARNESS_ENABLED_PROPERTY, true);
        properties.put("datasources.flow.url", jdbcUrl);
        properties.put("datasources.flow.driverClassName", "org.postgresql.Driver");
        properties.put("datasources.flow.username", jdbcUser);
        properties.put("datasources.flow.password", jdbcPassword);
        properties.put("datasources.flow.dialect", "POSTGRES");
        properties.put("datasources.flow.schema", schemaName);
        properties.put("datasources.flow.maximum-pool-size", 16);

        ApplicationContext ctx = ApplicationContext.builder(properties)
            .environments("test")
            .start();

        try {
            if (initializeSchema) {
                PostgresSchema postgresSchema = ctx.getBean(PostgresSchema.class);
                postgresSchema.initialize();
            }

            this.applicationContext = ctx;
            this.clock = ctx.getBean(FlowClock.MutableFlowClock.class);
            this.clock.setMillis(initialEpochMillis);
            this.transport = ctx.getBean(InMemoryFlowTransport.class);
            this.timer = ctx.getBean(InMemoryFlowTimer.class);

            this.flowService = ctx.getBean(FlowService.class);
            this.executionService = ctx.getBean(ExecutionService.class);
            this.webhookService = ctx.getBean(FlowWebhookService.class);
            this.validationService = ctx.getBean(FlowValidationService.class);
            this.catalogService = ctx.getBean(FlowCatalogService.class);
            this.advanceProcessor = ctx.getBean(FlowAdvanceProcessor.class);
            this.taskRunner = ctx.getBean(FlowTaskRunner.class);
            this.startCoordinator = ctx.getBean(ExecutionStartCoordinator.class);
            this.outboundDispatchCoordinator = ctx.getBean(OutboundDispatchCoordinator.class);
            this.terminalWaiter = ctx.getBean(ExecutionTerminalWaiter.class);

            this.flowRepository = ctx.getBean(FlowDefinitionRepository.class);
            this.executionRepository = ctx.getBean(ExecutionCasRepository.class);
            this.taskOutputRepository = ctx.getBean(TaskOutputRepository.class);
            this.triggerRepository = ctx.getBean(TriggerRepository.class);
            this.dslContextWrapper = ctx.getBean(JooqDSLContextWrapper.class);
            this.dataSource = ctx.getBean(DataSource.class, Qualifiers.byName("flow"));

            this.transport.setAdvanceListener(event -> pendingAdvanceQueue.add(event));
            this.transport.setTaskListener(event -> pendingTaskQueue.add(event));
            this.transport.setControlListener(event -> pendingControlQueue.add(event));
        } catch (IOException | SQLException | RuntimeException e) {
            ctx.close();
            throw new IllegalStateException(
                "Failed to initialize RealPostgresFlowScenarioHarness on schema " + schemaName + ": " + e.getMessage(),
                e
            );
        }
    }

    /**
     * 分发单条广播控制事件至 {@link FlowTaskRunner} 或 {@link ExecutionTerminalWaiter}。
     *
     * @param event 控制事件
     */
    private void dispatchControlEvent(FlowControlEvent event) {
        if (event.type() == FlowControlEvent.Type.KILL) {
            Set<String> targetIds = event.taskRunIds() == null || event.taskRunIds().isEmpty()
                ? null
                : Set.copyOf(event.taskRunIds());
            taskRunner.interruptLocal(event.tenantId(), event.executionId(), targetIds);
        } else if (event.type() == FlowControlEvent.Type.EXECUTION_TERMINATED) {
            terminalWaiter.complete(event);
        }
    }

    /**
     * 将到期的 {@link DelayRequest} 转换为对应的推进事件并投入推进队列。
     *
     * @param delay 到期延迟请求
     * @param now 当前 UTC 毫秒时间戳
     */
    private void enqueueDelayFired(DelayRequest delay, long now) {
        if (delay.executionId() == null || delay.executionId().isBlank()) {
            return;
        }
        FlowAdvanceEvent event = FlowAdvanceEvent.delayFired(
            StringUtil.newId(),
            delay.tenantId(),
            delay.executionId(),
            delay.taskRunId(),
            delay.delayId(),
            now
        );
        pendingAdvanceQueue.add(event);
    }

    /**
     * 判断三个待处理内存队列中是否仍有未消费事件。
     *
     * @return 仍有待处理事件返回 {@code true}
     */
    private boolean hasPendingEvents() {
        return !pendingControlQueue.isEmpty() || !pendingAdvanceQueue.isEmpty() || !pendingTaskQueue.isEmpty();
    }

    /**
     * 递增队列泵动步数并在超出上限时立即抛错防死循环。
     *
     * @param current 当前已执行步数
     * @param maxSteps 最大允许步数
     * @return 递增后的步数
     */
    private static int incrementSteps(int current, int maxSteps) {
        int next = current + 1;
        if (next > maxSteps) {
            throw new IllegalStateException("Scenario harness drainAll exceeded maxSteps=" + maxSteps);
        }
        return next;
    }

    /**
     * 校验单个 {@link State} 的历史轨迹时间戳严格单调非递减。
     *
     * @param label 断言描述标签
     * @param state 待校验状态对象
     */
    private static void assertMonotonicHistories(String label, State state) {
        List<State.History> histories = ListUtils.emptyOnNull(state.getHistories());
        assertThat(histories)
            .as("Global invariant #2: %s must have non-empty state history", label)
            .isNotEmpty();
        long prev = Long.MIN_VALUE;
        for (State.History history : histories) {
            assertThat(history.getDate())
                .as("Global invariant #2: %s history timestamp must not be null", label)
                .isNotNull();
            long ts = history.getDate().toEpochMilli();
            assertThat(ts)
                .as("Global invariant #2: %s history timestamps must be monotonically non-decreasing", label)
                .isGreaterThanOrEqualTo(prev);
            prev = ts;
        }
    }

    /**
     * 依次从环境变量、系统属性与默认值解析 PostgreSQL 连接参数。
     *
     * @param name 环境变量/系统属性名称
     * @param defaultValue 默认值
     * @return 解析结果
     */
    private static String resolveConfig(String name, String defaultValue) {
        String env = System.getenv(name);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        String sysProp = System.getProperty(name);
        if (sysProp != null && !sysProp.isBlank()) {
            return sysProp.trim();
        }
        return defaultValue;
    }

    /**
     * 在启动 Micronaut 上下文前预先探测 PostgreSQL 17 连通性，不可达时给出清晰指引。
     *
     * @param url JDBC 连接地址
     * @param user 数据库用户名
     * @param password 数据库密码
     */
    private static void verifyPostgresReachable(String url, String user, String password) {
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1");
        } catch (SQLException e) {
            throw new IllegalStateException(
                "Real PostgreSQL 17 is required for scenario tests but connection failed (" + url
                    + "). Set FLOW_UPSTREAM_TEST_URL / FLOW_UPSTREAM_TEST_USER / FLOW_UPSTREAM_TEST_PASSWORD"
                    + " to a running PostgreSQL 17 database. Cause: " + e.getMessage(),
                e
            );
        }
    }

    /**
     * 清理基座创建的独立临时 PostgreSQL schema。
     *
     * @param url JDBC 连接地址
     * @param user 数据库用户名
     * @param password 数据库密码
     * @param schema 待删除 schema 名称
     */
    private static void dropSchemaQuietly(String url, String user, String password, String schema) {
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            String quoted = statement.enquoteIdentifier(schema, true);
            statement.execute("DROP SCHEMA IF EXISTS " + quoted + " CASCADE");
        } catch (SQLException ignored) {
            // 临时容器或 schema 已销毁时忽略清理错误
        }
    }

    /**
     * 场景测试专用宿主用户对象。
     */
    public static class HostUser extends SessionUser {
    }

    /**
     * 场景测试专用可信宿主会话（租户归属唯一来源）。
     */
    public static class HostSession extends Session<HostUser> {
        /**
         * 返回可信会话企业标识。
         *
         * @return 企业标识
         */
        @Override
        public String getCompanyId() {
            return companyId;
        }
    }

    /**
     * 仅在场景基座激活（{@code flow.scenario.harness.enabled=true}）时生效的 Micronaut Bean 工厂，
     * 注入可控时钟与纯内存基础设施端口替身，绝不干扰常规单元测试。
     */
    @Factory
    @Requires(property = HARNESS_ENABLED_PROPERTY, value = "true")
    public static class ScenarioHarnessBeansFactory {
        /**
         * 提供替换默认 {@link FlowClock} 的可变时钟单例。
         *
         * @return {@link FlowClock.MutableFlowClock} 实例
         */
        @Singleton
        @Replaces(FlowClock.class)
        public FlowClock.MutableFlowClock mutableFlowClock() {
            return FlowClock.mutable(DEFAULT_INITIAL_EPOCH_MILLIS);
        }

        /**
         * 提供实现 {@link org.flow.core.runtime.ports.FlowTransportPort} 的纯内存传输端口替身。
         *
         * @return {@link InMemoryFlowTransport} 实例
         */
        @Singleton
        public InMemoryFlowTransport inMemoryFlowTransport() {
            return new InMemoryFlowTransport();
        }

        /**
         * 提供实现 {@link org.flow.core.runtime.ports.FlowTimerPort} 的纯内存计时端口替身。
         *
         * @return {@link InMemoryFlowTimer} 实例
         */
        @Singleton
        public InMemoryFlowTimer inMemoryFlowTimer() {
            return new InMemoryFlowTimer();
        }
    }

    /**
     * 场景测试探针行为函数接口，允许在不修改生产代码的前提下对真实 {@link FlowTaskRunner} 执行的叶子任务
     * 注入计数、可控异常（可重试/不可重试）、并发同步点或阻塞中断语义。
     */
    @FunctionalInterface
    public interface ProbeHandler {
        /**
         * 执行一次探针业务动作并返回节点输出映射。
         *
         * @param invocationIndex 当前 {@code probeKey} 第几次被实际执行（从 1 开始）
         * @param nodeContext 当前线程绑定的真实 {@link FlowNodeContext}
         * @param runContext 当前任务的 {@link RunContext}
         * @return 节点输出键值映射；允许为 {@code null}
         * @throws Exception 业务或技术异常（含 {@link org.flow.plugin.api.exceptions.FlowNodeException}）
         */
        Map<String, Object> execute(int invocationIndex, FlowNodeContext nodeContext, RunContext runContext) throws Exception;
    }

    /**
     * 可通过真实 YAML 定义与 {@link FlowTaskRunner} 端到端运行的场景探针任务插件，
     * 通过静态注册表按 {@code probeKey} 隔离不同用例的调用计数与自定义行为。
     */
    @SuperBuilder
    @ToString
    @EqualsAndHashCode
    @Getter
    @NoArgsConstructor
    @Plugin
    public static class ScenarioProbeTask extends Task implements RunnableTask<ScenarioProbeTask.Output> {
        private static ConcurrentHashMap<String, ProbeHandler> HANDLERS = new ConcurrentHashMap<>();
        private static ConcurrentHashMap<String, AtomicInteger> INVOCATION_COUNTS = new ConcurrentHashMap<>();

        private String probeKey;

        /**
         * 为指定 {@code probeKey} 注册自定义行为并清零其执行计数。
         *
         * @param probeKey 探针唯一键（建议每用例随机生成以防串扰）
         * @param handler 业务执行处理器；不能为 {@code null}
         */
        public static void register(String probeKey, ProbeHandler handler) {
            Objects.requireNonNull(handler, "handler must not be null");
            HANDLERS.put(probeKey, handler);
            INVOCATION_COUNTS.put(probeKey, new AtomicInteger(0));
        }

        /**
         * 注销指定 {@code probeKey} 对应的行为与计数记录。
         *
         * @param probeKey 探针唯一键
         */
        public static void unregister(String probeKey) {
            if (probeKey != null) {
                HANDLERS.remove(probeKey);
                INVOCATION_COUNTS.remove(probeKey);
            }
        }

        /**
         * 查询指定 {@code probeKey} 已被真实执行的累计次数。
         *
         * @param probeKey 探针唯一键
         * @return 累计实际执行次数
         */
        public static int invocationCount(String probeKey) {
            AtomicInteger counter = INVOCATION_COUNTS.get(probeKey);
            return counter == null ? 0 : counter.get();
        }

        /**
         * 执行探针任务，递增真实执行计数并委托给已注册的 {@link ProbeHandler}。
         *
         * @param runContext 当前步骤运行上下文
         * @return 节点输出结果对象
         * @throws Exception 当探针处理器抛出异常时透传抛出
         */
        @Override
        public Output run(RunContext runContext) throws Exception {
            String key = probeKey != null ? probeKey : getId();
            int count = INVOCATION_COUNTS.computeIfAbsent(key, ignored -> new AtomicInteger(0)).incrementAndGet();
            FlowNodeContext nodeContext = FlowNodeContextHolder.requireCurrent();
            ProbeHandler handler = HANDLERS.get(key);
            Map<String, Object> result = handler != null
                ? handler.execute(count, nodeContext, runContext)
                : Map.of("probeKey", key, "invocation", count);
            Map<String, Object> safeValues = result == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(result));
            return Output.builder()
                .values(safeValues)
                .invocation(count)
                .build();
        }

        /**
         * 场景探针任务输出载体。
         */
        @Builder
        @Getter
        public static class Output implements org.flow.core.models.tasks.Output {
            private Map<String, Object> values;
            private int invocation;
        }
    }
}
