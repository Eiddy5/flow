package org.flow.core.runtime.engine;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.lang3.tuple.Pair;
import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.core.models.Label;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.ExecutionMetadata;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.executions.TaskRunAttempt;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.Input;
import org.flow.core.models.flows.State;
import org.flow.core.models.tasks.FlowableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.models.tasks.retrys.AbstractRetry;
import org.flow.core.runtime.engine.support.EngineExpressionEvaluator;
import org.flow.core.runtime.engine.support.EngineInputResolver;
import org.flow.core.runtime.engine.support.EngineStateStore;
import org.flow.core.runtime.events.DelayRequest;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.events.OutboundAction;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.LoopRunMeta;
import org.flow.core.serializers.JacksonMapper;
import org.flow.core.utils.Either;
import org.flow.core.utils.ListUtils;
import org.flow.core.utils.MapUtils;
import org.flow.core.utils.TruthUtils;
import org.flow.plugin.core.debug.Return;
import org.flow.plugin.core.execution.Assert;
import org.flow.plugin.core.execution.Exit;
import org.flow.plugin.core.execution.Fail;
import org.flow.plugin.core.execution.Labels;
import org.flow.plugin.core.execution.SetVariables;
import org.flow.plugin.core.execution.UnsetVariables;
import org.flow.plugin.core.flow.AllowFailure;
import org.flow.plugin.core.flow.Dag;
import org.flow.plugin.core.flow.If;
import org.flow.plugin.core.flow.Loop;
import org.flow.plugin.core.flow.LoopUntil;
import org.flow.plugin.core.flow.OnChildFailureInterface;
import org.flow.plugin.core.flow.Parallel;
import org.flow.plugin.core.flow.Pause;
import org.flow.plugin.core.flow.Sequential;
import org.flow.plugin.core.flow.Sleep;
import org.flow.plugin.core.flow.Subflow;
import org.flow.plugin.core.flow.Switch;
import org.flow.plugin.core.flow.WorkingDirectory;
import org.flow.plugin.core.log.Log;
import org.flow.plugin.core.output.OutputValues;
import org.paas.common.util.StringUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 核心无锁纯内存编排状态机（零数据库、零网络 I/O），负责在单次 CAS 周期内连续折叠控制流、
 * 执行全部编排原语与正交组合语义、三级重试前置裁决、同步控制指令状态校验与终态不可变守卫。
 */
@Singleton
public class FlowAdvanceEngine {
    /** 单执行实例允许创建的 {@link TaskRun} 最大总数护栏。 */
    public static final int MAX_TASK_RUNS = 2_000;
    /** 单 {@link Loop} 集合循环允许派生的最大迭代轮次护栏。 */
    public static final int MAX_LOOP_ITERATIONS = 500;
    /** {@link Subflow} 允许的最大嵌套调用深度护栏。 */
    public static final int MAX_SUBFLOW_DEPTH = 10;
    /** 短退避与长退避分界阈值（30 秒）：小于等于走 {@code TASK_DELAYED}，大于走 {@code SCHEDULE_DELAY}。 */
    public static final long SHORT_BACKOFF_THRESHOLD_MILLIS = 30_000L;

    private static final int MAX_FOLD_ITERATIONS = 2_048;
    private static final String DELAY_PURPOSE_PAUSE_TIMEOUT = "PAUSE_TIMEOUT";
    private static final String DELAY_PURPOSE_SLEEP = "SLEEP";
    private static final String DELAY_PURPOSE_RETRY_BACKOFF = "RETRY_BACKOFF";
    private static final String DELAY_PURPOSE_RETRY_NEW_EXECUTION = "RETRY_NEW_EXECUTION";
    private static final String DELAY_PURPOSE_LOOP_UNTIL_INTERVAL = "LOOP_UNTIL_INTERVAL";

    private static final Logger LOG = LoggerFactory.getLogger(FlowAdvanceEngine.class);

    private FlowClock clock;
    private EngineExpressionEvaluator evaluator;
    private EngineInputResolver inputResolver;

    /**
     * 使用可控时钟、表达式求值器与输入输出解析器构造无锁状态机。
     *
     * @param clock 可控 UTC 毫秒时钟；为 {@code null} 时使用系统时钟
     * @param evaluator 表达式求值器；为 {@code null} 时使用独立默认实例
     * @param inputResolver 16 类非文件输入输出解析器；为 {@code null} 时自动构建
     */
    @Inject
    public FlowAdvanceEngine(
        @Nullable FlowClock clock,
        @Nullable EngineExpressionEvaluator evaluator,
        @Nullable EngineInputResolver inputResolver
    ) {
        this.clock = clock != null ? clock : FlowClock.system();
        this.evaluator = evaluator != null ? evaluator : EngineExpressionEvaluator.standalone();
        this.inputResolver = inputResolver != null ? inputResolver : new EngineInputResolver(this.evaluator);
    }

    /**
     * 创建不依赖 Micronaut 容器的纯内存状态机实例，适用于单元测试。
     *
     * @param clock 可控 UTC 毫秒时钟；为 {@code null} 时使用系统时钟
     * @return 新的 {@link FlowAdvanceEngine} 实例
     */
    public static FlowAdvanceEngine standalone(@Nullable FlowClock clock) {
        EngineExpressionEvaluator standaloneEvaluator = EngineExpressionEvaluator.standalone();
        return new FlowAdvanceEngine(clock, standaloneEvaluator, new EngineInputResolver(standaloneEvaluator));
    }

    /**
     * 消费一条实例级推进事件并在纯内存中连续折叠可立即推进的控制流，返回最新信封与全部待发外部动作。
     *
     * @param envelope 当前执行实例持久化信封；不能为 {@code null}
     * @param flow 实例绑定的流程定义；不能为 {@code null}
     * @param event 本次推进事件；不能为 {@code null}
     * @param taskOutputsByTaskId 已持久化的历史步骤产出（按 {@code taskId} 索引）；允许为 {@code null}
     * @return 本次纯内存推进结果（含新信封、待发动作、派生子执行规格与终态标识）
     * @throws NullPointerException 当 {@code envelope}、{@code flow} 或 {@code event} 为 {@code null} 时抛出
     */
    public AdvanceResult advance(
        ExecutionEnvelope envelope,
        FlowWithSource flow,
        FlowAdvanceEvent event,
        @Nullable Map<String, Map<String, Object>> taskOutputsByTaskId
    ) {
        Objects.requireNonNull(envelope, "envelope must not be null");
        Objects.requireNonNull(flow, "flow must not be null");
        Objects.requireNonNull(event, "event must not be null");

        long now = clock.nowMillis();
        EngineSession session = new EngineSession(envelope, flow, taskOutputsByTaskId, now);
        State.Type currentState = session.executionState();

        // 1. 终态绝对不可变守卫（仅放行 afterExecution 尾步自收敛，以及 RETRIED 退避派生）
        if (currentState == State.Type.QUEUED) {
            return AdvanceResult.unchanged(envelope);
        }
        if (currentState == State.Type.RETRIED) {
            return handleRetriedEvent(session, event);
        }
        if (isImmutableTerminal(currentState) || currentState == State.Type.FAILED) {
            return handleAfterExecutionEventOnTerminal(session, event);
        }

        // 2. 消费本次入站推进事件
        boolean consumed = applyAdvanceEvent(session, event);
        if (!consumed && !session.changed) {
            return AdvanceResult.unchanged(envelope);
        }

        // 3. 在单次 CAS 周期内持续纯内存折叠控制流，直至收敛或停在外部等待点
        foldUntilQuiescent(session);

        return session.buildResult();
    }

    /**
     * 执行同步控制指令（{@code PAUSE}/{@code RESUME}/{@code KILL}/{@code RESTART}/{@code REPLAY}），
     * 校验前置状态与业务约束（非法状态同步抛异常），并在内存中产出过渡态信封与外部动作。
     *
     * @param envelope 当前执行实例持久化信封；不能为 {@code null}
     * @param flow 当前绑定的流程定义；不能为 {@code null}
     * @param intent 控制意图；不能为 {@code null}
     * @param openChildExecutionIds 外部预查询的未终态子执行编号列表（仅 {@code KILL} 级联终止使用）；允许为 {@code null}
     * @return 控制指令执行后的最新信封与外部动作；对于 {@code REPLAY} 返回待落库的派生新实例信封
     * @throws IllegalStateException 当实例当前状态不允许该控制操作、并发重复恢复或重启新版本结构不兼容时抛出
     * @throws jakarta.validation.ConstraintViolationException 当 {@code RESUME} 提交的 {@code onResume} 输入校验失败时抛出
     * @throws IllegalArgumentException 当 {@code REPLAY} 指定的 {@code taskRunId} 不存在或参数非法时抛出
     */
    public AdvanceResult applyControl(
        ExecutionEnvelope envelope,
        FlowWithSource flow,
        ControlIntent intent,
        @Nullable List<String> openChildExecutionIds
    ) {
        Objects.requireNonNull(envelope, "envelope must not be null");
        Objects.requireNonNull(flow, "flow must not be null");
        Objects.requireNonNull(intent, "intent must not be null");

        long now = clock.nowMillis();
        return switch (intent.type()) {
            case PAUSE -> applyPauseControl(envelope, flow, intent, now);
            case RESUME -> applyResumeControl(envelope, flow, intent, now);
            case KILL -> applyKillControl(envelope, flow, intent, openChildExecutionIds, now);
            case RESTART -> applyRestartControl(envelope, flow, intent, now);
            case REPLAY -> applyReplayControl(envelope, flow, intent, now);
        };
    }

    /**
     * 处理主动暂停控制指令（仅允许 {@code RUNNING} 态）。
     *
     * @param envelope 当前执行信封
     * @param flow 流程定义
     * @param intent 暂停控制意图
     * @param now 当前 UTC 毫秒时间戳
     * @return 更新为 {@code PAUSED} 态的推进结果
     * @throws IllegalStateException 当实例不处于 {@code RUNNING} 态时抛出
     */
    private AdvanceResult applyPauseControl(
        ExecutionEnvelope envelope,
        FlowWithSource flow,
        ControlIntent intent,
        long now
    ) {
        State.Type current = envelope.execution().getState().getCurrent();
        if (current != State.Type.RUNNING) {
            throw new IllegalStateException("Cannot pause execution in state " + current + "; only RUNNING is allowed");
        }
        EngineSession session = new EngineSession(envelope, flow, null, now);
        session.stateStore.setManualPaused(true);
        session.setExecutionState(State.Type.PAUSED);
        session.markChanged();
        return session.buildResult();
    }

    /**
     * 处理恢复控制指令：校验 {@code PAUSED} 前置状态、定向 {@code Pause} 节点状态与 {@code onResume} 输入，
     * 取消过期超时定时器并推进恢复过渡态（并行多暂停场景下若仍有其他暂停节点则外层维持 {@code PAUSED}）。
     *
     * @param envelope 当前执行信封
     * @param flow 流程定义
     * @param intent 恢复控制意图
     * @param now 当前 UTC 毫秒时间戳
     * @return 更新状态并附带 {@code RESUME_ADVANCE} 及必要 {@code CANCEL_DELAY} 动作的推进结果
     * @throws IllegalStateException 当实例不处于 {@code PAUSED} 或目标暂停节点不处于 {@code PAUSED} 时抛出
     */
    private AdvanceResult applyResumeControl(
        ExecutionEnvelope envelope,
        FlowWithSource flow,
        ControlIntent intent,
        long now
    ) {
        State.Type current = envelope.execution().getState().getCurrent();
        if (current != State.Type.PAUSED) {
            throw new IllegalStateException("Cannot resume execution in state " + current + "; only PAUSED is allowed");
        }
        EngineSession session = new EngineSession(envelope, flow, null, now);
        String targetTaskRunId = intent.taskRunId();

        // 情形 1：主动控制暂停（无目标暂停步骤且无挂起 Pause 节点）
        List<TaskRun> pausedPauseRuns = session.findPausedPauseTaskRuns();
        if (targetTaskRunId == null || targetTaskRunId.isBlank()) {
            if (session.stateStore.isManualPaused() && pausedPauseRuns.isEmpty()) {
                session.stateStore.setManualPaused(false);
                session.setExecutionState(State.Type.RESTARTED);
                session.outboundActions.add(OutboundAction.advance(
                    FlowAdvanceEvent.resumeAdvance(
                        StringUtil.newId(),
                        session.tenantId(),
                        session.executionId(),
                        null,
                        now
                    )
                ));
                session.markChanged();
                return session.buildResult();
            }
            if (pausedPauseRuns.isEmpty()) {
                throw new IllegalStateException("Execution is PAUSED but no PAUSED taskRun was found to resume");
            }
            if (pausedPauseRuns.size() > 1) {
                throw new IllegalStateException(
                    "Multiple PAUSED taskRuns exist (" + pausedPauseRuns.size() + "); explicit taskRunId is required"
                );
            }
            targetTaskRunId = pausedPauseRuns.getFirst().getId();
        }

        TaskRun targetRun = session.findTaskRun(targetTaskRunId);
        if (targetRun == null) {
            throw new IllegalStateException("Target taskRun '" + targetTaskRunId + "' not found on execution '" + session.executionId() + "'");
        }
        if (targetRun.getState().getCurrent() != State.Type.PAUSED) {
            throw new IllegalStateException(
                "Target taskRun '" + targetTaskRunId + "' is in state " + targetRun.getState().getCurrent()
                    + " and cannot be resumed"
            );
        }
        Task task = flow.findTaskByTaskIdOrNull(targetRun.getTaskId());
        if (!(task instanceof Pause pauseTask)) {
            throw new IllegalStateException("Target taskRun '" + targetTaskRunId + "' does not belong to a Pause task");
        }

        // 校验 onResume 输入（失败同步抛 ConstraintViolationException，零状态变更）
        Map<String, Object> baseContext = session.buildExpressionContext(pauseTask, targetRun, null);
        List<Input<?>> onResumeDecl = pauseTask.getOnResume();
        Map<String, Object> validatedInputs = onResumeDecl != null && !onResumeDecl.isEmpty()
            ? inputResolver.resolveAndValidateInputs(onResumeDecl, intent.onResumeInputs(), baseContext)
            : new LinkedHashMap<>(intent.onResumeInputs());

        // 记录恢复输入与恢复者身份（resumed.by = actorId）
        Map<String, Object> resumedMeta = new LinkedHashMap<>();
        resumedMeta.put("by", intent.actorId());
        resumedMeta.put("on", now);
        resumedMeta.put("to", State.Type.SUCCESS.name());

        Map<String, Object> pauseOutput = new LinkedHashMap<>();
        pauseOutput.put("onResume", validatedInputs);
        pauseOutput.put("resumed", resumedMeta);
        session.putInlineOutput(pauseTask.getId(), pauseOutput);

        Map<String, Object> pauseState = session.stateStore.taskState(targetTaskRunId);
        pauseState.put("resumedBy", intent.actorId());
        pauseState.put("resumedAt", now);
        pauseState.put("resumedTo", State.Type.SUCCESS.name());
        if (intent.actorId() != null && !intent.actorId().isBlank()) {
            session.stateStore.setActorId(intent.actorId());
        }

        // 取消过期超时定时器（若有）
        String cancelWorkflowId = session.stateStore.clearActiveDelay(targetTaskRunId);
        if (cancelWorkflowId != null && !cancelWorkflowId.isBlank()) {
            session.outboundActions.add(OutboundAction.cancelDelay(cancelWorkflowId));
        }

        // Pause 节点进入 RESTARTED 过渡态（确保轨迹经 PAUSED -> RESTARTED -> RUNNING -> SUCCESS）
        session.replaceTaskRun(updateTaskRunState(targetRun, State.Type.RESTARTED, now));

        // 解除可能叠加的主动暂停，但若同实例仍有其他 PAUSED 暂停节点，外层维持 PAUSED（CMB-01）
        session.stateStore.setManualPaused(false);
        boolean hasOtherPaused = !session.findPausedPauseTaskRuns().isEmpty();
        if (!hasOtherPaused) {
            session.setExecutionState(State.Type.RESTARTED);
        }

        session.outboundActions.add(OutboundAction.advance(
            FlowAdvanceEvent.resumeAdvance(
                StringUtil.newId(),
                session.tenantId(),
                session.executionId(),
                targetTaskRunId,
                now
            )
        ));
        session.markChanged();
        return session.buildResult();
    }

    /**
     * 处理强行终止控制指令：终态幂等返回；{@code QUEUED}/{@code RETRIED} 直接转 {@code KILLED} 并取消延迟；
     * 无在途 Worker 且无未终结子执行直接收敛 {@code KILLED}，否则置 {@code KILLING} 并广播中断与级联终止。
     *
     * @param envelope 当前执行信封
     * @param flow 流程定义
     * @param intent 终止控制意图
     * @param openChildExecutionIds 未终态子执行编号列表；允许为 {@code null}
     * @param now 当前 UTC 毫秒时间戳
     * @return 终止处理结果
     */
    private AdvanceResult applyKillControl(
        ExecutionEnvelope envelope,
        FlowWithSource flow,
        ControlIntent intent,
        @Nullable List<String> openChildExecutionIds,
        long now
    ) {
        State.Type current = envelope.execution().getState().getCurrent();
        if (isImmutableTerminal(current) || current == State.Type.FAILED) {
            return AdvanceResult.unchanged(envelope);
        }

        EngineSession session = new EngineSession(envelope, flow, null, now);
        if (current == State.Type.QUEUED) {
            session.queuedSeq = null;
            session.setExecutionState(State.Type.KILLED);
            session.endDate = now;
            session.terminalReached = true;
            session.markChanged();
            return session.buildResult();
        }

        if (current == State.Type.RETRIED) {
            String workflowId = session.stateStore.pendingNewExecutionWorkflowId();
            if (workflowId != null && !workflowId.isBlank()) {
                session.outboundActions.add(OutboundAction.cancelDelay(workflowId));
            }
            session.stateStore.setPendingNewExecutionDelay(null, null);
            session.setExecutionState(State.Type.KILLED);
            session.endDate = now;
            session.terminalReached = true;
            session.markChanged();
            return session.buildResult();
        }

        performTreeKill(session, openChildExecutionIds);
        return session.buildResult();
    }

    /**
     * 处理失败实例原位重启控制指令：仅允许 {@code FAILED} 状态；若指定新版本则强制校验全部已成功步骤
     * 的结构兼容性（不兼容同步抛 {@link IllegalStateException}）；兼容时沿用原编号、更新版本号、
     * 保留已成功步骤并重设失败与未终结步骤，经 {@code FAILED -> RESTARTED} 续跑。
     *
     * @param envelope 当前执行信封
     * @param flow 当前流程定义
     * @param intent 重启控制意图
     * @param now 当前 UTC 毫秒时间戳
     * @return 原位重启后的过渡态结果与 {@code RESUME_ADVANCE} 推进动作
     * @throws IllegalStateException 当实例不处于 {@code FAILED} 或新版本移除已成功步骤时抛出
     */
    private AdvanceResult applyRestartControl(
        ExecutionEnvelope envelope,
        FlowWithSource flow,
        ControlIntent intent,
        long now
    ) {
        State.Type current = envelope.execution().getState().getCurrent();
        if (current != State.Type.FAILED) {
            throw new IllegalStateException("Cannot restart execution in state " + current + "; only FAILED is allowed");
        }

        FlowWithSource targetFlow = intent.targetFlow() != null ? intent.targetFlow() : flow;
        validateRestartCompatibility(envelope.execution(), targetFlow);

        EngineSession session = new EngineSession(envelope, targetFlow, null, now);
        Set<String> errorsAndFinallyTaskIds = collectErrorAndFinallyTaskIds(targetFlow);
        List<TaskRun> existing = new ArrayList<>(session.taskRuns);
        List<TaskRun> preserved = new ArrayList<>();
        Set<String> keepIds = new LinkedHashSet<>();

        // 第一轮：识别所有应保留的已成功非容器步骤和全部未失败的容器，同时清理失败与未终结步骤
        for (TaskRun run : existing) {
            if (session.stateStore.isAfterExecutionTaskRun(run.getId())) {
                session.stateStore.clearForTaskRun(run.getId(), run.getTaskId());
                continue;
            }
            if (errorsAndFinallyTaskIds.contains(run.getTaskId())) {
                session.stateStore.clearForTaskRun(run.getId(), run.getTaskId());
                continue;
            }
            State.Type st = run.getState().getCurrent();
            Task def = targetFlow.findTaskByTaskIdOrNull(run.getTaskId());
            if (st == State.Type.SUCCESS || st == State.Type.WARNING || st == State.Type.SKIPPED) {
                preserved.add(run);
                keepIds.add(run.getId());
            } else if (def != null && isContainerTask(def)) {
                // 失败或未终结容器重设为 RUNNING，以便重新调度其内部失败及未终结子步骤（INT-17）
                session.stateStore.setContainerInterruptTarget(run.getId(), null);
                if (def instanceof Loop) {
                    session.stateStore.clearForTaskRun(run.getId(), run.getTaskId());
                } else {
                    TaskRun reopened = updateTaskRunState(run, State.Type.RUNNING, now);
                    preserved.add(reopened);
                    keepIds.add(reopened.getId());
                }
            } else if (def instanceof Subflow subflowDef
                && subflowDef.getRestartBehavior() == org.flow.core.models.tasks.ExecutableTask.RestartBehavior.RETRY_FAILED
                && session.stateStore.findTaskState(run.getId()).get("childExecutionId") != null) {
                // INT-16: Subflow.restartBehavior=RETRY_FAILED 原位重启原失败子实例并保留父步骤追踪
                String existingChildId = String.valueOf(session.stateStore.findTaskState(run.getId()).get("childExecutionId"));
                TaskRun reopenedSubflow = updateTaskRunState(run, State.Type.RUNNING, now);
                preserved.add(reopenedSubflow);
                keepIds.add(reopenedSubflow.getId());
                String originalId = session.execution.getOriginalId() != null && !session.execution.getOriginalId().isBlank()
                    ? session.execution.getOriginalId()
                    : session.executionId();
                session.childExecutions.add(ChildExecutionSpec.restartSubflow(
                    session.tenantId(),
                    existingChildId,
                    subflowDef.getFlowId(),
                    subflowDef.getRevision(),
                    session.executionId(),
                    originalId,
                    reopenedSubflow.getId(),
                    intent.actorId() != null ? intent.actorId() : session.stateStore.actorId(),
                    session.executionDepth() + 1
                ));
            } else {
                // 失败或原未终结叶子（含 Subflow NEW_EXECUTION / DAG 在途兄弟）移除并清理内部状态，待重启后重新派发
                session.stateStore.clearForTaskRun(run.getId(), run.getTaskId());
            }
        }

        // 若有保留节点的父容器不在 keepIds 中，则剔除孤儿记录防状态不一致
        List<TaskRun> cleaned = new ArrayList<>(preserved.size());
        for (TaskRun run : preserved) {
            if (run.getParentTaskRunId() == null || keepIds.contains(run.getParentTaskRunId())) {
                cleaned.add(run);
            }
        }

        session.taskRuns.clear();
        session.taskRuns.addAll(cleaned);
        session.stateStore.setManualPaused(false);
        session.stateStore.setPendingExitState(null);
        session.stateStore.setLoopExitState(null);
        session.stateStore.clearAllActiveDelays();
        if (intent.actorId() != null && !intent.actorId().isBlank()) {
            session.stateStore.setActorId(intent.actorId());
        }
        session.execution = session.execution.withFlowRevision(targetFlow.getRevision());
        session.endDate = null;
        session.outputs = null;
        session.setExecutionState(State.Type.RESTARTED);
        session.outboundActions.add(OutboundAction.advance(
            FlowAdvanceEvent.resumeAdvance(
                StringUtil.newId(),
                session.tenantId(),
                session.executionId(),
                null,
                now
            )
        ));
        session.markChanged();
        return session.buildResult();
    }

    /**
     * 处理指定步骤重放控制指令：不修改源实例，基于源快照派生全新执行实例（保留 {@code originalExecutionId}
     * 与 {@code parentExecutionId}），保留重放点之前及未受影响兄弟分支的步骤产出，重设目标及下游与未终结兄弟。
     *
     * @param envelope 源执行实例信封
     * @param flow 源流程定义
     * @param intent 重放控制意图
     * @param now 当前 UTC 毫秒时间戳
     * @return 包含派生新执行实例信封的结果（新实例初始态为 {@code CREATED}，由协调器落库并走并发限流）
     * @throws IllegalArgumentException 当指定的 {@code taskRunId} 不存在时抛出
     */
    private AdvanceResult applyReplayControl(
        ExecutionEnvelope envelope,
        FlowWithSource flow,
        ControlIntent intent,
        long now
    ) {
        FlowWithSource targetFlow = intent.targetFlow() != null ? intent.targetFlow() : flow;
        Execution sourceExec = envelope.execution();
        String newExecutionId = (intent.replayExecutionId() != null && !intent.replayExecutionId().isBlank())
            ? intent.replayExecutionId()
            : StringUtil.newId();
        String originalId = sourceExec.getOriginalId() != null && !sourceExec.getOriginalId().isBlank()
            ? sourceExec.getOriginalId()
            : sourceExec.getId();

        List<TaskRun> sourceRuns = ListUtils.emptyOnNull(sourceExec.getTaskRunList());
        String targetTaskRunId = intent.taskRunId();
        TaskRun targetRun = null;
        if (targetTaskRunId != null && !targetTaskRunId.isBlank()) {
            for (TaskRun run : sourceRuns) {
                if (targetTaskRunId.equals(run.getId())) {
                    targetRun = run;
                    break;
                }
            }
            if (targetRun == null) {
                throw new IllegalArgumentException(
                    "Replay target taskRunId '" + targetTaskRunId + "' not found on execution '" + sourceExec.getId() + "'"
                );
            }
        }

        // 计算重放时需要移除的步骤运行记录（目标自身 + 同容器内后续/依赖下游 + 目标子树 + 原未终结步骤 + errors/finally/afterExecution）
        EngineStateStore sourceStore = EngineStateStore.load(sourceExec);
        Set<String> dropRunIds = computeReplayDropSet(targetFlow, sourceRuns, targetRun, sourceStore);
        Set<String> ancestorRunIds = computeAncestorRunIds(sourceRuns, targetRun);

        // 为保留的 TaskRun 重映射新 ID，避免跨实例 task_run_id 冲突
        Map<String, String> remap = new LinkedHashMap<>();
        for (TaskRun run : sourceRuns) {
            if (!dropRunIds.contains(run.getId())) {
                remap.put(run.getId(), StringUtil.newId());
            }
        }

        EngineStateStore newStore = EngineStateStore.load(sourceExec);
        newStore.setManualPaused(false);
        newStore.setPendingExitState(null);
        newStore.setLoopExitState(null);
        newStore.clearAllActiveDelays();
        if (intent.actorId() != null && !intent.actorId().isBlank()) {
            newStore.setActorId(intent.actorId());
        }

        List<TaskRun> replayedRuns = new ArrayList<>();
        Set<String> droppedTaskIds = new HashSet<>();
        for (TaskRun run : sourceRuns) {
            if (dropRunIds.contains(run.getId())) {
                droppedTaskIds.add(run.getTaskId());
                newStore.clearForTaskRun(run.getId(), run.getTaskId());
                continue;
            }
            String mappedId = remap.get(run.getId());
            String mappedParent = run.getParentTaskRunId() == null ? null : remap.get(run.getParentTaskRunId());
            if (run.getParentTaskRunId() != null && mappedParent == null) {
                continue;
            }
            State nextState = ancestorRunIds.contains(run.getId())
                ? new State(State.Type.RUNNING, List.of(new State.History(State.Type.RUNNING, Instant.ofEpochMilli(now))))
                : run.getState();
            TaskRun cloned = TaskRun.builder()
                .tenantId(sourceExec.getTenantId())
                .id(mappedId)
                .executionId(newExecutionId)
                .flowId(targetFlow.getId())
                .taskId(run.getTaskId())
                .parentTaskRunId(mappedParent)
                .value(run.getValue())
                .attempts(run.getAttempts())
                .assetEmits(run.getAssetEmits())
                .state(nextState)
                .iteration(run.getIteration())
                .dynamic(run.getDynamic())
                .forceExecution(run.getForceExecution())
                .build();
            replayedRuns.add(cloned);
            // 同步搬迁保留容器或步骤的扩展状态键
            Map<String, Object> oldTaskState = sourceStore.findTaskState(run.getId());
            if (!oldTaskState.isEmpty()) {
                newStore.removeTaskState(run.getId());
                newStore.taskState(mappedId).putAll(oldTaskState);
            }
        }
        for (String droppedTaskId : droppedTaskIds) {
            newStore.removeInlineOutput(droppedTaskId);
        }

        State initialState = createState(State.Type.CREATED, now);
        ExecutionMetadata metadata = ExecutionMetadata.builder()
            .attemptNumber(1)
            .originalCreatedDate(Instant.ofEpochMilli(now))
            .executionDepth(0)
            .build();
        Execution replayedExecution = new Execution(
            sourceExec.getTenantId(),
            newExecutionId,
            targetFlow.getId(),
            targetFlow.getRevision(),
            replayedRuns,
            sourceExec.getInputs(),
            sourceExec.getLabels(),
            EngineStateStore.userVariables(sourceExec),
            initialState,
            sourceExec.getId(),
            originalId,
            sourceExec.getTrigger(),
            false,
            metadata,
            null,
            sourceExec.getTraceParent(),
            null,
            null,
            null,
            null
        );
        replayedExecution = newStore.writeInto(replayedExecution);

        ExecutionEnvelope replayedEnvelope = ExecutionEnvelope.from(
            replayedExecution,
            ExecutionKind.NORMAL,
            sourceExec.getId(),
            originalId,
            null,
            null,
            null,
            false,
            null,
            now,
            null,
            now,
            null,
            Collections.emptyMap(),
            List.of()
        );
        return AdvanceResult.from(replayedEnvelope, List.of(), List.of(), true, false);
    }

    /**
     * 处理 {@code RETRIED} 状态下收到的延迟到期事件（{@code CREATE_NEW_EXECUTION} 派生新运行实例）。
     *
     * @param session 当前状态机工作会话
     * @param event 入站推进事件
     * @return 命中匹配延迟时返回含新实例派生规格的结果，否则幂等忽略
     */
    private AdvanceResult handleRetriedEvent(EngineSession session, FlowAdvanceEvent event) {
        if (event.type() != FlowAdvanceEvent.Type.DELAY_FIRED && event.type() != FlowAdvanceEvent.Type.RETRY_FIRED) {
            return AdvanceResult.unchanged(session.initialEnvelope);
        }
        String expectedDelayId = session.stateStore.pendingNewExecutionDelayId();
        if (expectedDelayId == null || !expectedDelayId.equals(event.delayId())) {
            return AdvanceResult.unchanged(session.initialEnvelope);
        }
        session.stateStore.setPendingNewExecutionDelay(null, null);
        int nextAttempt = (session.execution.getMetadata() != null && session.execution.getMetadata().getAttemptNumber() != null
            ? session.execution.getMetadata().getAttemptNumber()
            : 1) + 1;
        String originalId = session.execution.getOriginalId() != null && !session.execution.getOriginalId().isBlank()
            ? session.execution.getOriginalId()
            : session.executionId();
        ChildExecutionSpec retrySpec = ChildExecutionSpec.from(
            session.tenantId(),
            StringUtil.newId(),
            session.flow.getId(),
            session.flow.getRevision(),
            ExecutionKind.NORMAL,
            session.executionId(),
            originalId,
            null,
            null,
            session.execution.getInputs(),
            EngineStateStore.userVariables(session.execution),
            session.execution.getLabels(),
            session.stateStore.actorId(),
            null,
            session.executionDepth(),
            nextAttempt,
            false
        );
        session.childExecutions.add(retrySpec);
        session.markChanged();
        return session.buildResult();
    }

    /**
     * 处理终态实例上收到的事件：仅允许已标记的 {@code afterExecution} 尾步收敛自身并继续推进剩余尾步，
     * 绝不修改 {@code Execution} 主终态与 {@code endDate}；其余所有迟到事件一律静默丢弃。
     *
     * @param session 当前状态机工作会话
     * @param event 入站推进事件
     * @return 尾步推进结果或幂等不变结果
     */
    private AdvanceResult handleAfterExecutionEventOnTerminal(EngineSession session, FlowAdvanceEvent event) {
        if (event.taskRunId() == null || !session.stateStore.isAfterExecutionTaskRun(event.taskRunId())) {
            return AdvanceResult.unchanged(session.initialEnvelope);
        }
        if (event.type() != FlowAdvanceEvent.Type.TASK_RESULT
            && event.type() != FlowAdvanceEvent.Type.DELAY_FIRED
            && event.type() != FlowAdvanceEvent.Type.SUBFLOW_ENDED
            && event.type() != FlowAdvanceEvent.Type.LOOP_ENDED) {
            return AdvanceResult.unchanged(session.initialEnvelope);
        }
        TaskRun afterRun = session.findTaskRun(event.taskRunId());
        if (afterRun == null || afterRun.getState().isTerminated()) {
            return AdvanceResult.unchanged(session.initialEnvelope);
        }
        if (event.type() == FlowAdvanceEvent.Type.DELAY_FIRED) {
            String activeDelay = session.stateStore.activeDelayId(afterRun.getId());
            if (activeDelay == null || !activeDelay.equals(event.delayId())) {
                return AdvanceResult.unchanged(session.initialEnvelope);
            }
            session.stateStore.clearActiveDelay(afterRun.getId());
            session.replaceTaskRun(updateTaskRunState(afterRun, State.Type.SUCCESS, session.now));
        } else {
            State.Type targetState = event.outcomeState() != null
                ? event.outcomeState()
                : (event.childState() != null ? event.childState() : State.Type.SUCCESS);
            TaskRun updated = finishAttempt(afterRun, targetState, session.now);
            session.replaceTaskRun(updated);
            if (!event.outputs().isEmpty()) {
                if (event.type() == FlowAdvanceEvent.Type.TASK_RESULT) {
                    session.mergedOutputs.put(afterRun.getTaskId(), new LinkedHashMap<>(event.outputs()));
                } else {
                    session.putInlineOutput(afterRun.getTaskId(), event.outputs());
                }
            }
        }
        session.markChanged();
        advanceAfterExecutionTasks(session);
        // 强制守卫：绝不改变终态和 terminalReached（终态已在之前到达）
        return AdvanceResult.from(
            session.buildUpdatedEnvelope(),
            session.outboundActions,
            session.childExecutions,
            true,
            false
        );
    }

    /**
     * 消费常规入站推进事件并更新对应步骤或实例状态。
     *
     * @param session 当前状态机工作会话
     * @param event 入站推进事件
     * @return 若事件有效并触发了状态更新返回 {@code true}，若应幂等丢弃返回 {@code false}
     */
    private boolean applyAdvanceEvent(EngineSession session, FlowAdvanceEvent event) {
        return switch (event.type()) {
            case START -> {
                if (session.executionState() == State.Type.CREATED) {
                    session.setExecutionState(State.Type.RUNNING);
                    session.markChanged();
                    yield true;
                }
                yield false;
            }
            case RESUME_ADVANCE -> handleResumeAdvanceEvent(session, event);
            case TASK_RESULT -> handleTaskResultEvent(session, event);
            case DELAY_FIRED, RETRY_FIRED -> handleDelayOrRetryFiredEvent(session, event);
            case SUBFLOW_ENDED -> handleSubflowEndedEvent(session, event);
            case LOOP_ENDED -> handleLoopEndedEvent(session, event);
            default -> false;
        };
    }

    /**
     * 处理恢复后推进事件（{@code RESUME_ADVANCE}），完成 {@code RESTARTED -> RUNNING} 过渡态与恢复后的 {@code Pause} 节点收尾。
     *
     * @param session 当前工作会话
     * @param event 恢复推进事件
     * @return 发生状态变更返回 {@code true}
     */
    private boolean handleResumeAdvanceEvent(EngineSession session, FlowAdvanceEvent event) {
        boolean touched = false;
        if (session.executionState() == State.Type.RESTARTED) {
            session.setExecutionState(State.Type.RUNNING);
            session.markChanged();
            touched = true;
        }
        if (event.taskRunId() != null && !event.taskRunId().isBlank()) {
            TaskRun run = session.findTaskRun(event.taskRunId());
            if (run != null && run.getState().getCurrent() == State.Type.RESTARTED) {
                TaskRun running = updateTaskRunState(run, State.Type.RUNNING, session.now);
                session.replaceTaskRun(running);
                session.markChanged();
                touched = true;
            }
        }
        return touched || session.executionState() == State.Type.PAUSED || session.executionState() == State.Type.RUNNING;
    }

    /**
     * 处理叶子节点单次尝试执行结果回流（{@code TASK_RESULT}）。
     *
     * @param session 当前工作会话
     * @param event 任务结果事件
     * @return 有效消费返回 {@code true}，迟到或过期尝试返回 {@code false}
     */
    private boolean handleTaskResultEvent(EngineSession session, FlowAdvanceEvent event) {
        if (event.taskRunId() == null) {
            return false;
        }
        TaskRun taskRun = session.findTaskRun(event.taskRunId());
        if (taskRun == null || taskRun.getState().isTerminated()) {
            return false;
        }
        if (event.attempt() != null && event.attempt() < taskRun.attemptNumber()) {
            return false;
        }

        Task task = session.flow.findTaskByTaskIdOrNull(taskRun.getTaskId());
        State.Type outcome = event.outcomeState() != null ? event.outcomeState() : State.Type.SUCCESS;

        // 仅合并入本次单次推进内存工作上下文，绝不双写外部任务输出进 executions.value（P1-19）
        if (!event.outputs().isEmpty()) {
            session.mergedOutputs.put(taskRun.getTaskId(), new LinkedHashMap<>(event.outputs()));
        }

        // 若实例正在 KILLING，所有回报一律收敛为 KILLED
        if (session.executionState() == State.Type.KILLING) {
            session.replaceTaskRun(finishAttempt(taskRun, State.Type.KILLED, session.now));
            session.markChanged();
            return true;
        }

        // 若存在并行非终止 Exit 等待兄弟收敛，被中断兄弟统一归位 CANCELLED
        if (session.stateStore.pendingExitState() != null) {
            session.replaceTaskRun(finishAttempt(taskRun, State.Type.CANCELLED, session.now));
            session.markChanged();
            return true;
        }

        // 若祖先 Parallel/Dag 容器已进入显式 CANCEL/FAIL 中断收敛模式，且本步骤已被标记 KILLING 或回报中断/失败结果
        State.Type interruptTarget = findEnclosingInterruptTarget(session, taskRun);
        if (interruptTarget != null && (
            taskRun.getState().getCurrent() == State.Type.KILLING
                || outcome == State.Type.KILLED
                || outcome == State.Type.CANCELLED
                || outcome == State.Type.FAILED
        )) {
            session.replaceTaskRun(finishAttempt(taskRun, interruptTarget, session.now));
            session.markChanged();
            return true;
        }

        if (outcome == State.Type.SUCCESS || outcome == State.Type.WARNING) {
            State.Type finalTaskState = outcome;
            if (finalTaskState == State.Type.SUCCESS && session.stateStore.isTaskWarningOnRetry(taskRun.getId())) {
                finalTaskState = State.Type.WARNING;
            }
            if (finalTaskState == State.Type.WARNING && task != null && task.isAllowWarning()) {
                finalTaskState = State.Type.SUCCESS;
            }
            session.replaceTaskRun(finishAttempt(taskRun, finalTaskState, session.now));
            session.markChanged();
            return true;
        }

        // 失败 / 被杀 / 被取消：检查 runner 透传的 retryable 标志后进入三级重试前置裁决
        boolean retryable = !Boolean.FALSE.equals(event.triggerMeta().get("retryable"));
        if (outcome == State.Type.KILLED || outcome == State.Type.CANCELLED) {
            retryable = false;
        }
        handleLeafFailure(session, task, taskRun, retryable, event.errorMessage());
        session.markChanged();
        return true;
    }

    /**
     * 处理定时器到期或重试到期事件（{@code DELAY_FIRED}/{@code RETRY_FIRED}），按 {@code activeDelayId} 幂等校验。
     *
     * @param session 当前工作会话
     * @param event 延迟到期事件
     * @return 匹配并消费返回 {@code true}，过期或已取消返回 {@code false}
     */
    private boolean handleDelayOrRetryFiredEvent(EngineSession session, FlowAdvanceEvent event) {
        if (event.taskRunId() == null) {
            // P0-1 (CTL-34): 延迟启动子流程/实例的 DELAYED_START 唤醒（无 taskRunId）
            if (session.executionState() != State.Type.CREATED) {
                return false;
            }
            String expectedStartDelayId = session.stateStore.delayedStartDelayId();
            if (expectedStartDelayId == null) {
                return false;
            }
            if (event.delayId() != null && !event.delayId().isBlank() && !expectedStartDelayId.equals(event.delayId())) {
                return false;
            }
            session.stateStore.setDelayedStartDelay(null, null);
            session.setExecutionState(State.Type.RUNNING);
            session.markChanged();
            return true;
        }
        TaskRun taskRun = session.findTaskRun(event.taskRunId());
        if (taskRun == null || taskRun.getState().isTerminated()) {
            return false;
        }
        if (event.delayId() != null && !event.delayId().isBlank()) {
            String expectedDelayId = session.stateStore.activeDelayId(taskRun.getId());
            if (expectedDelayId == null || !expectedDelayId.equals(event.delayId())) {
                // 过期定时器幂等丢弃（CTL-29）
                return false;
            }
        }
        session.stateStore.clearActiveDelay(taskRun.getId());

        Task task = session.flow.findTaskByTaskIdOrNull(taskRun.getTaskId());
        State.Type taskState = taskRun.getState().getCurrent();

        // 情形 1：长退避原位重试到期
        if (taskState == State.Type.RETRYING) {
            int nextAttempt = taskRun.attemptNumber() + 1;
            TaskRun restarted = startNewAttempt(taskRun, session.now);
            session.replaceTaskRun(restarted);
            if (session.executionState() == State.Type.RETRYING && session.findPausedPauseTaskRuns().isEmpty()) {
                session.setExecutionState(State.Type.RUNNING);
            }
            if (task != null && isInlineLeafTask(task)) {
                executeInlineLeafTask(session, task, restarted);
            } else if (task != null) {
                dispatchExternalTask(session, task, restarted, nextAttempt, null);
            }
            session.markChanged();
            return true;
        }

        // 情形 2：Sleep 到期
        if (task instanceof Sleep) {
            session.replaceTaskRun(updateTaskRunState(taskRun, State.Type.SUCCESS, session.now));
            session.markChanged();
            return true;
        }

        // 情形 3：Pause 超时到期
        if (task instanceof Pause pauseTask) {
            if (taskState != State.Type.PAUSED) {
                return false;
            }
            Pause.Behavior behavior = renderPauseBehavior(session, pauseTask, taskRun);
            Map<String, Object> resumedMeta = new LinkedHashMap<>();
            resumedMeta.put("by", null);
            resumedMeta.put("on", session.now);
            Map<String, Object> pauseState = session.stateStore.taskState(taskRun.getId());

            switch (behavior) {
                case RESUME -> {
                    resumedMeta.put("to", State.Type.SUCCESS.name());
                    pauseState.put("resumedTo", State.Type.SUCCESS.name());
                    session.putInlineOutput(pauseTask.getId(), Map.of("onResume", Map.of(), "resumed", resumedMeta));
                    TaskRun restarted = updateTaskRunState(taskRun, State.Type.RESTARTED, session.now);
                    TaskRun running = updateTaskRunState(restarted, State.Type.RUNNING, session.now);
                    session.replaceTaskRun(running);
                    if (session.executionState() == State.Type.PAUSED && session.findPausedPauseTaskRuns().isEmpty()) {
                        session.setExecutionState(State.Type.RESTARTED);
                        session.setExecutionState(State.Type.RUNNING);
                    }
                }
                case WARN -> {
                    resumedMeta.put("to", State.Type.WARNING.name());
                    pauseState.put("resumedTo", State.Type.WARNING.name());
                    session.putInlineOutput(pauseTask.getId(), Map.of("onResume", Map.of(), "resumed", resumedMeta));
                    TaskRun restarted = updateTaskRunState(taskRun, State.Type.RESTARTED, session.now);
                    TaskRun running = updateTaskRunState(restarted, State.Type.RUNNING, session.now);
                    session.replaceTaskRun(running);
                    if (session.executionState() == State.Type.PAUSED && session.findPausedPauseTaskRuns().isEmpty()) {
                        session.setExecutionState(State.Type.RESTARTED);
                        session.setExecutionState(State.Type.RUNNING);
                    }
                }
                case FAIL -> {
                    resumedMeta.put("to", State.Type.FAILED.name());
                    pauseState.put("resumedTo", State.Type.FAILED.name());
                    session.putInlineOutput(pauseTask.getId(), Map.of("onResume", Map.of(), "resumed", resumedMeta));
                    TaskRun failedPause = updateTaskRunState(taskRun, State.Type.RUNNING, session.now);
                    session.replaceTaskRun(failedPause);
                    pauseState.put("timedOutFailed", true);
                    if (session.executionState() == State.Type.PAUSED && session.findPausedPauseTaskRuns().isEmpty()) {
                        session.setExecutionState(State.Type.RUNNING);
                    }
                }
                case CANCEL -> {
                    resumedMeta.put("to", State.Type.CANCELLED.name());
                    pauseState.put("resumedTo", State.Type.CANCELLED.name());
                    session.putInlineOutput(pauseTask.getId(), Map.of("onResume", Map.of(), "resumed", resumedMeta));
                    session.replaceTaskRun(updateTaskRunState(taskRun, State.Type.CANCELLED, session.now));
                    triggerExitConvergence(session, taskRun, State.Type.CANCELLED, List.of());
                }
            }
            session.markChanged();
            return true;
        }

        // 情形 4：LoopUntil 轮询间隔到期，推进下一轮
        if (task instanceof LoopUntil) {
            Map<String, Object> loopState = session.stateStore.taskState(taskRun.getId());
            if (!Boolean.TRUE.equals(loopState.get("waitingInterval"))) {
                return false;
            }
            int currentIter = asInt(loopState.get("iteration"), 1);
            loopState.put("iteration", currentIter + 1);
            loopState.put("waitingInterval", false);
            session.replaceTaskRun(taskRun.withIteration(currentIter + 1));
            session.markChanged();
            return true;
        }

        return false;
    }

    /**
     * 处理同步子流程终态回流事件（{@code SUBFLOW_ENDED}）；子流程以 {@code FAILED}/{@code KILLED}/{@code CANCELLED}
     * 结束且开启 {@code transmitFailed} 时统一向上收敛为 {@code FAILED}（{@code CTL-31}/{@code INT-13}）。
     *
     * @param session 当前工作会话
     * @param event 子流程终态事件
     * @return 有效消费返回 {@code true}
     */
    private boolean handleSubflowEndedEvent(EngineSession session, FlowAdvanceEvent event) {
        if (event.taskRunId() == null) {
            return false;
        }
        TaskRun taskRun = session.findTaskRun(event.taskRunId());
        if (taskRun == null || taskRun.getState().isTerminated()) {
            return false;
        }
        Task task = session.flow.findTaskByTaskIdOrNull(taskRun.getTaskId());
        if (!(task instanceof Subflow subflow)) {
            return false;
        }

        State.Type childState = event.childState() != null ? event.childState() : State.Type.FAILED;
        Map<String, Object> subflowOutput = new LinkedHashMap<>();
        subflowOutput.put("executionId", event.childExecutionId());
        subflowOutput.put("state", childState.name());
        if (!event.outputs().isEmpty()) {
            subflowOutput.put("outputs", event.outputs());
        }
        session.putInlineOutput(subflow.getId(), subflowOutput);

        if (session.executionState() == State.Type.KILLING) {
            session.replaceTaskRun(finishAttempt(taskRun, State.Type.KILLED, session.now));
            session.markChanged();
            return true;
        }
        if (session.stateStore.pendingExitState() != null) {
            session.replaceTaskRun(finishAttempt(taskRun, State.Type.CANCELLED, session.now));
            session.markChanged();
            return true;
        }
        State.Type interruptTarget = findEnclosingInterruptTarget(session, taskRun);
        if (interruptTarget != null && (childState == State.Type.KILLED || childState == State.Type.CANCELLED || childState == State.Type.FAILED)) {
            session.replaceTaskRun(finishAttempt(taskRun, interruptTarget, session.now));
            session.markChanged();
            return true;
        }

        boolean childInError = childState == State.Type.FAILED
            || childState == State.Type.KILLED
            || childState == State.Type.CANCELLED;
        if (childInError) {
            if (Boolean.TRUE.equals(subflow.getTransmitFailed())) {
                handleLeafFailure(
                    session,
                    subflow,
                    taskRun,
                    false,
                    "Subflow '" + event.childExecutionId() + "' ended in state " + childState
                );
            } else {
                session.replaceTaskRun(finishAttempt(taskRun, State.Type.SUCCESS, session.now));
            }
            session.markChanged();
            return true;
        }

        State.Type resolvedState = childState == State.Type.WARNING && !subflow.isAllowWarning()
            ? State.Type.WARNING
            : State.Type.SUCCESS;
        session.replaceTaskRun(finishAttempt(taskRun, resolvedState, session.now));
        session.markChanged();
        return true;
    }

    /**
     * 处理循环子执行终态回流事件（{@code LOOP_ENDED}）：更新轮次统计、汇总输出、检查循环内 {@code Exit} 穿透
     * 以及 {@code breakWhen} 条件求值。
     *
     * @param session 当前工作会话
     * @param event 循环子执行终态事件
     * @return 有效消费返回 {@code true}
     */
    @SuppressWarnings("unchecked")
    private boolean handleLoopEndedEvent(EngineSession session, FlowAdvanceEvent event) {
        if (event.taskRunId() == null || event.childExecutionId() == null) {
            return false;
        }
        TaskRun loopRun = session.findTaskRun(event.taskRunId());
        if (loopRun == null || loopRun.getState().isTerminated()) {
            return false;
        }
        Task task = session.flow.findTaskByTaskIdOrNull(loopRun.getTaskId());
        if (!(task instanceof Loop loopTask)) {
            return false;
        }

        Map<String, Object> loopState = session.stateStore.taskState(loopRun.getId());
        Map<String, Object> runningMap = getOrCreateMap(loopState, "running");
        Object indexObj = runningMap.remove(event.childExecutionId());
        if (indexObj == null) {
            // 重复回流的终结事件，幂等忽略
            return false;
        }
        int iterIndex = asInt(indexObj, 0);
        State.Type childState = event.childState() != null ? event.childState() : State.Type.FAILED;

        Map<String, Object> terminatedCounts = getOrCreateMap(loopState, "terminatedCounts");
        int prevCount = asInt(terminatedCounts.get(childState.name()), 0);
        terminatedCounts.put(childState.name(), prevCount + 1);

        // 提取循环迭代输出（过滤掉内部穿透键）
        Map<String, Object> cleanOutputs = new LinkedHashMap<>(event.outputs());
        Object exitStateObj = cleanOutputs.remove(EngineStateStore.LOOP_EXIT_STATE_OUTPUT_KEY);

        List<Map<String, Object>> items = getListOfMaps(loopState, "items");
        Map<String, Object> itemMeta = iterIndex < items.size() ? items.get(iterIndex) : Collections.emptyMap();
        if (loopTask.getOutputs() != null && !loopTask.getOutputs().isEmpty()) {
            Map<String, Object> iterOutputsByIdx = getOrCreateMap(loopState, "outputsByIndex");
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("item", itemMeta);
            entry.put("outputs", cleanOutputs);
            iterOutputsByIdx.put(String.valueOf(iterIndex), entry);
        }

        // 检查循环内 Exit 穿透（CMB-34）
        if (exitStateObj != null) {
            State.Type exitState = State.Type.valueOf(String.valueOf(exitStateObj));
            loopState.put("broken", true);
            loopState.put("exitPropagate", exitState.name());
            // 级联停止全部其余仍在运行的循环子执行
            for (String siblingChildId : new ArrayList<>(runningMap.keySet())) {
                session.outboundActions.add(OutboundAction.advance(
                    FlowAdvanceEvent.childKill(StringUtil.newId(), session.tenantId(), siblingChildId, session.now)
                ));
            }
            if (exitState == State.Type.KILLED) {
                performTreeKill(session, new ArrayList<>(runningMap.keySet()));
            } else {
                triggerExitConvergence(session, loopRun, exitState, new ArrayList<>(runningMap.keySet()));
            }
            session.markChanged();
            return true;
        }

        boolean childInError = childState == State.Type.FAILED
            || childState == State.Type.KILLED
            || childState == State.Type.CANCELLED;
        if (childInError && Boolean.TRUE.equals(loopTask.getTransmitFailed())) {
            loopState.put("hasFailed", true);
        } else if (childState == State.Type.WARNING) {
            loopState.put("hasWarning", true);
        }

        // 求值 breakWhen 条件（CTL-16 / CMB-19）
        if (!Boolean.TRUE.equals(loopState.get("broken")) && loopTask.getBreakWhen() != null) {
            Map<String, Object> iterationVar = new LinkedHashMap<>();
            iterationVar.put("executionId", event.childExecutionId());
            iterationVar.put("state", childState.name());
            iterationVar.put("outputs", cleanOutputs);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("item", itemMeta);
            extra.put("iteration", iterationVar);
            Map<String, Object> ctx = session.buildExpressionContext(loopTask, loopRun, extra);
            try {
                Optional<String> rendered = evaluator.renderProperty(loopTask.getBreakWhen(), ctx, String.class);
                if (rendered.isPresent() && TruthUtils.isTruthy(rendered.get())) {
                    loopState.put("broken", true);
                }
            } catch (IllegalVariableEvaluationException e) {
                loopState.put("hasFailed", true);
                loopState.put("broken", true);
            }
        }

        session.markChanged();
        return true;
    }

    /**
     * 在单次 CAS 周期内持续折叠所有可推进的控制流步骤，直至到达终态或全部路径进入外部等待。
     *
     * @param session 当前工作会话
     */
    private void foldUntilQuiescent(EngineSession session) {
        for (int round = 0; round < MAX_FOLD_ITERATIONS; round++) {
            State.Type execState = session.executionState();
            if (isImmutableTerminal(execState) || execState == State.Type.FAILED || execState == State.Type.RETRIED) {
                return;
            }

            // 1. KILLING 收敛检查（INT-09 / INT-12 / P0-2 循环 Exit(KILLED) 穿透）
            if (execState == State.Type.KILLING) {
                if (!hasAnyInFlightNonContainer(session)) {
                    terminateRemainingContainers(session, State.Type.KILLED);
                    attachLoopExitOutputIfNeeded(session);
                    session.setExecutionState(State.Type.KILLED);
                    session.endDate = session.now;
                    session.terminalReached = true;
                    session.markChanged();
                }
                return;
            }

            // 2. 并行非终止 Exit 等待兄弟全部收敛检查（CMB-36）
            State.Type pendingExit = session.stateStore.pendingExitState();
            if (pendingExit != null) {
                if (!hasAnyInFlightNonContainer(session)) {
                    terminateRemainingContainers(session, pendingExit);
                    session.stateStore.setPendingExitState(null);
                    if (session.initialEnvelope.kind() == ExecutionKind.LOOP) {
                        session.stateStore.setLoopExitState(pendingExit);
                    }
                    finalizeExecutionTerminal(session, pendingExit);
                }
                return;
            }

            boolean progressed = advanceRootScope(session);

            // 检查是否在推进过程中触发了 KILLING / RETRIED / pendingExit / 终态
            State.Type afterState = session.executionState();
            if (afterState == State.Type.KILLING
                || afterState == State.Type.RETRIED
                || session.stateStore.pendingExitState() != null
                || isImmutableTerminal(afterState)
                || afterState == State.Type.FAILED) {
                if (afterState == State.Type.KILLING || session.stateStore.pendingExitState() != null) {
                    continue;
                }
                return;
            }

            // 同步外层 Execution 非终态（确保 PAUSED 优先级：并行一侧 PAUSED 另一侧 RETRYING 时外层保持 PAUSED）
            syncNonTerminalExecutionState(session);

            if (!progressed) {
                return;
            }
        }
    }

    /**
     * 推进根作用域（普通流程为顶层 {@code tasks}/{@code errors}/{@code finally}；
     * 循环子执行为对应 {@link Loop} 任务的 {@code tasks}/{@code errors}/{@code finally}）。
     *
     * @param session 当前工作会话
     * @return 本轮是否产生新的状态推进
     */
    private boolean advanceRootScope(EngineSession session) {
        List<Task> normalTasks;
        List<Task> errorTasks;
        List<Task> finallyTasks;
        boolean allowFailure = false;
        boolean allowWarning = false;

        if (session.initialEnvelope.kind() == ExecutionKind.LOOP && session.initialEnvelope.loopRun() != null) {
            Task loopDef = session.flow.findTaskByTaskIdOrNull(session.initialEnvelope.loopRun().taskId());
            if (!(loopDef instanceof Loop loop)) {
                finalizeExecutionTerminal(session, State.Type.FAILED);
                return true;
            }
            normalTasks = ListUtils.emptyOnNull(loop.getTasks());
            errorTasks = ListUtils.emptyOnNull(loop.getErrors());
            finallyTasks = ListUtils.emptyOnNull(loop.getFinally());
        } else {
            normalTasks = ListUtils.emptyOnNull(session.flow.getTasks());
            errorTasks = ListUtils.emptyOnNull(session.flow.getErrors());
            finallyTasks = ListUtils.emptyOnNull(session.flow.getFinally());
        }

        ScopeProgress progress = advanceSequentialScope(
            session,
            null,
            normalTasks,
            errorTasks,
            finallyTasks,
            allowFailure,
            allowWarning,
            null
        );

        if (progress.terminalState != null) {
            finalizeExecutionTerminal(session, progress.terminalState);
            return true;
        }
        return progress.progressed;
    }

    /**
     * 在指定作用域内按顺序阶段推进 {@code normalTasks} →（失败时 {@code errorTasks}）→ {@code finallyTasks}，
     * 并在全部阶段终结后计算作用域收敛终态。
     *
     * @param session 当前工作会话
     * @param parentRun 父容器运行记录；根作用域为 {@code null}
     * @param normalTasks 正常主步骤列表
     * @param errorTasks 异常处理块步骤列表
     * @param finallyTasks 必达收尾块步骤列表
     * @param allowFailure 作用域是否开启允许失败
     * @param allowWarning 作用域是否开启允许告警
     * @param forcedBaseState 可选预置基础终态（如 {@code Pause} 超时转 {@code WARNING}/{@code FAILED}）
     * @return 本轮推进进展与可选收敛终态
     */
    private ScopeProgress advanceSequentialScope(
        EngineSession session,
        @Nullable TaskRun parentRun,
        List<Task> normalTasks,
        List<Task> errorTasks,
        List<Task> finallyTasks,
        boolean allowFailure,
        boolean allowWarning,
        @Nullable State.Type forcedBaseState
    ) {
        String parentId = parentRun == null ? null : parentRun.getId();
        boolean progressed = false;

        // 1. 先推进该作用域下所有已存在但尚未终结的子容器
        progressed |= advanceOpenChildContainers(session, parentId);
        if (shouldAbortFolding(session)) {
            return ScopeProgress.progressed(true);
        }

        // 2. 分析 normal / errors / finally 三个阶段的运行记录
        List<TaskRun> normalRuns = findDirectChildRunsForTasks(session, parentId, normalTasks);
        List<TaskRun> errorRuns = findDirectChildRunsForTasks(session, parentId, errorTasks);
        List<TaskRun> finallyRuns = findDirectChildRunsForTasks(session, parentId, finallyTasks);

        // 2a. 若 finally 已启动，继续顺序推进 finally 直到终结
        if (!finallyRuns.isEmpty()) {
            boolean stepStarted = advanceSequentialTaskList(session, parentRun, finallyTasks, finallyRuns, null);
            progressed |= stepStarted;
            if (shouldAbortFolding(session)) {
                return ScopeProgress.progressed(true);
            }
            finallyRuns = findDirectChildRunsForTasks(session, parentId, finallyTasks);
            if (isTaskListCompleted(finallyTasks, finallyRuns)) {
                State.Type baseState = computeScopeTerminalState(
                    normalRuns,
                    errorRuns,
                    finallyRuns,
                    forcedBaseState,
                    allowFailure,
                    allowWarning
                );
                return ScopeProgress.terminated(baseState);
            }
            return ScopeProgress.progressed(progressed);
        }

        // 2b. 若 errors 已启动，继续顺序推进 errors，完成后切入 finally 或收敛
        if (!errorRuns.isEmpty()) {
            boolean stepStarted = advanceSequentialTaskList(session, parentRun, errorTasks, errorRuns, null);
            progressed |= stepStarted;
            if (shouldAbortFolding(session)) {
                return ScopeProgress.progressed(true);
            }
            errorRuns = findDirectChildRunsForTasks(session, parentId, errorTasks);
            if (isTaskListCompleted(errorTasks, errorRuns)) {
                if (!finallyTasks.isEmpty()) {
                    boolean startedFinally = advanceSequentialTaskList(session, parentRun, finallyTasks, List.of(), null);
                    return ScopeProgress.progressed(progressed || startedFinally);
                }
                State.Type baseState = computeScopeTerminalState(
                    normalRuns,
                    errorRuns,
                    List.of(),
                    forcedBaseState,
                    allowFailure,
                    allowWarning
                );
                return ScopeProgress.terminated(baseState);
            }
            return ScopeProgress.progressed(progressed);
        }

        // 2c. 处于 normal 阶段：检查是否存在已不可恢复失败
        boolean normalHasFailed = forcedBaseState == State.Type.FAILED || hasFailedTerminated(normalRuns);
        if (normalHasFailed) {
            // 若尚有正在运行或重试中的兄弟（例如正在收尾），等待其终结再进 errors
            if (hasAnyNonTerminated(normalRuns)) {
                return ScopeProgress.progressed(progressed);
            }
            if (!errorTasks.isEmpty()) {
                boolean startedErr = advanceSequentialTaskList(session, parentRun, errorTasks, List.of(), null);
                return ScopeProgress.progressed(progressed || startedErr);
            }
            if (!finallyTasks.isEmpty()) {
                boolean startedFin = advanceSequentialTaskList(session, parentRun, finallyTasks, List.of(), null);
                return ScopeProgress.progressed(progressed || startedFin);
            }
            State.Type baseState = computeScopeTerminalState(
                normalRuns,
                List.of(),
                List.of(),
                forcedBaseState,
                allowFailure,
                allowWarning
            );
            return ScopeProgress.terminated(baseState);
        }

        // 2d. 正常推进 normal 顺序列表
        if (!normalTasks.isEmpty()) {
            boolean startedNormal = advanceSequentialTaskList(session, parentRun, normalTasks, normalRuns, null);
            progressed |= startedNormal;
            if (shouldAbortFolding(session)) {
                return ScopeProgress.progressed(true);
            }
            normalRuns = findDirectChildRunsForTasks(session, parentId, normalTasks);
            // 可能刚内联执行就失败了
            if (hasFailedTerminated(normalRuns)) {
                return ScopeProgress.progressed(true);
            }
            if (!isTaskListCompleted(normalTasks, normalRuns)) {
                return ScopeProgress.progressed(progressed);
            }
        }

        // 2e. normal 全部非失败终结：若有 finally 则启动 finally，否则直接收敛
        if (!finallyTasks.isEmpty()) {
            boolean startedFin = advanceSequentialTaskList(session, parentRun, finallyTasks, List.of(), null);
            return ScopeProgress.progressed(progressed || startedFin);
        }

        State.Type terminal = computeScopeTerminalState(
            normalRuns,
            List.of(),
            List.of(),
            forcedBaseState,
            allowFailure,
            allowWarning
        );
        return ScopeProgress.terminated(terminal);
    }

    /**
     * 顺序推进给定任务列表中的下一个尚未启动的步骤（受 {@code manualPaused} 阻断）。
     *
     * @param session 当前工作会话
     * @param parentRun 父容器运行记录；根级为 {@code null}
     * @param tasks 待顺序执行的任务定义列表
     * @param existingRuns 该列表已产生的运行记录
     * @param iteration 可选轮次编号（{@code LoopUntil} 使用）
     * @return 是否新启动或跳过了至少一个步骤
     */
    private boolean advanceSequentialTaskList(
        EngineSession session,
        @Nullable TaskRun parentRun,
        List<Task> tasks,
        List<TaskRun> existingRuns,
        @Nullable Integer iteration
    ) {
        if (tasks.isEmpty() || session.stateStore.isManualPaused()) {
            return false;
        }
        if (hasAnyNonTerminated(existingRuns)) {
            return false;
        }
        if (hasFailedTerminated(existingRuns)) {
            return false;
        }
        Set<String> startedTaskIds = new HashSet<>();
        for (TaskRun run : existingRuns) {
            if (iteration == null || Objects.equals(iteration, run.getIteration())) {
                startedTaskIds.add(run.getTaskId());
            }
        }
        for (Task task : tasks) {
            if (!startedTaskIds.contains(task.getId())) {
                startTask(session, task, parentRun, iteration, false);
                return true;
            }
        }
        return false;
    }

    /**
     * 推进指定父容器下所有尚未终结的直接子容器。
     *
     * @param session 当前工作会话
     * @param parentId 父容器运行记录标识；根级为 {@code null}
     * @return 是否有任意子容器产生状态推进
     */
    private boolean advanceOpenChildContainers(EngineSession session, @Nullable String parentId) {
        boolean progressed = false;
        List<TaskRun> snapshot = new ArrayList<>(session.taskRuns);
        for (TaskRun run : snapshot) {
            if (!Objects.equals(parentId, run.getParentTaskRunId())) {
                continue;
            }
            TaskRun latest = session.findTaskRun(run.getId());
            if (latest == null || latest.getState().isTerminated()) {
                continue;
            }
            Task task = session.flow.findTaskByTaskIdOrNull(latest.getTaskId());
            if (task == null || !isContainerTask(task)) {
                continue;
            }
            if (advanceContainer(session, task, latest)) {
                progressed = true;
            }
            if (shouldAbortFolding(session)) {
                return true;
            }
        }
        return progressed;
    }

    /**
     * 按具体容器类型分派推进单个非终结容器节点。
     *
     * @param session 当前工作会话
     * @param task 容器任务定义
     * @param containerRun 容器运行记录
     * @return 是否产生状态推进或收敛
     */
    private boolean advanceContainer(EngineSession session, Task task, TaskRun containerRun) {
        if (task instanceof AllowFailure allowFailure) {
            return advanceAllowFailureContainer(session, allowFailure, containerRun);
        }
        if (task instanceof WorkingDirectory workingDirectory) {
            return advanceSequentialContainer(
                session,
                workingDirectory,
                containerRun,
                ListUtils.emptyOnNull(workingDirectory.getTasks()),
                ListUtils.emptyOnNull(workingDirectory.getErrors()),
                ListUtils.emptyOnNull(workingDirectory.getFinally())
            );
        }
        if (task instanceof Sequential sequential) {
            return advanceSequentialContainer(
                session,
                sequential,
                containerRun,
                ListUtils.emptyOnNull(sequential.getTasks()),
                ListUtils.emptyOnNull(sequential.getErrors()),
                ListUtils.emptyOnNull(sequential.getFinally())
            );
        }
        if (task instanceof If ifTask) {
            return advanceIfContainer(session, ifTask, containerRun);
        }
        if (task instanceof Switch switchTask) {
            return advanceSwitchContainer(session, switchTask, containerRun);
        }
        if (task instanceof Parallel parallel) {
            return advanceParallelContainer(session, parallel, containerRun);
        }
        if (task instanceof Dag dag) {
            return advanceDagContainer(session, dag, containerRun);
        }
        if (task instanceof Loop loop) {
            return advanceLoopContainer(session, loop, containerRun);
        }
        if (task instanceof LoopUntil loopUntil) {
            return advanceLoopUntilContainer(session, loopUntil, containerRun);
        }
        if (task instanceof Pause pause) {
            return advancePauseContainer(session, pause, containerRun);
        }
        return false;
    }

    /**
     * 推进 {@link Sequential} / {@link WorkingDirectory} 顺序容器。
     *
     * @param session 当前工作会话
     * @param task 容器定义
     * @param containerRun 容器运行记录
     * @param normalTasks 正常子任务列表
     * @param errorTasks 异常块任务列表
     * @param finallyTasks 收尾块任务列表
     * @return 是否产生推进
     */
    private boolean advanceSequentialContainer(
        EngineSession session,
        Task task,
        TaskRun containerRun,
        List<Task> normalTasks,
        List<Task> errorTasks,
        List<Task> finallyTasks
    ) {
        ScopeProgress progress = advanceSequentialScope(
            session,
            containerRun,
            normalTasks,
            errorTasks,
            finallyTasks,
            task.isAllowFailure(),
            task.isAllowWarning(),
            null
        );
        if (progress.terminalState != null) {
            session.replaceTaskRun(updateTaskRunState(containerRun, progress.terminalState, session.now));
            session.markChanged();
            return true;
        }
        return progress.progressed;
    }

    /**
     * 推进 {@link AllowFailure} 容器：任一子步骤失败后跳过剩余兄弟，将容器自身降级为 {@code WARNING}
     * （同时开启 {@code allowWarning} 时为 {@code SUCCESS}），不阻断外层后续步骤（{@code CMB-32}/{@code CMB-33}）。
     *
     * @param session 当前工作会话
     * @param allowFailure 容器定义
     * @param containerRun 容器运行记录
     * @return 是否产生推进
     */
    private boolean advanceAllowFailureContainer(
        EngineSession session,
        AllowFailure allowFailure,
        TaskRun containerRun
    ) {
        ScopeProgress progress = advanceSequentialScope(
            session,
            containerRun,
            ListUtils.emptyOnNull(allowFailure.getTasks()),
            ListUtils.emptyOnNull(allowFailure.getErrors()),
            ListUtils.emptyOnNull(allowFailure.getFinally()),
            true,
            allowFailure.isAllowWarning(),
            null
        );
        if (progress.terminalState != null) {
            State.Type finalState = progress.terminalState;
            if (finalState == State.Type.FAILED) {
                finalState = allowFailure.isAllowWarning() ? State.Type.SUCCESS : State.Type.WARNING;
            }
            session.replaceTaskRun(updateTaskRunState(containerRun, finalState, session.now));
            session.markChanged();
            return true;
        }
        return progress.progressed;
    }

    /**
     * 推进 {@link If} 二分支条件容器：仅求值一次条件并固化 {@code evaluationResult} 输出；
     * 条件为假且未配置 {@code else} 时直接收敛 {@code SUCCESS}（{@code CTL-02}~{@code CTL-04}）。
     *
     * @param session 当前工作会话
     * @param ifTask 条件容器定义
     * @param containerRun 容器运行记录
     * @return 是否产生推进
     */
    private boolean advanceIfContainer(EngineSession session, If ifTask, TaskRun containerRun) {
        Map<String, Object> state = session.stateStore.taskState(containerRun.getId());
        Boolean evalResult = state.containsKey("evaluationResult") ? Boolean.TRUE.equals(state.get("evaluationResult")) : null;
        if (evalResult == null) {
            Map<String, Object> ctx = session.buildExpressionContext(ifTask, containerRun, null);
            try {
                evalResult = evaluator.evaluateTruthy(ifTask.getCondition(), ctx);
                state.put("evaluationResult", evalResult);
                session.putInlineOutput(ifTask.getId(), Map.of("evaluationResult", evalResult));
                session.markChanged();
            } catch (IllegalVariableEvaluationException e) {
                return failContainerDirectly(session, ifTask, containerRun, e.getMessage());
            }
        }
        List<Task> branch = evalResult ? ListUtils.emptyOnNull(ifTask.getThen()) : ListUtils.emptyOnNull(ifTask.get_else());
        return advanceSequentialContainer(
            session,
            ifTask,
            containerRun,
            branch,
            ListUtils.emptyOnNull(ifTask.getErrors()),
            ListUtils.emptyOnNull(ifTask.getFinally())
        );
    }

    /**
     * 推进 {@link Switch} 多路分支容器：仅求值一次分支值并固化 {@code value}/{@code defaults} 输出；
     * 无匹配键且无 {@code defaults} 时直接收敛 {@code SUCCESS}（{@code CTL-05}~{@code CTL-07}）。
     *
     * @param session 当前工作会话
     * @param switchTask 多路分支定义
     * @param containerRun 容器运行记录
     * @return 是否产生推进
     */
    private boolean advanceSwitchContainer(EngineSession session, Switch switchTask, TaskRun containerRun) {
        Map<String, Object> state = session.stateStore.taskState(containerRun.getId());
        String matchedValue = state.containsKey("value") ? String.valueOf(state.get("value")) : null;
        if (matchedValue == null) {
            Map<String, Object> ctx = session.buildExpressionContext(switchTask, containerRun, null);
            try {
                matchedValue = evaluator.renderProperty(switchTask.getValue(), ctx, String.class).orElse("");
                Map<String, List<Task>> cases = MapUtils.emptyOnNull(switchTask.getCases());
                boolean isDefault = !cases.containsKey(matchedValue);
                state.put("value", matchedValue);
                state.put("defaults", isDefault);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("value", matchedValue);
                out.put("defaults", isDefault);
                session.putInlineOutput(switchTask.getId(), out);
                session.markChanged();
            } catch (IllegalVariableEvaluationException e) {
                return failContainerDirectly(session, switchTask, containerRun, e.getMessage());
            }
        }
        Map<String, List<Task>> cases = MapUtils.emptyOnNull(switchTask.getCases());
        List<Task> branch = cases.containsKey(matchedValue)
            ? ListUtils.emptyOnNull(cases.get(matchedValue))
            : ListUtils.emptyOnNull(switchTask.getDefaults());
        return advanceSequentialContainer(
            session,
            switchTask,
            containerRun,
            branch,
            ListUtils.emptyOnNull(switchTask.getErrors()),
            ListUtils.emptyOnNull(switchTask.getFinally())
        );
    }

    /**
     * 推进 {@link Parallel} 并行容器，完整落实并发度上限（{@code CTL-08}/{@code CTL-09}/{@code CMB-12}）
     * 与子失败策略（默认 {@code CONTINUE} 等待全部运行与暂停兄弟，显式 {@code CANCEL}/{@code FAIL} 立即中断兄弟并等待回报，
     * 随后按序执行 {@code errors} → {@code finally}，{@code CMB-04}~{@code CMB-07}）。
     *
     * @param session 当前工作会话
     * @param parallel 并行容器定义
     * @param containerRun 容器运行记录
     * @return 是否产生推进
     */
    private boolean advanceParallelContainer(EngineSession session, Parallel parallel, TaskRun containerRun) {
        List<Task> branchTasks = ListUtils.emptyOnNull(parallel.getTasks());
        List<Task> errorTasks = ListUtils.emptyOnNull(parallel.getErrors());
        List<Task> finallyTasks = ListUtils.emptyOnNull(parallel.getFinally());

        Map<String, Object> ctx = session.buildExpressionContext(parallel, containerRun, null);
        int concurrencyLimit;
        OnChildFailureInterface.OnChildFailure onChildFailure;
        try {
            concurrencyLimit = evaluator.renderProperty(parallel.getConcurrent(), ctx, Integer.class).orElse(0);
            onChildFailure = evaluator.renderProperty(
                parallel.getOnChildFailure(),
                ctx,
                OnChildFailureInterface.OnChildFailure.class
            ).orElse(OnChildFailureInterface.OnChildFailure.CONTINUE);
        } catch (IllegalVariableEvaluationException e) {
            return failContainerDirectly(session, parallel, containerRun, e.getMessage());
        }

        return advanceConcurrentContainer(
            session,
            parallel,
            containerRun,
            branchTasks,
            null,
            errorTasks,
            finallyTasks,
            concurrencyLimit,
            onChildFailure
        );
    }

    /**
     * 推进 {@link Dag} 依赖图容器，完整落实前置依赖拓扑解锁、并发度限制（{@code CTL-10}/{@code CTL-11}）
     * 与子失败策略（默认 {@code CONTINUE} 仅阻断依赖失败节点的下游并放行无阻碍兄弟，显式 {@code CANCEL}/{@code FAIL}
     * 立即中断全部未终结兄弟并等待收敛后再执行 {@code errors} → {@code finally}，{@code CMB-23}~{@code CMB-26}）。
     *
     * @param session 当前工作会话
     * @param dag 依赖图容器定义
     * @param containerRun 容器运行记录
     * @return 是否产生推进
     */
    private boolean advanceDagContainer(EngineSession session, Dag dag, TaskRun containerRun) {
        List<Dag.DagTask> dagTasks = ListUtils.emptyOnNull(dag.getTasks());
        List<Task> branchTasks = new ArrayList<>(dagTasks.size());
        Map<String, List<String>> dependsOnMap = new LinkedHashMap<>();
        for (Dag.DagTask dagTask : dagTasks) {
            branchTasks.add(dagTask.getTask());
            dependsOnMap.put(dagTask.getTask().getId(), ListUtils.emptyOnNull(dagTask.getDependsOn()));
        }

        Map<String, Object> ctx = session.buildExpressionContext(dag, containerRun, null);
        int concurrencyLimit;
        OnChildFailureInterface.OnChildFailure onChildFailure;
        try {
            concurrencyLimit = evaluator.renderProperty(dag.getConcurrent(), ctx, Integer.class).orElse(0);
            onChildFailure = evaluator.renderProperty(
                dag.getOnChildFailure(),
                ctx,
                OnChildFailureInterface.OnChildFailure.class
            ).orElse(OnChildFailureInterface.OnChildFailure.CONTINUE);
        } catch (IllegalVariableEvaluationException e) {
            return failContainerDirectly(session, dag, containerRun, e.getMessage());
        }

        return advanceConcurrentContainer(
            session,
            dag,
            containerRun,
            branchTasks,
            dependsOnMap,
            ListUtils.emptyOnNull(dag.getErrors()),
            ListUtils.emptyOnNull(dag.getFinally()),
            concurrencyLimit,
            onChildFailure
        );
    }

    /**
     * {@link Parallel} 与 {@link Dag} 共用的并发容器调度与失败收敛核心实现。
     *
     * @param session 当前工作会话
     * @param containerTask 容器定义
     * @param containerRun 容器运行记录
     * @param branchTasks 子分支任务列表
     * @param dagDependsOn DAG 前置依赖映射；{@link Parallel} 传 {@code null}
     * @param errorTasks 容器异常处理块
     * @param finallyTasks 容器必达收尾块
     * @param concurrencyLimit 并发度上限（0 表示不限）
     * @param onChildFailure 子步骤失败策略（默认 {@code CONTINUE}）
     * @return 是否产生状态推进
     */
    private boolean advanceConcurrentContainer(
        EngineSession session,
        Task containerTask,
        TaskRun containerRun,
        List<Task> branchTasks,
        @Nullable Map<String, List<String>> dagDependsOn,
        List<Task> errorTasks,
        List<Task> finallyTasks,
        int concurrencyLimit,
        OnChildFailureInterface.OnChildFailure onChildFailure
    ) {
        String containerId = containerRun.getId();
        boolean progressed = advanceOpenChildContainers(session, containerId);
        if (shouldAbortFolding(session)) {
            return true;
        }

        List<TaskRun> branchRuns = findDirectChildRunsForTasks(session, containerId, branchTasks);
        List<TaskRun> errorRuns = findDirectChildRunsForTasks(session, containerId, errorTasks);
        List<TaskRun> finallyRuns = findDirectChildRunsForTasks(session, containerId, finallyTasks);

        // 1. 已进入 finally 阶段
        if (!finallyRuns.isEmpty()) {
            progressed |= advanceSequentialTaskList(session, containerRun, finallyTasks, finallyRuns, null);
            if (shouldAbortFolding(session)) {
                return true;
            }
            finallyRuns = findDirectChildRunsForTasks(session, containerId, finallyTasks);
            if (isTaskListCompleted(finallyTasks, finallyRuns)) {
                State.Type terminal = computeScopeTerminalState(
                    branchRuns,
                    errorRuns,
                    finallyRuns,
                    null,
                    containerTask.isAllowFailure(),
                    containerTask.isAllowWarning()
                );
                session.replaceTaskRun(updateTaskRunState(containerRun, terminal, session.now));
                session.markChanged();
                return true;
            }
            return progressed;
        }

        // 2. 已进入 errors 阶段
        if (!errorRuns.isEmpty()) {
            progressed |= advanceSequentialTaskList(session, containerRun, errorTasks, errorRuns, null);
            if (shouldAbortFolding(session)) {
                return true;
            }
            errorRuns = findDirectChildRunsForTasks(session, containerId, errorTasks);
            if (isTaskListCompleted(errorTasks, errorRuns)) {
                if (!finallyTasks.isEmpty()) {
                    progressed |= advanceSequentialTaskList(session, containerRun, finallyTasks, List.of(), null);
                    return progressed;
                }
                State.Type terminal = computeScopeTerminalState(
                    branchRuns,
                    errorRuns,
                    List.of(),
                    null,
                    containerTask.isAllowFailure(),
                    containerTask.isAllowWarning()
                );
                session.replaceTaskRun(updateTaskRunState(containerRun, terminal, session.now));
                session.markChanged();
                return true;
            }
            return progressed;
        }

        // 3. 检测分支是否已发生不可恢复失败
        boolean branchFailed = hasFailedTerminated(branchRuns);
        State.Type interruptTarget = session.stateStore.containerInterruptTarget(containerId);

        if (branchFailed && onChildFailure != OnChildFailureInterface.OnChildFailure.CONTINUE && interruptTarget == null) {
            // 显式 CANCEL 或 FAIL：立即中断全部未终结兄弟（CMB-06/07/26）
            State.Type targetState = onChildFailure.toTaskRunState();
            session.stateStore.setContainerInterruptTarget(containerId, targetState);
            interruptTarget = targetState;
            interruptContainerSiblings(session, containerRun, targetState);
            session.markChanged();
            progressed = true;
            branchRuns = findDirectChildRunsForTasks(session, containerId, branchTasks);
        }

        // 若处于显式中断模式：绝不再启动新分支，等待全部被中断兄弟回报终态后再执行 errors/finally
        if (interruptTarget != null) {
            if (hasAnyNonTerminatedDescendant(session, containerId)) {
                return progressed;
            }
            // 所有兄弟均已终结，清除中断标记并进入 errors -> finally -> 收敛
            session.stateStore.setContainerInterruptTarget(containerId, null);
            return finishConcurrentBranchesToHandlersOrTerminal(
                session,
                containerTask,
                containerRun,
                branchRuns,
                errorTasks,
                finallyTasks,
                true
            );
        }

        // 4. 正常模式或默认 CONTINUE 模式：调度所有无阻碍的就绪分支
        if (!session.stateStore.isManualPaused()) {
            Map<String, TaskRun> runByTaskId = new LinkedHashMap<>();
            int inFlightCount = 0;
            for (TaskRun run : branchRuns) {
                runByTaskId.put(run.getTaskId(), run);
                if (!run.getState().isTerminated()) {
                    inFlightCount++;
                }
            }

            Set<String> blockedDagTaskIds = dagDependsOn != null
                ? computeBlockedDagTasks(dagDependsOn, runByTaskId)
                : Collections.emptySet();

            for (Task candidate : branchTasks) {
                if (runByTaskId.containsKey(candidate.getId())) {
                    continue;
                }
                if (blockedDagTaskIds.contains(candidate.getId())) {
                    continue;
                }
                if (dagDependsOn != null && !areDagDependenciesSucceeded(dagDependsOn.get(candidate.getId()), runByTaskId)) {
                    continue;
                }
                if (concurrencyLimit > 0 && inFlightCount >= concurrencyLimit) {
                    break;
                }
                startTask(session, candidate, containerRun, null, false);
                progressed = true;
                if (shouldAbortFolding(session)) {
                    return true;
                }
                // 重新计算最新在途数（内联任务可能当场就终结了）
                TaskRun newlyCreated = findLatestDirectChildRunByTaskId(session, containerId, candidate.getId());
                if (newlyCreated != null) {
                    runByTaskId.put(candidate.getId(), newlyCreated);
                    if (!newlyCreated.getState().isTerminated()) {
                        inFlightCount++;
                    }
                    // 若刚内联失败且为显式 CANCEL/FAIL，立即退出本轮交给下一轮折叠中断兄弟
                    if (newlyCreated.getState().isFailed() && onChildFailure != OnChildFailureInterface.OnChildFailure.CONTINUE) {
                        return true;
                    }
                }
            }
        }

        // 5. 判断是否全部无阻碍分支都已终结
        branchRuns = findDirectChildRunsForTasks(session, containerId, branchTasks);
        if (hasAnyNonTerminated(branchRuns)) {
            return progressed;
        }

        Map<String, TaskRun> finalRunByTaskId = new LinkedHashMap<>();
        for (TaskRun run : branchRuns) {
            finalRunByTaskId.put(run.getTaskId(), run);
        }
        Set<String> blockedDagTaskIds = dagDependsOn != null
            ? computeBlockedDagTasks(dagDependsOn, finalRunByTaskId)
            : Collections.emptySet();
        boolean allUnblockedStarted = true;
        for (Task candidate : branchTasks) {
            if (!finalRunByTaskId.containsKey(candidate.getId()) && !blockedDagTaskIds.contains(candidate.getId())) {
                allUnblockedStarted = false;
                break;
            }
        }
        if (!allUnblockedStarted) {
            return progressed;
        }

        return finishConcurrentBranchesToHandlersOrTerminal(
            session,
            containerTask,
            containerRun,
            branchRuns,
            errorTasks,
            finallyTasks,
            hasFailedTerminated(branchRuns)
        );
    }

    /**
     * 并行或 DAG 所有无阻碍兄弟终结后，按失败状态路由至 {@code errors} → {@code finally} 或直接收敛容器终态。
     *
     * @param session 当前工作会话
     * @param containerTask 容器任务定义
     * @param containerRun 容器运行记录
     * @param branchRuns 分支运行记录列表
     * @param errorTasks 容器异常处理块
     * @param finallyTasks 容器必达收尾块
     * @param failed 分支是否已存在失败
     * @return 是否产生状态变更
     */
    private boolean finishConcurrentBranchesToHandlersOrTerminal(
        EngineSession session,
        Task containerTask,
        TaskRun containerRun,
        List<TaskRun> branchRuns,
        List<Task> errorTasks,
        List<Task> finallyTasks,
        boolean failed
    ) {
        if (failed && !errorTasks.isEmpty()) {
            advanceSequentialTaskList(session, containerRun, errorTasks, List.of(), null);
            return true;
        }
        if (!finallyTasks.isEmpty()) {
            advanceSequentialTaskList(session, containerRun, finallyTasks, List.of(), null);
            return true;
        }
        State.Type terminal = computeScopeTerminalState(
            branchRuns,
            List.of(),
            List.of(),
            failed ? State.Type.FAILED : null,
            containerTask.isAllowFailure(),
            containerTask.isAllowWarning()
        );
        session.replaceTaskRun(updateTaskRunState(containerRun, terminal, session.now));
        session.markChanged();
        return true;
    }

    /**
     * 推进 {@link Loop} 集合循环容器：严格保留重复元素不隐式去重、护栏单 Loop 最大 500 轮、
     * 支持 3 层嵌套 {@link LoopRunMeta} 祖先栈压栈、按 {@code concurrencyLimit} 补位派发子执行，
     * 并在全部已派发轮次收敛后汇总输出、按 {@code transmitFailed} 与 {@code errors}/{@code finally} 收敛。
     *
     * @param session 当前工作会话
     * @param loop 集合循环定义
     * @param containerRun 循环运行记录
     * @return 是否产生状态推进
     */
    @SuppressWarnings("unchecked")
    private boolean advanceLoopContainer(EngineSession session, Loop loop, TaskRun containerRun) {
        String runId = containerRun.getId();
        List<Task> errorTasks = ListUtils.emptyOnNull(loop.getErrors());
        List<Task> finallyTasks = ListUtils.emptyOnNull(loop.getFinally());
        List<TaskRun> errorRuns = findDirectChildRunsForTasks(session, runId, errorTasks);
        List<TaskRun> finallyRuns = findDirectChildRunsForTasks(session, runId, finallyTasks);

        // 若已进入 errors 或 finally 兜底阶段，交由顺序阶段推进收敛
        if (!errorRuns.isEmpty() || !finallyRuns.isEmpty()) {
            boolean failed = Boolean.TRUE.equals(session.stateStore.findTaskState(runId).get("hasFailed"));
            ScopeProgress progress = advanceSequentialScope(
                session,
                containerRun,
                List.of(),
                errorTasks,
                finallyTasks,
                loop.isAllowFailure(),
                loop.isAllowWarning(),
                failed ? State.Type.FAILED : State.Type.SUCCESS
            );
            if (progress.terminalState != null) {
                session.replaceTaskRun(updateTaskRunState(containerRun, progress.terminalState, session.now));
                session.markChanged();
                return true;
            }
            return progress.progressed;
        }

        Map<String, Object> loopState = session.stateStore.taskState(runId);
        if (!Boolean.TRUE.equals(loopState.get("initialized"))) {
            // 解析集合元素（严格保留重复元素！）
            List<Map<String, Object>> resolvedItems;
            try {
                resolvedItems = resolveLoopItemsPreservingDuplicates(session, loop, containerRun);
            } catch (IllegalVariableEvaluationException e) {
                return failContainerDirectly(session, loop, containerRun, e.getMessage());
            }
            if (resolvedItems.size() > MAX_LOOP_ITERATIONS) {
                return failContainerDirectly(
                    session,
                    loop,
                    containerRun,
                    "Loop '" + loop.getId() + "' exceeded max iterations limit (" + MAX_LOOP_ITERATIONS + "): " + resolvedItems.size()
                );
            }
            loopState.put("initialized", true);
            loopState.put("items", resolvedItems);
            loopState.put("nextIndex", 0);
            loopState.put("running", new LinkedHashMap<String, Object>());
            loopState.put("terminatedCounts", new LinkedHashMap<String, Object>());
            loopState.put("outputsByIndex", new LinkedHashMap<String, Object>());
            loopState.put("broken", false);
            loopState.put("hasFailed", false);
            loopState.put("hasWarning", false);
            session.markChanged();

            if (resolvedItems.isEmpty()) {
                // 空集合：0 次迭代，直接收敛 SUCCESS（CTL-13）
                Map<String, Object> emptySummary = new LinkedHashMap<>();
                emptySummary.put(Loop.ITERATION_COUNT_OUTPUT, 0);
                emptySummary.put(Loop.RUNNING_ITERATIONS_OUTPUT, 0);
                emptySummary.put(Loop.TERMINATED_ITERATIONS_OUTPUT, Collections.emptyMap());
                emptySummary.put(Loop.OUTPUTS_OUTPUT, List.of());
                session.putInlineOutput(loop.getId(), emptySummary);
                if (!finallyTasks.isEmpty()) {
                    advanceSequentialTaskList(session, containerRun, finallyTasks, List.of(), null);
                    return true;
                }
                session.replaceTaskRun(updateTaskRunState(containerRun, State.Type.SUCCESS, session.now));
                session.markChanged();
                return true;
            }
        }

        List<Map<String, Object>> items = getListOfMaps(loopState, "items");
        int total = items.size();
        int nextIndex = asInt(loopState.get("nextIndex"), 0);
        boolean broken = Boolean.TRUE.equals(loopState.get("broken"));
        Map<String, Object> runningMap = getOrCreateMap(loopState, "running");

        int limit = loop.getConcurrencyLimit() == null || loop.getConcurrencyLimit() <= 0
            ? total
            : loop.getConcurrencyLimit();

        // 在未中断、未跳出、未主动暂停时按并发度补位派生循环子执行
        boolean spawned = false;
        if (!broken && !session.stateStore.isManualPaused() && session.executionState() != State.Type.KILLING) {
            while (nextIndex < total && runningMap.size() < limit) {
                Map<String, Object> item = items.get(nextIndex);
                String childExecId = StringUtil.newId();
                String itemKey = item.get("key") == null ? null : String.valueOf(item.get("key"));
                String itemVal = item.get("value") == null ? null : String.valueOf(item.get("value"));
                LoopRunMeta childLoopMeta = buildChildLoopRunMeta(
                    session,
                    loop.getId(),
                    runId,
                    nextIndex,
                    itemKey,
                    itemVal
                );
                String originalId = session.execution.getOriginalId() != null && !session.execution.getOriginalId().isBlank()
                    ? session.execution.getOriginalId()
                    : session.executionId();
                ChildExecutionSpec spec = ChildExecutionSpec.from(
                    session.tenantId(),
                    childExecId,
                    session.flow.getId(),
                    session.flow.getRevision(),
                    ExecutionKind.LOOP,
                    session.executionId(),
                    originalId,
                    runId,
                    childLoopMeta,
                    session.execution.getInputs(),
                    EngineStateStore.userVariables(session.execution),
                    session.execution.getLabels(),
                    session.stateStore.actorId(),
                    null,
                    session.executionDepth(),
                    1,
                    true
                );
                session.childExecutions.add(spec);
                runningMap.put(childExecId, nextIndex);
                nextIndex++;
                spawned = true;
            }
            if (spawned) {
                loopState.put("nextIndex", nextIndex);
                session.markChanged();
            }
        }

        // 若所有已派发轮次都已终结且无待派发轮次，则汇总并收敛
        if (runningMap.isEmpty() && (broken || nextIndex >= total)) {
            Map<String, Object> terminatedCounts = getOrCreateMap(loopState, "terminatedCounts");
            Map<String, Object> outputsByIdx = getOrCreateMap(loopState, "outputsByIndex");
            List<Object> orderedOutputs = new ArrayList<>();
            for (int i = 0; i < nextIndex; i++) {
                Object entry = outputsByIdx.get(String.valueOf(i));
                if (entry != null) {
                    orderedOutputs.add(entry);
                }
            }
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put(Loop.ITERATION_COUNT_OUTPUT, nextIndex);
            summary.put(Loop.RUNNING_ITERATIONS_OUTPUT, 0);
            summary.put(Loop.TERMINATED_ITERATIONS_OUTPUT, new LinkedHashMap<>(terminatedCounts));
            summary.put(Loop.OUTPUTS_OUTPUT, orderedOutputs);
            session.putInlineOutput(loop.getId(), summary);

            boolean hasFailed = Boolean.TRUE.equals(loopState.get("hasFailed"));
            boolean hasWarning = Boolean.TRUE.equals(loopState.get("hasWarning"));
            if (hasFailed) {
                if (!errorTasks.isEmpty()) {
                    advanceSequentialTaskList(session, containerRun, errorTasks, List.of(), null);
                    return true;
                }
                if (!finallyTasks.isEmpty()) {
                    advanceSequentialTaskList(session, containerRun, finallyTasks, List.of(), null);
                    return true;
                }
                State.Type terminal = loop.isAllowFailure()
                    ? (loop.isAllowWarning() ? State.Type.SUCCESS : State.Type.WARNING)
                    : State.Type.FAILED;
                session.replaceTaskRun(updateTaskRunState(containerRun, terminal, session.now));
                session.markChanged();
                return true;
            }
            if (!finallyTasks.isEmpty()) {
                advanceSequentialTaskList(session, containerRun, finallyTasks, List.of(), null);
                return true;
            }
            State.Type terminal = hasWarning && !loop.isAllowWarning() ? State.Type.WARNING : State.Type.SUCCESS;
            session.replaceTaskRun(updateTaskRunState(containerRun, terminal, session.now));
            session.markChanged();
            return true;
        }

        return spawned;
    }

    /**
     * 推进 {@link LoopUntil} 条件轮询循环：每轮执行全部子步骤后**优先求值退出条件**
     * （最后一轮退出条件求值为真优先于超限失败，{@code CTL-20}）；若超限且开启 {@code failOnMaxReached}
     * 则触发容器自身 {@code errors} → {@code finally} 并收敛 {@code FAILED}（{@code CTL-19}~{@code CTL-21}/{@code CMB-21}/{@code CMB-22}）。
     *
     * @param session 当前工作会话
     * @param loopUntil 条件轮询定义
     * @param containerRun 容器运行记录
     * @return 是否产生推进
     */
    private boolean advanceLoopUntilContainer(EngineSession session, LoopUntil loopUntil, TaskRun containerRun) {
        String runId = containerRun.getId();
        List<Task> bodyTasks = ListUtils.emptyOnNull(loopUntil.getTasks());
        List<Task> errorTasks = ListUtils.emptyOnNull(loopUntil.getErrors());
        List<Task> finallyTasks = ListUtils.emptyOnNull(loopUntil.getFinally());

        boolean progressed = advanceOpenChildContainers(session, runId);
        if (shouldAbortFolding(session)) {
            return true;
        }

        Map<String, Object> loopState = session.stateStore.taskState(runId);
        if (!loopState.containsKey("iteration")) {
            loopState.put("iteration", 1);
            loopState.put("startedAt", session.now);
            loopState.put("waitingInterval", false);
            session.putInlineOutput(loopUntil.getId(), Map.of("iterationCount", 1));
            session.markChanged();
        }

        // 若已进入 errors 或 finally 兜底阶段
        List<TaskRun> errorRuns = findDirectChildRunsForTasks(session, runId, errorTasks);
        List<TaskRun> finallyRuns = findDirectChildRunsForTasks(session, runId, finallyTasks);
        if (!errorRuns.isEmpty() || !finallyRuns.isEmpty()) {
            boolean failed = Boolean.TRUE.equals(loopState.get("failed"));
            ScopeProgress progress = advanceSequentialScope(
                session,
                containerRun,
                List.of(),
                errorTasks,
                finallyTasks,
                loopUntil.isAllowFailure(),
                loopUntil.isAllowWarning(),
                failed ? State.Type.FAILED : State.Type.SUCCESS
            );
            if (progress.terminalState != null) {
                session.replaceTaskRun(updateTaskRunState(containerRun, progress.terminalState, session.now));
                session.markChanged();
                return true;
            }
            return progressed || progress.progressed;
        }

        // 正在等待轮询间隔定时器
        if (Boolean.TRUE.equals(loopState.get("waitingInterval"))) {
            return progressed;
        }

        int currentIter = asInt(loopState.get("iteration"), 1);
        session.putInlineOutput(loopUntil.getId(), Map.of("iterationCount", currentIter));

        List<TaskRun> iterRuns = findDirectChildRunsForTasksAndIteration(session, runId, bodyTasks, currentIter);
        if (hasFailedTerminated(iterRuns)) {
            // 轮内出现不可容忍失败：立即中止轮询并进入 errors/finally（CMB-21）
            loopState.put("failed", true);
            return finishLoopUntilToHandlersOrTerminal(session, loopUntil, containerRun, errorTasks, finallyTasks, true);
        }

        if (!isTaskListCompleted(bodyTasks, iterRuns)) {
            boolean started = advanceSequentialTaskList(session, containerRun, bodyTasks, iterRuns, currentIter);
            return progressed || started;
        }

        // 本轮全部子步骤完成：1) 首先求值退出条件（退出优先于超限失败，CTL-20！）
        Map<String, Object> ctx = session.buildExpressionContext(loopUntil, containerRun, null);
        boolean conditionMet;
        try {
            String renderedCond = evaluator.renderProperty(loopUntil.getCondition(), ctx, String.class).orElse("");
            conditionMet = TruthUtils.isTruthy(renderedCond);
        } catch (IllegalVariableEvaluationException e) {
            loopState.put("failed", true);
            return finishLoopUntilToHandlersOrTerminal(session, loopUntil, containerRun, errorTasks, finallyTasks, true);
        }

        if (conditionMet) {
            loopState.put("failed", false);
            return finishLoopUntilToHandlersOrTerminal(session, loopUntil, containerRun, errorTasks, finallyTasks, false);
        }

        // 2) 退出条件为假，再检查 maxIterations 与 maxDuration 超限（含轮内 Pause 耗时，CMB-22）
        LoopUntil.CheckFrequency freq = loopUntil.getCheckFrequency();
        boolean maxReached = false;
        try {
            if (freq != null && freq.getMaxIterations() != null) {
                Optional<Integer> maxIters = evaluator.renderProperty(freq.getMaxIterations(), ctx, Integer.class);
                if (maxIters.isPresent() && currentIter >= maxIters.get()) {
                    maxReached = true;
                }
            }
            if (!maxReached && freq != null && freq.getMaxDuration() != null) {
                Optional<Duration> maxDur = evaluator.renderProperty(freq.getMaxDuration(), ctx, Duration.class);
                long startedAt = asLong(loopState.get("startedAt"), session.now);
                if (maxDur.isPresent() && (session.now - startedAt) >= maxDur.get().toMillis()) {
                    maxReached = true;
                }
            }
        } catch (IllegalVariableEvaluationException e) {
            loopState.put("failed", true);
            return finishLoopUntilToHandlersOrTerminal(session, loopUntil, containerRun, errorTasks, finallyTasks, true);
        }

        if (maxReached) {
            boolean failOnMax = false;
            try {
                failOnMax = Boolean.TRUE.equals(evaluator.renderProperty(loopUntil.getFailOnMaxReached(), ctx, Boolean.class).orElse(false));
            } catch (IllegalVariableEvaluationException e) {
                failOnMax = true;
            }
            loopState.put("failed", failOnMax);
            return finishLoopUntilToHandlersOrTerminal(session, loopUntil, containerRun, errorTasks, finallyTasks, failOnMax);
        }

        // 3) 未超限且未满足退出条件：计算轮询间隔并挂起等待下一轮
        long intervalMillis = Duration.ofMinutes(1).toMillis();
        if (freq != null && freq.getInterval() != null) {
            try {
                intervalMillis = evaluator.renderProperty(freq.getInterval(), ctx, Duration.class)
                    .map(Duration::toMillis)
                    .orElse(intervalMillis);
            } catch (IllegalVariableEvaluationException e) {
                loopState.put("failed", true);
                return finishLoopUntilToHandlersOrTerminal(session, loopUntil, containerRun, errorTasks, finallyTasks, true);
            }
        }

        String delayId = StringUtil.newId();
        String workflowId = DelayRequest.delayWorkflowId(session.tenantId(), session.executionId(), runId, delayId);
        session.stateStore.setActiveDelay(runId, delayId, workflowId);
        loopState.put("waitingInterval", true);
        session.outboundActions.add(OutboundAction.scheduleDelay(
            DelayRequest.from(
                workflowId,
                session.tenantId(),
                session.executionId(),
                runId,
                delayId,
                session.now + Math.max(1L, intervalMillis),
                DELAY_PURPOSE_LOOP_UNTIL_INTERVAL
            )
        ));
        session.markChanged();
        return true;
    }

    /**
     * 结束 {@link LoopUntil} 主轮询并进入其自身 {@code errors}/{@code finally} 或直接收敛。
     *
     * @param session 当前工作会话
     * @param loopUntil 条件轮询定义
     * @param containerRun 容器运行记录
     * @param errorTasks 异常块
     * @param finallyTasks 收尾块
     * @param failed 是否以失败结束
     * @return 是否产生状态变更
     */
    private boolean finishLoopUntilToHandlersOrTerminal(
        EngineSession session,
        LoopUntil loopUntil,
        TaskRun containerRun,
        List<Task> errorTasks,
        List<Task> finallyTasks,
        boolean failed
    ) {
        if (failed && !errorTasks.isEmpty()) {
            advanceSequentialTaskList(session, containerRun, errorTasks, List.of(), null);
            return true;
        }
        if (!finallyTasks.isEmpty()) {
            advanceSequentialTaskList(session, containerRun, finallyTasks, List.of(), null);
            return true;
        }
        State.Type terminal;
        if (failed) {
            terminal = loopUntil.isAllowFailure()
                ? (loopUntil.isAllowWarning() ? State.Type.SUCCESS : State.Type.WARNING)
                : State.Type.FAILED;
        } else {
            boolean anyWarning = hasWarningTerminated(findDirectChildRuns(session, containerRun.getId()));
            terminal = anyWarning && !loopUntil.isAllowWarning() ? State.Type.WARNING : State.Type.SUCCESS;
        }
        session.replaceTaskRun(updateTaskRunState(containerRun, terminal, session.now));
        session.markChanged();
        return true;
    }

    /**
     * 推进 {@link Pause} 暂停容器：首次进入仅派发一次 {@code onPause}（防 {@code CMB-03} 重复派发）
     * 并置为 {@code PAUSED} 及登记可选 {@code pauseDuration} 定时器；人工或超时恢复后执行 {@code errors}/{@code finally} 并收敛。
     *
     * @param session 当前工作会话
     * @param pause 暂停节点定义
     * @param containerRun 暂停运行记录
     * @return 是否产生推进
     */
    private boolean advancePauseContainer(EngineSession session, Pause pause, TaskRun containerRun) {
        String runId = containerRun.getId();
        Map<String, Object> pauseState = session.stateStore.taskState(runId);

        // 1. 尚处于 PAUSED 状态：继续允许 onPause 子步骤（若有）完成，绝不推进下游
        if (containerRun.getState().getCurrent() == State.Type.PAUSED) {
            return advanceOpenChildContainers(session, runId);
        }

        // 2. 首次进入 Pause（尚未进入过 PAUSED）
        if (!Boolean.TRUE.equals(pauseState.get("enteredPaused"))) {
            // 竞态防线（INT-08）：若外层已在 KILLING，绝不转入 PAUSED 或派发 onPause
            if (session.executionState() == State.Type.KILLING) {
                session.replaceTaskRun(updateTaskRunState(containerRun, State.Type.KILLED, session.now));
                session.markChanged();
                return true;
            }
            pauseState.put("enteredPaused", true);
            if (pause.getOnPause() != null && !Boolean.TRUE.equals(pauseState.get("onPauseDispatched"))) {
                pauseState.put("onPauseDispatched", true);
                startTask(session, pause.getOnPause(), containerRun, null, false);
            }
            TaskRun pausedRun = updateTaskRunState(containerRun, State.Type.PAUSED, session.now);
            session.replaceTaskRun(pausedRun);

            // 登记 pauseDuration 超时延迟（若有）
            if (pause.getPauseDuration() != null) {
                Map<String, Object> ctx = session.buildExpressionContext(pause, pausedRun, null);
                try {
                    Optional<Duration> durationOpt = evaluator.renderProperty(pause.getPauseDuration(), ctx, Duration.class);
                    if (durationOpt.isPresent() && durationOpt.get().toMillis() > 0L) {
                        String delayId = StringUtil.newId();
                        String workflowId = DelayRequest.delayWorkflowId(session.tenantId(), session.executionId(), runId, delayId);
                        session.stateStore.setActiveDelay(runId, delayId, workflowId);
                        session.outboundActions.add(OutboundAction.scheduleDelay(
                            DelayRequest.from(
                                workflowId,
                                session.tenantId(),
                                session.executionId(),
                                runId,
                                delayId,
                                session.now + durationOpt.get().toMillis(),
                                DELAY_PURPOSE_PAUSE_TIMEOUT
                            )
                        ));
                    }
                } catch (IllegalVariableEvaluationException e) {
                    return failContainerDirectly(session, pause, pausedRun, e.getMessage());
                }
            }
            session.markChanged();
            return true;
        }

        // 3. 已被恢复（人工或超时），进入收尾阶段（等待 onPause 完成并执行 errors/finally）
        List<Task> onPauseList = pause.getOnPause() != null ? List.of(pause.getOnPause()) : List.of();
        List<Task> errorTasks = ListUtils.emptyOnNull(pause.getErrors());
        List<Task> finallyTasks = ListUtils.emptyOnNull(pause.getFinally());

        String resumedToRaw = pauseState.get("resumedTo") == null ? State.Type.SUCCESS.name() : String.valueOf(pauseState.get("resumedTo"));
        State.Type resumedTo = State.Type.valueOf(resumedToRaw);
        boolean timedOutFailed = Boolean.TRUE.equals(pauseState.get("timedOutFailed"));
        State.Type forcedState = timedOutFailed ? State.Type.FAILED : resumedTo;

        ScopeProgress progress = advanceSequentialScope(
            session,
            containerRun,
            onPauseList,
            errorTasks,
            finallyTasks,
            pause.isAllowFailure(),
            pause.isAllowWarning(),
            forcedState
        );
        if (progress.terminalState != null) {
            session.replaceTaskRun(updateTaskRunState(containerRun, progress.terminalState, session.now));
            session.markChanged();
            return true;
        }
        return progress.progressed;
    }

    /**
     * 启动指定步骤（护栏检查、{@code disabled}/{@code runIf} 跳过、容器初始化、内联叶子立即执行或外部叶子派发）。
     *
     * @param session 当前工作会话
     * @param task 待启动步骤定义
     * @param parentRun 父容器运行记录；根级为 {@code null}
     * @param iteration 可选轮次编号
     * @param isAfterExecution 是否属于 {@code afterExecution} 尾步
     */
    private void startTask(
        EngineSession session,
        Task task,
        @Nullable TaskRun parentRun,
        @Nullable Integer iteration,
        boolean isAfterExecution
    ) {
        // 护栏：单实例最大 2,000 TaskRun
        if (session.taskRuns.size() >= MAX_TASK_RUNS) {
            TaskRun overflowRun = createTaskRun(session, task, parentRun, iteration, State.Type.FAILED);
            session.taskRuns.add(overflowRun);
            session.markChanged();
            LOG.warn("Execution '{}' exceeded max TaskRun limit ({})", session.executionId(), MAX_TASK_RUNS);
            return;
        }

        // 1. disabled = true 自动跳过（RUN-13）
        if (Boolean.TRUE.equals(task.getDisabled())) {
            TaskRun skipped = createTaskRun(session, task, parentRun, iteration, State.Type.SKIPPED);
            if (isAfterExecution) {
                session.stateStore.markAfterExecutionTaskRun(skipped.getId());
            }
            session.taskRuns.add(skipped);
            session.markChanged();
            return;
        }

        // 2. runIf = false 自动跳过（RUN-13）
        String runIf = task.getRunIf();
        if (runIf != null && !runIf.isBlank() && !"true".equalsIgnoreCase(runIf.trim())) {
            Map<String, Object> ctx = session.buildExpressionContext(task, parentRun, null);
            try {
                if (!evaluator.evaluateTruthy(runIf, ctx)) {
                    TaskRun skipped = createTaskRun(session, task, parentRun, iteration, State.Type.SKIPPED);
                    if (isAfterExecution) {
                        session.stateStore.markAfterExecutionTaskRun(skipped.getId());
                    }
                    session.taskRuns.add(skipped);
                    session.markChanged();
                    return;
                }
            } catch (IllegalVariableEvaluationException e) {
                TaskRun failedRun = createTaskRun(session, task, parentRun, iteration, State.Type.RUNNING);
                if (isAfterExecution) {
                    session.stateStore.markAfterExecutionTaskRun(failedRun.getId());
                }
                session.taskRuns.add(failedRun);
                handleLeafFailure(session, task, failedRun, false, "Failed to evaluate runIf: " + e.getMessage());
                session.markChanged();
                return;
            }
        }

        // 3. 创建新 TaskRun（经 CREATED -> RUNNING）；afterExecution 尾步必须置 forceExecution=true（P0-3 / CMB-31）
        TaskRun created = createTaskRun(session, task, parentRun, iteration, State.Type.CREATED);
        if (isAfterExecution) {
            created = created.withForceExecution(true);
        }
        TaskRun running = updateTaskRunState(created, State.Type.RUNNING, session.now);
        if (isAfterExecution) {
            session.stateStore.markAfterExecutionTaskRun(running.getId());
        }
        session.taskRuns.add(running);
        session.markChanged();

        // 4. 按步骤类型分发执行
        if (isContainerTask(task)) {
            advanceContainer(session, task, running);
            return;
        }
        if (task instanceof Subflow subflow) {
            startSubflowTask(session, subflow, running);
            return;
        }
        if (task instanceof Sleep sleep) {
            startSleepTask(session, sleep, running);
            return;
        }
        if (isInlineLeafTask(task)) {
            TaskRun withAttempt = startNewAttempt(running, session.now);
            session.replaceTaskRun(withAttempt);
            executeInlineLeafTask(session, task, withAttempt);
            return;
        }

        // 5. 外部业务 RunnableTask：登记 attempt=1 并产出 OutboundAction.task
        TaskRun withAttempt = startNewAttempt(running, session.now);
        session.replaceTaskRun(withAttempt);
        dispatchExternalTask(session, task, withAttempt, 1, null);
    }

    /**
     * 在纯内存中折叠执行内置轻量叶子任务（{@code SetVariables}/{@code UnsetVariables}/{@code Labels}/
     * {@code Assert}/{@code Fail}/{@code Return}/{@code Log}/{@code OutputValues}/{@code Exit}）。
     *
     * @param session 当前工作会话
     * @param task 内置任务定义
     * @param taskRun 当前运行记录
     */
    @SuppressWarnings("unchecked")
    private void executeInlineLeafTask(EngineSession session, Task task, TaskRun taskRun) {
        Map<String, Object> ctx = session.buildExpressionContext(task, taskRun, null);
        try {
            if (task instanceof Exit exitTask) {
                Exit.ExitState rendered = evaluator.renderProperty(exitTask.getState(), ctx, Exit.ExitState.class)
                    .orElse(Exit.ExitState.SUCCESS);
                State.Type exitState = switch (rendered) {
                    case SUCCESS -> State.Type.SUCCESS;
                    case WARNING -> State.Type.WARNING;
                    case FAILED -> State.Type.FAILED;
                    case CANCELLED -> State.Type.CANCELLED;
                    case KILLED -> State.Type.KILLED;
                };
                session.replaceTaskRun(finishAttempt(taskRun, exitState, session.now));
                triggerExitConvergence(session, taskRun, exitState, List.of());
                return;
            }
            if (task instanceof SetVariables setVars) {
                Map<String, Object> renderedVars = evaluator.renderPropertyMap(setVars.getVariables(), ctx, String.class, Object.class);
                boolean overwrite = Boolean.TRUE.equals(evaluator.renderProperty(setVars.getOverwrite(), ctx, Boolean.class).orElse(true));
                Map<String, Object> currentUserVars = EngineStateStore.userVariables(session.execution);
                if (!overwrite) {
                    List<String> dup = new ArrayList<>();
                    for (String k : renderedVars.keySet()) {
                        if (currentUserVars.containsKey(k)) {
                            dup.add(k);
                        }
                    }
                    if (!dup.isEmpty()) {
                        throw new IllegalArgumentException("Variables already exist and overwrite is false: " + String.join(",", dup));
                    }
                }
                Map<String, Object> mergedUser = MapUtils.deepMerge(currentUserVars, renderedVars);
                mergedUser.remove(EngineStateStore.INTERNAL_STATE_KEY);
                session.execution = session.execution.withVariables(mergedUser);
                completeInlineLeafSuccess(session, task, taskRun);
                return;
            }
            if (task instanceof UnsetVariables unsetVars) {
                List<String> keys = evaluator.renderPropertyList(unsetVars.getVariables(), ctx, String.class);
                boolean ignoreMissing = Boolean.TRUE.equals(evaluator.renderProperty(unsetVars.getIgnoreMissing(), ctx, Boolean.class).orElse(false));
                Map<String, Object> mutableVars = deepCopyMap(EngineStateStore.userVariables(session.execution));
                for (String key : keys) {
                    if (EngineStateStore.INTERNAL_STATE_KEY.equals(key)) {
                        continue;
                    }
                    removeDottedKey(mutableVars, key, ignoreMissing);
                }
                session.execution = session.execution.withVariables(mutableVars);
                completeInlineLeafSuccess(session, task, taskRun);
                return;
            }
            if (task instanceof Labels labelsTask) {
                Map<String, String> parsedLabels = renderLabelsPayload(labelsTask.getLabels(), ctx);
                Map<String, String> merged = new LinkedHashMap<>();
                for (Label existingLabel : ListUtils.emptyOnNull(session.execution.getLabels())) {
                    merged.put(existingLabel.key(), existingLabel.value());
                }
                for (Map.Entry<String, String> entry : parsedLabels.entrySet()) {
                    if (entry.getKey().startsWith(Label.SYSTEM_PREFIX)) {
                        throw new IllegalArgumentException("System label is not allowed: " + entry.getKey());
                    }
                    if (entry.getValue() == null || entry.getValue().isEmpty()) {
                        throw new IllegalArgumentException("Label value cannot be empty: " + entry.getKey());
                    }
                    merged.put(entry.getKey(), entry.getValue());
                }
                List<Label> nextLabels = new ArrayList<>(merged.size());
                for (Map.Entry<String, String> entry : merged.entrySet()) {
                    nextLabels.add(new Label(entry.getKey(), entry.getValue()));
                }
                session.execution = session.execution.withLabels(nextLabels);
                completeInlineLeafSuccess(session, task, taskRun);
                return;
            }
            if (task instanceof Assert assertTask) {
                int failedCount = 0;
                for (String condition : ListUtils.emptyOnNull(assertTask.getConditions())) {
                    if (!evaluator.evaluateTruthy(condition, ctx)) {
                        failedCount++;
                    }
                }
                if (failedCount > 0) {
                    String errMsg = evaluator.renderProperty(assertTask.getErrorMessage(), ctx, String.class)
                        .orElse(failedCount + " assertion(s) failed");
                    handleLeafFailure(session, task, taskRun, true, errMsg);
                    return;
                }
                completeInlineLeafSuccess(session, task, taskRun);
                return;
            }
            if (task instanceof Fail failTask) {
                boolean shouldFail = true;
                if (failTask.getCondition() != null) {
                    String renderedCond = evaluator.renderProperty(failTask.getCondition(), ctx, String.class).orElse("");
                    shouldFail = TruthUtils.isTruthy(renderedCond);
                }
                if (shouldFail) {
                    String errMsg = evaluator.renderProperty(failTask.getErrorMessage(), ctx, String.class).orElse("Task failure");
                    handleLeafFailure(session, task, taskRun, true, errMsg);
                    return;
                }
                completeInlineLeafSuccess(session, task, taskRun);
                return;
            }
            if (task instanceof Return returnTask) {
                String value = evaluator.renderProperty(returnTask.getFormat(), ctx, String.class).orElse(null);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("value", value);
                session.putInlineOutput(task.getId(), out);
                completeInlineLeafSuccess(session, task, taskRun);
                return;
            }
            if (task instanceof OutputValues outputValues) {
                Map<String, Object> rendered = evaluator.renderPropertyMap(outputValues.getValues(), ctx, String.class, Object.class);
                session.putInlineOutput(task.getId(), Map.of("values", rendered));
                completeInlineLeafSuccess(session, task, taskRun);
                return;
            }
            if (task instanceof Log logTask) {
                Level level = evaluator.renderProperty(logTask.getLevel(), ctx, Level.class).orElse(Level.INFO);
                Object rawMessage = logTask.getMessage();
                if (rawMessage instanceof String str) {
                    emitHostLog(level, evaluator.renderString(str, ctx));
                } else if (rawMessage instanceof Iterable<?> iterable) {
                    for (Object item : iterable) {
                        emitHostLog(level, evaluator.renderString(String.valueOf(item), ctx));
                    }
                }
                completeInlineLeafSuccess(session, task, taskRun);
                return;
            }
        } catch (Exception e) {
            handleLeafFailure(session, task, taskRun, true, e.getMessage());
        }
    }

    /**
     * 内联叶子任务执行成功收尾（含 {@code warningOnRetry} 降级检查）。
     *
     * @param session 当前工作会话
     * @param task 步骤定义
     * @param taskRun 步骤运行记录
     */
    private void completeInlineLeafSuccess(EngineSession session, Task task, TaskRun taskRun) {
        State.Type targetState = State.Type.SUCCESS;
        if (session.stateStore.isTaskWarningOnRetry(taskRun.getId()) && !task.isAllowWarning()) {
            targetState = State.Type.WARNING;
        }
        session.replaceTaskRun(finishAttempt(taskRun, targetState, session.now));
    }

    /**
     * 启动 {@link Sleep} 延迟步骤：登记 {@code activeDelayId} 并发出 {@link OutboundAction#scheduleDelay}。
     *
     * @param session 当前工作会话
     * @param sleep 休眠步骤定义
     * @param taskRun 运行记录
     */
    private void startSleepTask(EngineSession session, Sleep sleep, TaskRun taskRun) {
        Map<String, Object> ctx = session.buildExpressionContext(sleep, taskRun, null);
        try {
            Duration duration = evaluator.renderProperty(sleep.getDuration(), ctx, Duration.class)
                .orElseThrow(() -> new IllegalArgumentException("Sleep duration is required"));
            String delayId = StringUtil.newId();
            String workflowId = DelayRequest.delayWorkflowId(session.tenantId(), session.executionId(), taskRun.getId(), delayId);
            session.stateStore.setActiveDelay(taskRun.getId(), delayId, workflowId);
            session.outboundActions.add(OutboundAction.scheduleDelay(
                DelayRequest.from(
                    workflowId,
                    session.tenantId(),
                    session.executionId(),
                    taskRun.getId(),
                    delayId,
                    session.now + Math.max(1L, duration.toMillis()),
                    DELAY_PURPOSE_SLEEP
                )
            ));
        } catch (Exception e) {
            handleLeafFailure(session, sleep, taskRun, false, e.getMessage());
        }
    }

    /**
     * 启动 {@link Subflow} 子流程步骤：校验最大深度 10 护栏、渲染参数与标签继承、生成子执行规格；
     * 异步模式（{@code wait = false}）立即收敛 {@code SUCCESS}，同步模式等待 {@code SUBFLOW_ENDED}。
     *
     * @param session 当前工作会话
     * @param subflow 子流程步骤定义
     * @param taskRun 运行记录
     */
    private void startSubflowTask(EngineSession session, Subflow subflow, TaskRun taskRun) {
        int nextDepth = session.executionDepth() + 1;
        if (nextDepth > MAX_SUBFLOW_DEPTH) {
            handleLeafFailure(
                session,
                subflow,
                taskRun,
                false,
                "Subflow max nesting depth (" + MAX_SUBFLOW_DEPTH + ") exceeded"
            );
            return;
        }

        Map<String, Object> ctx = session.buildExpressionContext(subflow, taskRun, null);
        try {
            String targetFlowId = evaluator.renderString(subflow.getFlowId(), ctx);
            if (targetFlowId == null || targetFlowId.isBlank()) {
                throw new IllegalArgumentException("Subflow flowId must not be blank");
            }
            Map<String, Object> renderedInputs = subflow.getInputs() != null
                ? evaluator.renderMap(subflow.getInputs(), ctx)
                : Collections.emptyMap();

            boolean inheritLabels = Boolean.TRUE.equals(
                evaluator.renderProperty(subflow.getInheritLabels(), ctx, Boolean.class).orElse(false)
            );
            List<Label> childLabels = new ArrayList<>();
            if (inheritLabels) {
                childLabels.addAll(ListUtils.emptyOnNull(session.execution.getLabels()));
            }
            if (subflow.getLabels() != null) {
                for (Label label : subflow.getLabels()) {
                    childLabels.add(new Label(
                        evaluator.renderString(label.key(), ctx),
                        evaluator.renderString(label.value(), ctx)
                    ));
                }
            }

            Long scheduleAtMillis = null;
            if (subflow.getScheduleDate() != null) {
                Optional<ZonedDateTime> scheduleDate = evaluator.renderProperty(subflow.getScheduleDate(), ctx, ZonedDateTime.class);
                if (scheduleDate.isPresent()) {
                    scheduleAtMillis = scheduleDate.get().toInstant().toEpochMilli();
                }
            }

            String childExecId = StringUtil.newId();
            String originalId = session.execution.getOriginalId() != null && !session.execution.getOriginalId().isBlank()
                ? session.execution.getOriginalId()
                : session.executionId();
            boolean waitForCompletion = Boolean.TRUE.equals(subflow.getWait());

            ChildExecutionSpec spec = ChildExecutionSpec.from(
                session.tenantId(),
                childExecId,
                targetFlowId,
                subflow.getRevision(),
                ExecutionKind.SUBFLOW,
                session.executionId(),
                originalId,
                taskRun.getId(),
                null,
                renderedInputs,
                Collections.emptyMap(),
                Label.deduplicate(childLabels),
                session.stateStore.actorId(),
                scheduleAtMillis,
                nextDepth,
                1,
                waitForCompletion
            );
            session.childExecutions.add(spec);
            session.stateStore.taskState(taskRun.getId()).put("childExecutionId", childExecId);

            if (!waitForCompletion) {
                session.putInlineOutput(subflow.getId(), Map.of("executionId", childExecId));
                session.replaceTaskRun(finishAttempt(taskRun, State.Type.SUCCESS, session.now));
            }
        } catch (Exception e) {
            handleLeafFailure(session, subflow, taskRun, false, e.getMessage());
        }
    }

    /**
     * 叶子步骤失败的统一裁决入口：严格遵循 **三级重试前置（步骤 > 父容器 > 流程）** → **允许失败降级** → **真正失败**。
     *
     * @param session 当前工作会话
     * @param task 失败步骤定义；允许为 {@code null}
     * @param taskRun 失败步骤运行记录
     * @param retryable 本次失败是否允许重试（永久错为 {@code false}）
     * @param errorMessage 失败原因摘要；允许为 {@code null}
     */
    private void handleLeafFailure(
        EngineSession session,
        @Nullable Task task,
        TaskRun taskRun,
        boolean retryable,
        @Nullable String errorMessage
    ) {
        // 先记录本次失败尝试到 attempts
        TaskRun failedAttemptRun = finishAttempt(taskRun, State.Type.FAILED, session.now);

        // 1. 三级重试前置（ERR-04 ~ ERR-09）：绝对优先于 allowFailure / errors / finally / 兄弟中断
        if (retryable && task != null) {
            AbstractRetry effectiveRetry = resolveEffectiveRetry(session, task, taskRun);
            if (effectiveRetry != null && tryScheduleRetry(session, task, failedAttemptRun, effectiveRetry)) {
                return;
            }
        }

        // 2. 重试耗尽或不可重试后，检查步骤自身或外层 AllowFailure 容器的允许失败规则（CMB-32 / CMB-33 / ERR-09）
        if (task != null && isAllowedFailure(session, task, failedAttemptRun)) {
            State.Type degraded = isAllowedWarning(session, task, failedAttemptRun)
                ? State.Type.SUCCESS
                : State.Type.WARNING;
            session.replaceTaskRun(updateTaskRunState(failedAttemptRun, degraded, session.now));
            return;
        }

        // 3. 真正落定 FAILED，由后续容器推进处理 errors / finally / onChildFailure
        session.replaceTaskRun(failedAttemptRun);
    }

    /**
     * 按 **步骤 > 最近父容器（由内向外） > 流程** 优先级解析生效的重试策略（{@code ERR-07}）。
     *
     * @param session 当前工作会话
     * @param task 失败步骤定义
     * @param taskRun 失败步骤运行记录
     * @return 生效的重试策略；全部未配置时返回 {@code null}
     */
    private AbstractRetry resolveEffectiveRetry(EngineSession session, Task task, TaskRun taskRun) {
        if (task.getRetry() != null) {
            return task.getRetry();
        }
        String parentRunId = taskRun.getParentTaskRunId();
        while (parentRunId != null) {
            TaskRun parentRun = session.findTaskRun(parentRunId);
            if (parentRun == null) {
                break;
            }
            Task parentTask = session.flow.findTaskByTaskIdOrNull(parentRun.getTaskId());
            if (parentTask != null && parentTask.getRetry() != null) {
                return parentTask.getRetry();
            }
            parentRunId = parentRun.getParentTaskRunId();
        }
        return session.flow.getRetry();
    }

    /**
     * 评估并调度重试：支持 {@code RETRY_FAILED_TASK}（≤ 30s 短退避用 {@code TASK_DELAYED}，> 30s 长退避用
     * {@code SCHEDULE_DELAY}）与 {@code CREATE_NEW_EXECUTION}（进入 {@code RETRIED} 并登记可被 {@code kill()} 取消的延迟）。
     *
     * @param session 当前工作会话
     * @param task 失败步骤定义
     * @param failedRun 已记录失败尝试的步骤运行记录
     * @param retry 生效的重试策略
     * @return 若成功进入重试等待返回 {@code true}，耗尽上限返回 {@code false}
     */
    private boolean tryScheduleRetry(
        EngineSession session,
        Task task,
        TaskRun failedRun,
        AbstractRetry retry
    ) {
        AbstractRetry.Behavior behavior = retry.getBehavior() != null
            ? retry.getBehavior()
            : AbstractRetry.Behavior.RETRY_FAILED_TASK;

        if (behavior == AbstractRetry.Behavior.CREATE_NEW_EXECUTION) {
            int currentAttempt = session.execution.getMetadata() != null && session.execution.getMetadata().getAttemptNumber() != null
                ? session.execution.getMetadata().getAttemptNumber()
                : 1;
            if (retry.getMaxAttempts() != null && currentAttempt >= retry.getMaxAttempts()) {
                return false;
            }
            long nextMillis = retry.nextRetryDate(currentAttempt, Instant.ofEpochMilli(session.now)).toEpochMilli();
            long originMillis = session.execution.getMetadata() != null && session.execution.getMetadata().getOriginalCreatedDate() != null
                ? session.execution.getMetadata().getOriginalCreatedDate().toEpochMilli()
                : session.initialEnvelope.startDate();
            if (retry.getMaxDuration() != null && nextMillis > originMillis + retry.getMaxDuration().toMillis()) {
                return false;
            }

            session.replaceTaskRun(failedRun);
            // P0-10: 中断并行其他未终结兄弟（取消步骤定时器/中断 PAUSED 与在途 Worker/子执行），确保全局不变式与终态出队
            interruptSiblingsForRetriedExecution(session, failedRun.getId());

            String delayId = StringUtil.newId();
            String workflowId = DelayRequest.delayWorkflowId(session.tenantId(), session.executionId(), null, delayId);
            session.stateStore.setPendingNewExecutionDelay(delayId, workflowId);
            session.setExecutionState(State.Type.RETRIED);
            session.endDate = session.now;
            session.terminalReached = true;
            session.outboundActions.add(OutboundAction.scheduleDelay(
                DelayRequest.from(
                    workflowId,
                    session.tenantId(),
                    session.executionId(),
                    null,
                    delayId,
                    Math.max(session.now, nextMillis),
                    DELAY_PURPOSE_RETRY_NEW_EXECUTION
                )
            ));
            return true;
        }

        // RETRY_FAILED_TASK（原位重试）
        int attemptsUsed = Math.max(1, failedRun.attemptNumber());
        if (retry.getMaxAttempts() != null && attemptsUsed >= retry.getMaxAttempts()) {
            return false;
        }
        long nextMillis = retry.nextRetryDate(attemptsUsed, Instant.ofEpochMilli(session.now)).toEpochMilli();
        long firstAttemptMillis = failedRun.getAttempts() != null && !failedRun.getAttempts().isEmpty()
            ? failedRun.getAttempts().getFirst().getState().minDate().toEpochMilli()
            : session.now;
        if (retry.getMaxDuration() != null && nextMillis > firstAttemptMillis + retry.getMaxDuration().toMillis()) {
            return false;
        }

        if (Boolean.TRUE.equals(retry.getWarningOnRetry())) {
            session.stateStore.markTaskWarningOnRetry(failedRun.getId());
            session.stateStore.setExecutionWarningOnRetry(true);
        }

        TaskRun retryingRun = updateTaskRunState(failedRun, State.Type.RETRYING, session.now);
        long delayMillis = Math.max(0L, nextMillis - session.now);
        // P0-9: 内联叶子任务绝不发往 FlowTaskRunner，无论长短退避统一经 SCHEDULE_DELAY 回流状态机纯内存重跑
        if (!isInlineLeafTask(task) && delayMillis <= SHORT_BACKOFF_THRESHOLD_MILLIS) {
            // ≤ 30s 外部任务短退避：直接走 OutboundAction.TASK_DELAYED（预登记下一次 attempt）
            TaskRun nextAttemptRun = startNewAttempt(retryingRun, session.now);
            nextAttemptRun = updateTaskRunState(nextAttemptRun, State.Type.RETRYING, session.now);
            session.replaceTaskRun(nextAttemptRun);
            dispatchExternalTask(session, task, nextAttemptRun, nextAttemptRun.attemptNumber(), nextMillis);
        } else {
            // > 30s 长退避或内联叶子重试：登记 Temporal 耐用延迟，到期后由 DELAY_FIRED 回流状态机
            session.replaceTaskRun(retryingRun);
            String delayId = StringUtil.newId();
            String workflowId = DelayRequest.delayWorkflowId(session.tenantId(), session.executionId(), retryingRun.getId(), delayId);
            session.stateStore.setActiveDelay(retryingRun.getId(), delayId, workflowId);
            session.outboundActions.add(OutboundAction.scheduleDelay(
                DelayRequest.from(
                    workflowId,
                    session.tenantId(),
                    session.executionId(),
                    retryingRun.getId(),
                    delayId,
                    nextMillis,
                    DELAY_PURPOSE_RETRY_BACKOFF
                )
            ));
        }

        // 若当前实例没有其他 PAUSED 节点，则外层进入 RETRYING（CMB-08：若存在 PAUSED 兄弟则外层维持 PAUSED）
        if (session.findPausedPauseTaskRuns().isEmpty() && !session.stateStore.isManualPaused()) {
            session.setExecutionState(State.Type.RETRYING);
        }
        return true;
    }

    /**
     * 派发外部叶子任务（立即 {@code TASK} 或短退避 {@code TASK_DELAYED}），
     * 按与 {@code FlowTaskRunner} 对齐的 {@code taskPayload} 键名填充完整上下文。
     *
     * @param session 当前工作会话
     * @param task 步骤定义
     * @param taskRun 步骤运行记录
     * @param attempt 本次尝试序号（从 1 开始）
     * @param deliverAtMillis 延后投递 UTC 毫秒时间戳；为 {@code null} 时立即派发
     */
    private void dispatchExternalTask(
        EngineSession session,
        Task task,
        TaskRun taskRun,
        int attempt,
        @Nullable Long deliverAtMillis
    ) {
        Long timeoutMillis = null;
        if (task.getTimeout() != null) {
            Map<String, Object> ctx = session.buildExpressionContext(task, taskRun, null);
            try {
                Optional<Duration> renderedTimeout = evaluator.renderProperty(task.getTimeout(), ctx, Duration.class);
                if (renderedTimeout.isPresent() && renderedTimeout.get().toMillis() > 0L) {
                    timeoutMillis = renderedTimeout.get().toMillis();
                }
            } catch (IllegalVariableEvaluationException ignored) {
                timeoutMillis = null;
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("task", JacksonMapper.toMap(task));
        Map<String, String> labelsMap = new LinkedHashMap<>();
        for (Label label : ListUtils.emptyOnNull(session.execution.getLabels())) {
            labelsMap.put(label.key(), label.value());
        }
        if (!labelsMap.isEmpty()) {
            payload.put("labels", labelsMap);
        }
        if (taskRun.getValue() != null) {
            payload.put("taskRunValue", taskRun.getValue());
        }
        if (taskRun.getIteration() != null) {
            payload.put("taskRunIteration", taskRun.getIteration());
        }
        if (taskRun.getParentTaskRunId() != null) {
            payload.put("parentTaskRunId", taskRun.getParentTaskRunId());
        }
        boolean forceExec = Boolean.TRUE.equals(taskRun.getForceExecution())
            || session.stateStore.isAfterExecutionTaskRun(taskRun.getId());
        if (forceExec) {
            payload.put("forceExecution", true);
        }

        FlowTaskDispatchEvent dispatchEvent = FlowTaskDispatchEvent.from(
            StringUtil.newId(),
            session.tenantId(),
            session.executionId(),
            session.flow.getId(),
            session.flow.getRevision() == null ? 1 : session.flow.getRevision(),
            task.getId(),
            taskRun.getId(),
            attempt,
            session.stateStore.actorId(),
            timeoutMillis,
            session.execution.getInputs(),
            EngineStateStore.userVariables(session.execution),
            session.initialEnvelope.loopRun(),
            payload,
            session.now
        );

        if (deliverAtMillis != null) {
            session.outboundActions.add(OutboundAction.taskDelayed(dispatchEvent, deliverAtMillis));
        } else {
            session.outboundActions.add(OutboundAction.task(dispatchEvent));
        }
    }

    /**
     * 执行 {@link Exit} 提前退出收敛逻辑：{@code Exit(KILLED)} 触发全树 {@code KILLING -> KILLED}；
     * 非终止 {@code Exit} 立即中断全部未终结兄弟收敛 {@code CANCELLED}，待在途兄弟回报后再收敛为目标退出态；
     * 若位于循环子执行内，同时写入穿透标记随 {@code LOOP_ENDED} 结束父执行（{@code CMB-34}~{@code CMB-37}）。
     *
     * @param session 当前工作会话
     * @param exitTaskRun 触发退出的步骤运行记录
     * @param exitState 目标退出终态
     * @param extraOpenChildExecIds 调用方已提前发过级联终止但仍需等待终态回报的额外子执行编号列表；允许为 {@code null}
     */
    private void triggerExitConvergence(
        EngineSession session,
        TaskRun exitTaskRun,
        State.Type exitState,
        @Nullable List<String> extraOpenChildExecIds
    ) {
        if (session.initialEnvelope.kind() == ExecutionKind.LOOP) {
            session.stateStore.setLoopExitState(exitState);
        }

        if (exitState == State.Type.KILLED) {
            List<String> openChildren = collectOpenChildExecutionsFromState(session);
            performTreeKill(session, openChildren);
            return;
        }

        // 收集触发退出的祖先链（不作为被取消兄弟）
        Set<String> exitAncestors = computeAncestorRunIds(session.taskRuns, exitTaskRun);
        exitAncestors.add(exitTaskRun.getId());

        List<String> inFlightWorkerIds = new ArrayList<>();
        Set<String> openChildExecIds = new LinkedHashSet<>();
        if (extraOpenChildExecIds != null) {
            openChildExecIds.addAll(extraOpenChildExecIds);
        }
        for (TaskRun run : new ArrayList<>(session.taskRuns)) {
            if (exitAncestors.contains(run.getId()) || run.getState().isTerminated()) {
                continue;
            }
            Task task = session.flow.findTaskByTaskIdOrNull(run.getTaskId());
            State.Type st = run.getState().getCurrent();
            String cancelWf = session.stateStore.clearActiveDelay(run.getId());
            if (cancelWf != null) {
                session.outboundActions.add(OutboundAction.cancelDelay(cancelWf));
            }
            if (st == State.Type.CREATED || st == State.Type.PAUSED || st == State.Type.RETRYING) {
                session.replaceTaskRun(updateTaskRunState(run, State.Type.CANCELLED, session.now));
                continue;
            }
            if (task instanceof Subflow) {
                Object childId = session.stateStore.findTaskState(run.getId()).get("childExecutionId");
                if (childId != null) {
                    openChildExecIds.add(String.valueOf(childId));
                }
            } else if (task instanceof Loop) {
                openChildExecIds.addAll(getOrCreateMap(session.stateStore.taskState(run.getId()), "running").keySet());
            } else if (task instanceof Sleep) {
                session.replaceTaskRun(updateTaskRunState(run, State.Type.CANCELLED, session.now));
            } else if (task != null && !isContainerTask(task)) {
                inFlightWorkerIds.add(run.getId());
                if (st != State.Type.KILLING) {
                    session.replaceTaskRun(finishAttempt(run, State.Type.KILLING, session.now));
                }
            }
        }

        if (!inFlightWorkerIds.isEmpty()) {
            session.outboundActions.add(OutboundAction.broadcastControl(
                FlowControlEvent.kill(
                    StringUtil.newId(),
                    session.tenantId(),
                    session.executionId(),
                    inFlightWorkerIds,
                    session.now
                )
            ));
        }
        for (String childId : openChildExecIds) {
            if (extraOpenChildExecIds != null && extraOpenChildExecIds.contains(childId)) {
                continue;
            }
            session.outboundActions.add(OutboundAction.advance(
                FlowAdvanceEvent.childKill(StringUtil.newId(), session.tenantId(), childId, session.now)
            ));
        }

        if (!inFlightWorkerIds.isEmpty() || !openChildExecIds.isEmpty()) {
            // 等待全部在途兄弟与剩余循环子执行回报后再统一收敛为目标退出终态（CMB-34 / CMB-36）
            session.stateStore.setPendingExitState(exitState);
            if (session.executionState() == State.Type.PAUSED) {
                session.setExecutionState(State.Type.RUNNING);
            }
            return;
        }

        // 无任何在途兄弟：立即将所有未终结容器收敛为退出态并终结实例
        terminateRemainingContainers(session, exitState);
        finalizeExecutionTerminal(session, exitState);
    }

    /**
     * 对指定 {@code Parallel}/{@code Dag} 容器内全部未终结兄弟执行立即中断（显式 {@code CANCEL}/{@code FAIL} 策略）：
     * 中断 {@code CREATED}/{@code PAUSED}/{@code RETRYING} 兄弟并取消其定时器、向在途 Worker 广播 {@code KILL}、
     * 向在途 {@code Subflow}/{@code Loop} 下发 {@code CHILD_KILL}。
     *
     * @param session 当前工作会话
     * @param containerRun 触发中断的容器运行记录
     * @param targetState 中断目标状态（{@code CANCELLED} 或 {@code FAILED}）
     */
    private void interruptContainerSiblings(EngineSession session, TaskRun containerRun, State.Type targetState) {
        Set<String> descendants = collectDescendantRunIds(session.taskRuns, containerRun.getId());
        List<String> workerTaskRunIds = new ArrayList<>();
        List<String> childExecIds = new ArrayList<>();

        for (TaskRun run : new ArrayList<>(session.taskRuns)) {
            if (!descendants.contains(run.getId()) || run.getState().isTerminated()) {
                continue;
            }
            Task task = session.flow.findTaskByTaskIdOrNull(run.getTaskId());
            State.Type st = run.getState().getCurrent();
            String cancelWf = session.stateStore.clearActiveDelay(run.getId());
            if (cancelWf != null) {
                session.outboundActions.add(OutboundAction.cancelDelay(cancelWf));
            }
            if (st == State.Type.CREATED || st == State.Type.PAUSED || st == State.Type.RETRYING) {
                session.replaceTaskRun(updateTaskRunState(run, targetState, session.now));
                continue;
            }
            if (task instanceof Sleep) {
                session.replaceTaskRun(updateTaskRunState(run, targetState, session.now));
            } else if (task instanceof Subflow) {
                Object childId = session.stateStore.findTaskState(run.getId()).get("childExecutionId");
                if (childId != null) {
                    childExecIds.add(String.valueOf(childId));
                }
            } else if (task instanceof Loop) {
                childExecIds.addAll(getOrCreateMap(session.stateStore.taskState(run.getId()), "running").keySet());
            } else if (task != null && !isContainerTask(task)) {
                workerTaskRunIds.add(run.getId());
                if (st != State.Type.KILLING) {
                    session.replaceTaskRun(finishAttempt(run, State.Type.KILLING, session.now));
                }
            }
        }

        // 若被中断的是容器子容器且其内部已全部终结，顺带立即将子容器收敛为 targetState
        for (TaskRun run : new ArrayList<>(session.taskRuns)) {
            if (!descendants.contains(run.getId()) || run.getState().isTerminated()) {
                continue;
            }
            Task task = session.flow.findTaskByTaskIdOrNull(run.getTaskId());
            if (task != null && isContainerTask(task) && !hasAnyNonTerminatedDescendant(session, run.getId())) {
                session.replaceTaskRun(updateTaskRunState(run, targetState, session.now));
            }
        }

        if (!workerTaskRunIds.isEmpty()) {
            session.outboundActions.add(OutboundAction.broadcastControl(
                FlowControlEvent.kill(
                    StringUtil.newId(),
                    session.tenantId(),
                    session.executionId(),
                    workerTaskRunIds,
                    session.now
                )
            ));
        }
        for (String childExecId : childExecIds) {
            session.outboundActions.add(OutboundAction.advance(
                FlowAdvanceEvent.childKill(StringUtil.newId(), session.tenantId(), childExecId, session.now)
            ));
        }

        // 若外层因被中断的 PAUSED 兄弟处于 PAUSED 且现已无其他 PAUSED 节点，脱离 PAUSED（CMB-06/07）
        if (session.executionState() == State.Type.PAUSED && session.findPausedPauseTaskRuns().isEmpty()) {
            session.setExecutionState(State.Type.RUNNING);
        }
    }

    /**
     * 执行全树终止（用于 {@code applyControl(KILL)} 与 {@code Exit(KILLED)}）。
     *
     * @param session 当前工作会话
     * @param openChildExecutionIds 未终态子执行编号列表；允许为 {@code null}
     */
    private void performTreeKill(EngineSession session, @Nullable List<String> openChildExecutionIds) {
        session.stateStore.setManualPaused(false);
        session.stateStore.setPendingExitState(null);

        // 取消全部已登记的活跃定时器
        for (String workflowId : session.stateStore.allActiveDelayWorkflowIds()) {
            session.outboundActions.add(OutboundAction.cancelDelay(workflowId));
        }
        session.stateStore.clearAllActiveDelays();

        List<String> inFlightWorkerIds = new ArrayList<>();
        Set<String> childExecIdSet = new LinkedHashSet<>();
        if (openChildExecutionIds != null) {
            childExecIdSet.addAll(openChildExecutionIds);
        }
        childExecIdSet.addAll(collectOpenChildExecutionsFromState(session));

        for (TaskRun run : new ArrayList<>(session.taskRuns)) {
            if (run.getState().isTerminated()) {
                continue;
            }
            Task task = session.flow.findTaskByTaskIdOrNull(run.getTaskId());
            State.Type st = run.getState().getCurrent();
            if (st == State.Type.CREATED || st == State.Type.PAUSED || st == State.Type.RETRYING || task instanceof Sleep) {
                session.replaceTaskRun(updateTaskRunState(run, State.Type.KILLED, session.now));
            } else if (task != null && !isContainerTask(task) && !(task instanceof Subflow)) {
                inFlightWorkerIds.add(run.getId());
                if (st != State.Type.KILLING) {
                    session.replaceTaskRun(finishAttempt(run, State.Type.KILLING, session.now));
                }
            }
        }

        // #34 P0-3: 整实例 KILL 始终广播空 taskRunIds 列表，确保所有 Pod 必写 killedExecutionCache 并中断全部本机在途任务
        session.outboundActions.add(OutboundAction.broadcastControl(
            FlowControlEvent.kill(
                StringUtil.newId(),
                session.tenantId(),
                session.executionId(),
                List.of(),
                session.now
            )
        ));
        for (String childId : childExecIdSet) {
            session.outboundActions.add(OutboundAction.advance(
                FlowAdvanceEvent.childKill(StringUtil.newId(), session.tenantId(), childId, session.now)
            ));
        }

        if (inFlightWorkerIds.isEmpty() && childExecIdSet.isEmpty()) {
            terminateRemainingContainers(session, State.Type.KILLED);
            attachLoopExitOutputIfNeeded(session);
            session.setExecutionState(State.Type.KILLED);
            session.endDate = session.now;
            session.terminalReached = true;
        } else {
            session.setExecutionState(State.Type.KILLING);
        }
        session.markChanged();
    }

    /**
     * 在进入 {@code CREATE_NEW_EXECUTION} 的 {@code RETRIED} 终态前，中断同实例内全部其他未终结兄弟
     *（取消步骤级定时器、将挂起/等待节点置 {@code CANCELLED}、向在途 Worker 广播整实例终止、
     * 向未终结子执行发 {@code CHILD_KILL}，并将未终结容器收敛为 {@code RETRIED}），保障终态树一致（P0-10）。
     *
     * @param session 当前工作会话
     * @param failedTaskRunId 触发重试的失败步骤运行记录标识
     */
    private void interruptSiblingsForRetriedExecution(EngineSession session, String failedTaskRunId) {
        session.stateStore.setManualPaused(false);
        session.stateStore.setPendingExitState(null);

        for (String workflowId : session.stateStore.allActiveDelayWorkflowIds()) {
            session.outboundActions.add(OutboundAction.cancelDelay(workflowId));
        }
        session.stateStore.clearAllActiveDelays();

        List<String> inFlightWorkerIds = new ArrayList<>();
        Set<String> childExecIds = new LinkedHashSet<>(collectOpenChildExecutionsFromState(session));
        for (TaskRun run : new ArrayList<>(session.taskRuns)) {
            if (run.getId().equals(failedTaskRunId) || run.getState().isTerminated()) {
                continue;
            }
            Task task = session.flow.findTaskByTaskIdOrNull(run.getTaskId());
            State.Type st = run.getState().getCurrent();
            if (st == State.Type.CREATED || st == State.Type.PAUSED || st == State.Type.RETRYING || task instanceof Sleep) {
                session.replaceTaskRun(updateTaskRunState(run, State.Type.CANCELLED, session.now));
            } else if (task != null && !isContainerTask(task) && !(task instanceof Subflow)) {
                inFlightWorkerIds.add(run.getId());
                TaskRun killingRun = st == State.Type.KILLING ? run : finishAttempt(run, State.Type.KILLING, session.now);
                session.replaceTaskRun(finishAttempt(killingRun, State.Type.CANCELLED, session.now));
            }
        }
        if (!inFlightWorkerIds.isEmpty()) {
            session.outboundActions.add(OutboundAction.broadcastControl(
                FlowControlEvent.kill(
                    StringUtil.newId(),
                    session.tenantId(),
                    session.executionId(),
                    inFlightWorkerIds,
                    session.now
                )
            ));
        }
        for (String childId : childExecIds) {
            session.outboundActions.add(OutboundAction.advance(
                FlowAdvanceEvent.childKill(StringUtil.newId(), session.tenantId(), childId, session.now)
            ));
        }
        terminateRemainingContainers(session, State.Type.RETRIED);
    }

    /**
     * 若当前为循环子执行且触发了内部 {@code Exit} 穿透，将穿透终态键写入 {@code session.outputs}，
     * 确保父循环收到 {@code LOOP_ENDED}（含 {@code KILLED}）时可靠触发穿透收敛（P0-2 / CMB-34）。
     *
     * @param session 当前工作会话
     */
    private static void attachLoopExitOutputIfNeeded(EngineSession session) {
        State.Type loopExitState = session.stateStore.loopExitState();
        if (session.initialEnvelope.kind() == ExecutionKind.LOOP && loopExitState != null) {
            Map<String, Object> outWithExit = new LinkedHashMap<>();
            if (session.outputs != null) {
                outWithExit.putAll(session.outputs);
            }
            outWithExit.put(EngineStateStore.LOOP_EXIT_STATE_OUTPUT_KEY, loopExitState.name());
            session.outputs = outWithExit;
        }
    }

    /**
     * 将执行实例推入终态：计算流程级 {@code outputs}（若渲染或校验失败则改收敛为 {@code FAILED}，{@code RUN-15}），
     * 固化 {@code endDate}，并在非循环子执行时触发 {@code afterExecution} 尾步（{@code CMB-31}）。
     *
     * @param session 当前工作会话
     * @param candidateState 候选终态
     */
    private void finalizeExecutionTerminal(EngineSession session, State.Type candidateState) {
        State.Type finalState = candidateState;
        if (finalState == State.Type.SUCCESS && session.stateStore.isExecutionWarningOnRetry()) {
            finalState = State.Type.WARNING;
        }

        // 计算流程级 outputs（仅普通/子流程执行在非失败终态时；循环子执行按 Loop.outputs 汇总）
        if (session.initialEnvelope.kind() == ExecutionKind.LOOP && session.initialEnvelope.loopRun() != null) {
            Task loopDef = session.flow.findTaskByTaskIdOrNull(session.initialEnvelope.loopRun().taskId());
            if (loopDef instanceof Loop loop && loop.getOutputs() != null && !loop.getOutputs().isEmpty()
                && (finalState == State.Type.SUCCESS || finalState == State.Type.WARNING)) {
                try {
                    Map<String, Object> ctx = session.buildExpressionContext(loop, null, null);
                    session.outputs = inputResolver.resolveAndValidateOutputs(loop.getOutputs(), ctx);
                } catch (Exception e) {
                    finalState = State.Type.FAILED;
                    LOG.warn("Failed to compute loop iteration outputs for execution '{}': {}", session.executionId(), e.getMessage());
                }
            }
        } else if (session.flow.getOutputs() != null && !session.flow.getOutputs().isEmpty()
            && (finalState == State.Type.SUCCESS || finalState == State.Type.WARNING)) {
            try {
                Map<String, Object> ctx = session.buildExpressionContext(null, null, null);
                session.outputs = inputResolver.resolveAndValidateOutputs(session.flow.getOutputs(), ctx);
            } catch (Exception e) {
                finalState = State.Type.FAILED;
                LOG.warn("Failed to compute flow outputs for execution '{}': {}", session.executionId(), e.getMessage());
            }
        }

        // 循环子执行若触发了内部 Exit 穿透，把穿透终态附带至 outputs 供父执行识别
        attachLoopExitOutputIfNeeded(session);

        session.setExecutionState(finalState);
        session.endDate = session.now;
        session.terminalReached = true;
        session.markChanged();

        // 非循环子执行在进入终态后启动 afterExecution 尾步（CMB-31）
        if (session.initialEnvelope.kind() != ExecutionKind.LOOP
            && session.flow.getAfterExecution() != null
            && !session.flow.getAfterExecution().isEmpty()) {
            advanceAfterExecutionTasks(session);
        }
    }

    /**
     * 顺序推进流程顶层 {@code afterExecution} 尾步列表，不改变执行实例主终态。
     *
     * @param session 当前工作会话
     */
    private void advanceAfterExecutionTasks(EngineSession session) {
        List<Task> afterTasks = ListUtils.emptyOnNull(session.flow.getAfterExecution());
        if (afterTasks.isEmpty()) {
            return;
        }
        for (int i = 0; i < afterTasks.size(); i++) {
            List<TaskRun> afterRuns = new ArrayList<>();
            for (TaskRun run : session.taskRuns) {
                if (session.stateStore.isAfterExecutionTaskRun(run.getId())) {
                    afterRuns.add(run);
                }
            }
            if (hasAnyNonTerminated(afterRuns)) {
                return;
            }
            Set<String> startedIds = new HashSet<>();
            for (TaskRun run : afterRuns) {
                startedIds.add(run.getTaskId());
            }
            Task nextAfter = null;
            for (Task candidate : afterTasks) {
                if (!startedIds.contains(candidate.getId())) {
                    nextAfter = candidate;
                    break;
                }
            }
            if (nextAfter == null) {
                return;
            }
            startTask(session, nextAfter, null, null, true);
        }
    }

    /**
     * 同步非终态执行实例的顶层状态（优先保留 {@code PAUSED}，其次 {@code RETRYING}，否则 {@code RUNNING}）。
     *
     * @param session 当前工作会话
     */
    private void syncNonTerminalExecutionState(EngineSession session) {
        State.Type current = session.executionState();
        if (current == State.Type.KILLING || current == State.Type.RETRIED || isImmutableTerminal(current) || current == State.Type.FAILED) {
            return;
        }
        boolean hasPaused = session.stateStore.isManualPaused() || !session.findPausedPauseTaskRuns().isEmpty();
        if (hasPaused) {
            if (current != State.Type.PAUSED) {
                session.setExecutionState(State.Type.PAUSED);
                session.markChanged();
            }
            return;
        }
        boolean hasRetrying = false;
        boolean hasRunning = false;
        for (TaskRun run : session.taskRuns) {
            State.Type st = run.getState().getCurrent();
            if (st == State.Type.RETRYING) {
                hasRetrying = true;
            } else if (st == State.Type.RUNNING || st == State.Type.CREATED || st == State.Type.RESTARTED || st == State.Type.KILLING) {
                Task def = session.flow.findTaskByTaskIdOrNull(run.getTaskId());
                if (def == null || !isContainerTask(def)) {
                    hasRunning = true;
                }
            }
        }
        if (hasRetrying && !hasRunning) {
            if (current != State.Type.RETRYING) {
                session.setExecutionState(State.Type.RETRYING);
                session.markChanged();
            }
        } else if (current != State.Type.RUNNING) {
            session.setExecutionState(State.Type.RUNNING);
            session.markChanged();
        }
    }

    /**
     * 校验失败原位重启时目标新版本流程定义与原实例已成功步骤的结构兼容性（{@code INT-25}）。
     *
     * @param execution 原失败执行实例
     * @param targetFlow 目标新版本流程定义
     * @throws IllegalStateException 当任意已成功步骤在新版本中被移除或结构不兼容时抛出
     */
    private void validateRestartCompatibility(Execution execution, FlowWithSource targetFlow) {
        Set<String> errorAndFinallyIds = collectErrorAndFinallyTaskIds(targetFlow);
        EngineStateStore store = EngineStateStore.load(execution);
        for (TaskRun run : ListUtils.emptyOnNull(execution.getTaskRunList())) {
            if (store.isAfterExecutionTaskRun(run.getId())) {
                continue;
            }
            State.Type st = run.getState().getCurrent();
            if (st == State.Type.SUCCESS || st == State.Type.WARNING || st == State.Type.SKIPPED) {
                Task matched = targetFlow.findTaskByTaskIdOrNull(run.getTaskId());
                if (matched == null && !errorAndFinallyIds.contains(run.getTaskId())) {
                    throw new IllegalStateException(
                        "Incompatible flow revision " + targetFlow.getRevision()
                            + ": previously succeeded task '" + run.getTaskId() + "' was removed"
                    );
                }
            }
        }
    }

    /**
     * 计算指定步骤重放时需要移除的源步骤运行记录集合（保留重放点之前及未受影响已完成兄弟分支）。
     *
     * @param targetFlow 目标流程定义
     * @param sourceRuns 源实例全部步骤运行记录
     * @param targetRun 重放起始目标步骤运行记录；为 {@code null} 时表示全部重跑
     * @param sourceStore 源实例引擎内部状态
     * @return 待移除的步骤运行记录标识集合
     */
    private Set<String> computeReplayDropSet(
        FlowWithSource targetFlow,
        List<TaskRun> sourceRuns,
        @Nullable TaskRun targetRun,
        EngineStateStore sourceStore
    ) {
        Set<String> drop = new LinkedHashSet<>();
        if (targetRun == null) {
            for (TaskRun run : sourceRuns) {
                drop.add(run.getId());
            }
            return drop;
        }

        Set<String> errorAndFinallyIds = collectErrorAndFinallyTaskIds(targetFlow);
        // 1. 移除 afterExecution、errors、finally 以及原未终结步骤（INT-20）
        for (TaskRun run : sourceRuns) {
            if (sourceStore.isAfterExecutionTaskRun(run.getId())
                || errorAndFinallyIds.contains(run.getTaskId())
                || !run.getState().isTerminated()) {
                drop.add(run.getId());
            }
        }

        // 2. 移除目标步骤及其子树，并逐层向上仅移除祖先容器内受目标影响的后续/下游兄弟（绝不误删祖先容器的未受影响兄弟）
        drop.add(targetRun.getId());
        drop.addAll(collectDescendantRunIds(sourceRuns, targetRun.getId()));
        TaskRun cursor = targetRun;
        while (cursor != null) {
            String parentId = cursor.getParentTaskRunId();
            TaskRun parentRun = parentId == null ? null : findTaskRunInList(sourceRuns, parentId);
            Task parentTask = parentRun == null ? null : targetFlow.findTaskByTaskIdOrNull(parentRun.getTaskId());

            Set<String> affectedSiblingTaskIds = computeAffectedSiblingTaskIds(targetFlow, parentTask, cursor.getTaskId());
            for (TaskRun sibling : sourceRuns) {
                if (Objects.equals(parentId, sibling.getParentTaskRunId())
                    && affectedSiblingTaskIds.contains(sibling.getTaskId())) {
                    drop.add(sibling.getId());
                    drop.addAll(collectDescendantRunIds(sourceRuns, sibling.getId()));
                }
            }
            cursor = parentRun;
        }

        // 祖先容器本身需保留并由调用方重设为 RUNNING
        Set<String> ancestors = computeAncestorRunIds(sourceRuns, targetRun);
        drop.removeAll(ancestors);
        return drop;
    }

    /**
     * 计算重放目标在父作用域内需要一并重置的下游兄弟步骤标识（顺序容器为之后全部兄弟，DAG 为所有可达下游，
     * Parallel 保留其他独立已完成兄弟不变）。
     *
     * @param flow 流程定义
     * @param parentTask 父容器定义；根级为 {@code null}
     * @param pivotTaskId 目标步骤定义标识
     * @return 受影响的兄弟步骤定义标识集合
     */
    private Set<String> computeAffectedSiblingTaskIds(FlowWithSource flow, @Nullable Task parentTask, String pivotTaskId) {
        Set<String> affected = new LinkedHashSet<>();
        if (parentTask instanceof Parallel) {
            // Parallel 兄弟独立，保留未受影响已完成兄弟（INT-20）
            return affected;
        }
        if (parentTask instanceof Dag dag) {
            Map<String, List<String>> downstream = new LinkedHashMap<>();
            for (Dag.DagTask dt : ListUtils.emptyOnNull(dag.getTasks())) {
                for (String dep : ListUtils.emptyOnNull(dt.getDependsOn())) {
                    downstream.computeIfAbsent(dep, k -> new ArrayList<>()).add(dt.getTask().getId());
                }
            }
            List<String> queue = new ArrayList<>();
            queue.add(pivotTaskId);
            while (!queue.isEmpty()) {
                String current = queue.removeFirst();
                for (String next : downstream.getOrDefault(current, List.of())) {
                    if (affected.add(next)) {
                        queue.add(next);
                    }
                }
            }
            return affected;
        }

        List<Task> orderedTasks;
        if (parentTask == null) {
            orderedTasks = ListUtils.emptyOnNull(flow.getTasks());
        } else if (parentTask instanceof Sequential seq) {
            orderedTasks = ListUtils.emptyOnNull(seq.getTasks());
        } else if (parentTask instanceof If ifTask) {
            orderedTasks = containsTaskId(ifTask.getThen(), pivotTaskId)
                ? ListUtils.emptyOnNull(ifTask.getThen())
                : ListUtils.emptyOnNull(ifTask.get_else());
        } else if (parentTask instanceof Switch switchTask) {
            orderedTasks = findSwitchBranchContaining(switchTask, pivotTaskId);
        } else {
            orderedTasks = List.of();
        }
        boolean afterPivot = false;
        for (Task t : orderedTasks) {
            if (afterPivot) {
                affected.add(t.getId());
            } else if (t.getId().equals(pivotTaskId)) {
                afterPivot = true;
            }
        }
        return affected;
    }

    /**
     * 解析 {@link Loop} 的集合元素并严格保留重复元素与原始顺序（{@code CTL-12}）。
     *
     * @param session 当前工作会话
     * @param loop 集合循环定义
     * @param loopRun 循环运行记录
     * @return 按原始顺序排列的元素描述列表（每项含 {@code index}/{@code key}/{@code value}）
     * @throws IllegalVariableEvaluationException 当集合渲染或解析失败时抛出
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> resolveLoopItemsPreservingDuplicates(
        EngineSession session,
        Loop loop,
        TaskRun loopRun
    ) throws IllegalVariableEvaluationException {
        Map<String, Object> ctx = session.buildExpressionContext(loop, loopRun, null);
        Object rawValues = loop.getValues();
        List<Map<String, Object>> result = new ArrayList<>();

        if (rawValues instanceof String strVal) {
            String rendered = evaluator.renderString(strVal, ctx);
            try {
                com.fasterxml.jackson.databind.JsonNode node = JacksonMapper.ofJson(true).readTree(rendered);
                if (node != null && node.isArray()) {
                    int idx = 0;
                    for (com.fasterxml.jackson.databind.JsonNode itemNode : node) {
                        if (itemNode == null || itemNode.isNull()) {
                            throw new IllegalVariableEvaluationException("Null element in Loop values");
                        }
                        String val = itemNode.isTextual() ? itemNode.asText() : itemNode.toString();
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("index", idx++);
                        entry.put("value", val);
                        result.add(entry);
                    }
                    return result;
                }
                if (node != null && node.isObject()) {
                    Map<String, Object> mapValues = JacksonMapper.ofJson(true).convertValue(node, JacksonMapper.MAP_TYPE_REFERENCE);
                    int idx = 0;
                    for (Map.Entry<String, Object> mapEntry : mapValues.entrySet()) {
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("index", idx++);
                        entry.put("key", mapEntry.getKey());
                        entry.put("value", renderLoopElementValue(mapEntry.getValue(), ctx));
                        result.add(entry);
                    }
                    return result;
                }
                throw new IllegalVariableEvaluationException("Loop values must render to JSON array or object, got: " + rendered);
            } catch (IllegalVariableEvaluationException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalVariableEvaluationException("Failed to parse Loop values: " + rendered, e);
            }
        }
        if (rawValues instanceof List<?> listVal) {
            int idx = 0;
            for (Object element : listVal) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("index", idx++);
                entry.put("value", renderLoopElementValue(element, ctx));
                result.add(entry);
            }
            return result;
        }
        if (rawValues instanceof Map<?, ?> mapVal) {
            int idx = 0;
            for (Map.Entry<String, Object> mapEntry : ((Map<String, Object>) mapVal).entrySet()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("index", idx++);
                entry.put("key", mapEntry.getKey());
                entry.put("value", renderLoopElementValue(mapEntry.getValue(), ctx));
                result.add(entry);
            }
            return result;
        }
        throw new IllegalVariableEvaluationException("Unsupported Loop values type: " + (rawValues == null ? "null" : rawValues.getClass()));
    }

    /**
     * 渲染 {@link Loop} 集合中的单个元素为字符串值。
     *
     * @param element 原始元素值
     * @param ctx 表达式上下文
     * @return 字符串值
     * @throws IllegalVariableEvaluationException 当元素为空或渲染失败时抛出
     */
    @SuppressWarnings("unchecked")
    private String renderLoopElementValue(Object element, Map<String, Object> ctx)
        throws IllegalVariableEvaluationException {
        if (element == null) {
            throw new IllegalVariableEvaluationException("Null element in Loop values");
        }
        if (element instanceof String s) {
            return evaluator.renderString(s, ctx);
        }
        if (element instanceof Number || element instanceof Boolean) {
            return String.valueOf(element);
        }
        if (element instanceof Map<?, ?> m) {
            try {
                return JacksonMapper.ofJson().writeValueAsString(evaluator.renderMap((Map<String, Object>) m, ctx));
            } catch (Exception e) {
                throw new IllegalVariableEvaluationException(e);
            }
        }
        try {
            return JacksonMapper.ofJson().writeValueAsString(element);
        } catch (Exception e) {
            throw new IllegalVariableEvaluationException(e);
        }
    }

    /**
     * 构造下一层循环子执行的 {@link LoopRunMeta}（若父执行本身是循环子执行则压栈保留祖先，支持 3 层及以上嵌套）。
     *
     * @param session 当前工作会话
     * @param loopTaskId 循环步骤定义标识
     * @param loopTaskRunId 循环父步骤运行记录标识
     * @param index 当前迭代下标
     * @param key 当前迭代键（Map 模式非空）
     * @param value 当前迭代值
     * @return 新的 {@link LoopRunMeta}
     */
    private LoopRunMeta buildChildLoopRunMeta(
        EngineSession session,
        String loopTaskId,
        String loopTaskRunId,
        int index,
        @Nullable String key,
        @Nullable String value
    ) {
        LoopRunMeta parentMeta = session.initialEnvelope.loopRun();
        if (parentMeta != null) {
            return parentMeta.pushChild(session.executionId(), loopTaskId, loopTaskRunId, index, key, value);
        }
        return LoopRunMeta.from(session.executionId(), loopTaskId, loopTaskRunId, index, key, value, List.of());
    }

    /**
     * 容器自身求值出错时直接收敛失败（遵循 {@code allowFailure} 与 {@code allowWarning}）。
     *
     * @param session 当前工作会话
     * @param task 容器任务定义
     * @param containerRun 容器运行记录
     * @param reason 错误原因
     * @return 始终返回 {@code true}
     */
    private boolean failContainerDirectly(EngineSession session, Task task, TaskRun containerRun, String reason) {
        LOG.warn("Container task '{}' on execution '{}' failed: {}", task.getId(), session.executionId(), reason);
        State.Type target = task.isAllowFailure()
            ? (task.isAllowWarning() ? State.Type.SUCCESS : State.Type.WARNING)
            : State.Type.FAILED;
        session.replaceTaskRun(updateTaskRunState(containerRun, target, session.now));
        session.markChanged();
        return true;
    }

    /**
     * 渲染 {@link Pause} 的超时处置行为（默认 {@link Pause.Behavior#RESUME}）。
     *
     * @param session 当前工作会话
     * @param pauseTask 暂停步骤定义
     * @param taskRun 运行记录
     * @return 超时处置行为枚举
     */
    private Pause.Behavior renderPauseBehavior(EngineSession session, Pause pauseTask, TaskRun taskRun) {
        if (pauseTask.getBehavior() == null) {
            return Pause.Behavior.RESUME;
        }
        try {
            Map<String, Object> ctx = session.buildExpressionContext(pauseTask, taskRun, null);
            return evaluator.renderProperty(pauseTask.getBehavior(), ctx, Pause.Behavior.class)
                .orElse(Pause.Behavior.RESUME);
        } catch (IllegalVariableEvaluationException e) {
            return Pause.Behavior.FAIL;
        }
    }

    /**
     * 计算 DAG 中所有直接或间接依赖已失败/已取消/已终止节点的受阻断下游步骤集合（{@code CMB-25}）。
     *
     * @param dependsOnMap 依赖图邻接表（任务 -> 前置依赖列表）
     * @param runByTaskId 当前已创建的步骤运行记录索引
     * @return 应阻断启动的步骤定义标识集合
     */
    private static Set<String> computeBlockedDagTasks(
        Map<String, List<String>> dependsOnMap,
        Map<String, TaskRun> runByTaskId
    ) {
        Set<String> blocked = new LinkedHashSet<>();
        boolean added = true;
        while (added) {
            added = false;
            for (Map.Entry<String, List<String>> entry : dependsOnMap.entrySet()) {
                String taskId = entry.getKey();
                if (blocked.contains(taskId)) {
                    continue;
                }
                for (String depId : entry.getValue()) {
                    TaskRun depRun = runByTaskId.get(depId);
                    boolean depFailed = depRun != null && depRun.getState().getCurrent().isTerminatedInError();
                    if (depFailed || blocked.contains(depId)) {
                        blocked.add(taskId);
                        added = true;
                        break;
                    }
                }
            }
        }
        return blocked;
    }

    /**
     * 检查 DAG 节点的全部前置依赖是否均已到达非失败终态。
     *
     * @param deps 前置依赖标识列表
     * @param runByTaskId 当前已创建的步骤运行记录索引
     * @return 全部前置依赖均已非失败终结返回 {@code true}
     */
    private static boolean areDagDependenciesSucceeded(List<String> deps, Map<String, TaskRun> runByTaskId) {
        if (deps == null || deps.isEmpty()) {
            return true;
        }
        for (String depId : deps) {
            TaskRun depRun = runByTaskId.get(depId);
            if (depRun == null || !depRun.getState().isTerminatedNoFail()) {
                return false;
            }
        }
        return true;
    }

    /**
     * 计算作用域最终收敛状态（兜底 {@code errors}/{@code finally} 成功绝不掩盖主步骤失败，{@code CMB-30}）。
     *
     * @param normalRuns 主步骤运行记录列表
     * @param errorRuns 异常块运行记录列表
     * @param finallyRuns 收尾块运行记录列表
     * @param forcedBaseState 预置基础状态（可为 {@code null}）
     * @param allowFailure 是否开启允许失败
     * @param allowWarning 是否开启允许告警
     * @return 作用域最终状态
     */
    private static State.Type computeScopeTerminalState(
        List<TaskRun> normalRuns,
        List<TaskRun> errorRuns,
        List<TaskRun> finallyRuns,
        @Nullable State.Type forcedBaseState,
        boolean allowFailure,
        boolean allowWarning
    ) {
        boolean anyFailed = forcedBaseState == State.Type.FAILED
            || hasFailedTerminated(normalRuns)
            || hasFailedTerminated(errorRuns)
            || hasFailedTerminated(finallyRuns);
        if (anyFailed) {
            if (allowFailure) {
                return allowWarning ? State.Type.SUCCESS : State.Type.WARNING;
            }
            return State.Type.FAILED;
        }
        boolean anyWarning = forcedBaseState == State.Type.WARNING
            || hasWarningTerminated(normalRuns)
            || hasWarningTerminated(errorRuns)
            || hasWarningTerminated(finallyRuns);
        if (anyWarning) {
            return allowWarning ? State.Type.SUCCESS : State.Type.WARNING;
        }
        if (forcedBaseState != null && forcedBaseState.isTerminated()) {
            return forcedBaseState;
        }
        return State.Type.SUCCESS;
    }

    /**
     * 判断步骤是否开启了允许失败（自身或直接/间接位于 {@link AllowFailure} 容器下）。
     *
     * @param session 当前工作会话
     * @param task 步骤定义
     * @param taskRun 步骤运行记录
     * @return 允许失败返回 {@code true}
     */
    private static boolean isAllowedFailure(EngineSession session, Task task, TaskRun taskRun) {
        if (task.isAllowFailure()) {
            return true;
        }
        String parentId = taskRun.getParentTaskRunId();
        while (parentId != null) {
            TaskRun parent = session.findTaskRun(parentId);
            if (parent == null) {
                break;
            }
            Task parentTask = session.flow.findTaskByTaskIdOrNull(parent.getTaskId());
            if (parentTask instanceof AllowFailure) {
                return true;
            }
            parentId = parent.getParentTaskRunId();
        }
        return false;
    }

    /**
     * 判断步骤是否同时开启了允许告警。
     *
     * @param session 当前工作会话
     * @param task 步骤定义
     * @param taskRun 步骤运行记录
     * @return 允许告警返回 {@code true}
     */
    private static boolean isAllowedWarning(EngineSession session, Task task, TaskRun taskRun) {
        if (task.isAllowWarning()) {
            return true;
        }
        String parentId = taskRun.getParentTaskRunId();
        while (parentId != null) {
            TaskRun parent = session.findTaskRun(parentId);
            if (parent == null) {
                break;
            }
            Task parentTask = session.flow.findTaskByTaskIdOrNull(parent.getTaskId());
            if (parentTask instanceof AllowFailure && parentTask.isAllowWarning()) {
                return true;
            }
            parentId = parent.getParentTaskRunId();
        }
        return false;
    }

    /**
     * 查找包含指定步骤的最近已进入中断收敛模式的 {@code Parallel}/{@code Dag} 容器目标状态。
     *
     * @param session 当前工作会话
     * @param taskRun 步骤运行记录
     * @return 中断目标状态；无则返回 {@code null}
     */
    private static State.Type findEnclosingInterruptTarget(EngineSession session, TaskRun taskRun) {
        String parentId = taskRun.getParentTaskRunId();
        while (parentId != null) {
            State.Type target = session.stateStore.containerInterruptTarget(parentId);
            if (target != null) {
                return target;
            }
            TaskRun parent = session.findTaskRun(parentId);
            parentId = parent == null ? null : parent.getParentTaskRunId();
        }
        return null;
    }

    /**
     * 判断实例内是否还存在尚未终结的非容器步骤（在途 Worker、在途同步 Subflow 或运行中 Loop 子执行）。
     *
     * @param session 当前工作会话
     * @return 仍有在途非容器步骤返回 {@code true}
     */
    private static boolean hasAnyInFlightNonContainer(EngineSession session) {
        for (TaskRun run : session.taskRuns) {
            if (run.getState().isTerminated() || session.stateStore.isAfterExecutionTaskRun(run.getId())) {
                continue;
            }
            Task task = session.flow.findTaskByTaskIdOrNull(run.getTaskId());
            if (task instanceof Loop) {
                if (!getOrCreateMap(session.stateStore.findTaskState(run.getId()), "running").isEmpty()) {
                    return true;
                }
            } else if (task == null || !isContainerTask(task)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 将实例内所有尚未终结的容器步骤统一收敛为指定终态，保证全局不变式 #1（终态树一致）。
     *
     * @param session 当前工作会话
     * @param terminalState 目标终态
     */
    private static void terminateRemainingContainers(EngineSession session, State.Type terminalState) {
        for (TaskRun run : new ArrayList<>(session.taskRuns)) {
            if (!run.getState().isTerminated() && !session.stateStore.isAfterExecutionTaskRun(run.getId())) {
                session.replaceTaskRun(updateTaskRunState(run, terminalState, session.now));
            }
        }
    }

    /**
     * 从引擎扩展状态中收集当前记录的全部未终结 {@code Subflow}/{@code Loop} 子执行编号。
     *
     * @param session 当前工作会话
     * @return 未终结子执行编号列表
     */
    private static List<String> collectOpenChildExecutionsFromState(EngineSession session) {
        List<String> result = new ArrayList<>();
        for (TaskRun run : session.taskRuns) {
            if (run.getState().isTerminated()) {
                continue;
            }
            Task task = session.flow.findTaskByTaskIdOrNull(run.getTaskId());
            if (task instanceof Subflow) {
                Object childId = session.stateStore.findTaskState(run.getId()).get("childExecutionId");
                if (childId != null) {
                    result.add(String.valueOf(childId));
                }
            } else if (task instanceof Loop) {
                result.addAll(getOrCreateMap(session.stateStore.findTaskState(run.getId()), "running").keySet());
            }
        }
        return result;
    }

    /**
     * 判断给定状态是否属于绝对不可变终态（{@code SUCCESS}/{@code WARNING}/{@code KILLED}/{@code CANCELLED}）。
     *
     * @param state 待判断状态
     * @return 属于绝对不可变终态返回 {@code true}
     */
    private static boolean isImmutableTerminal(State.Type state) {
        return state == State.Type.SUCCESS
            || state == State.Type.WARNING
            || state == State.Type.KILLED
            || state == State.Type.CANCELLED;
    }

    /**
     * 判断当前折叠是否需要因全局中断或终结而提前跳出本轮子步骤扫描。
     *
     * @param session 当前工作会话
     * @return 需要跳出返回 {@code true}
     */
    private static boolean shouldAbortFolding(EngineSession session) {
        State.Type st = session.executionState();
        return st == State.Type.KILLING
            || st == State.Type.RETRIED
            || session.stateStore.pendingExitState() != null
            || isImmutableTerminal(st)
            || st == State.Type.FAILED;
    }

    /**
     * 判断步骤是否为容器型任务（不含 {@code Subflow}）。
     *
     * @param task 步骤定义
     * @return 为容器任务返回 {@code true}
     */
    private static boolean isContainerTask(Task task) {
        return task instanceof FlowableTask<?>;
    }

    /**
     * 判断步骤是否为状态机内纯内存直接折叠的内置轻量叶子任务。
     *
     * @param task 步骤定义
     * @return 为内联叶子返回 {@code true}
     */
    private static boolean isInlineLeafTask(Task task) {
        return task instanceof SetVariables
            || task instanceof UnsetVariables
            || task instanceof Labels
            || task instanceof Assert
            || task instanceof Fail
            || task instanceof Return
            || task instanceof Log
            || task instanceof OutputValues
            || task instanceof Exit;
    }

    /**
     * 渲染 {@link Labels} 步骤声明的标签载荷为键值映射。
     *
     * @param rawLabels 原始标签配置（String JSON / List / Map）
     * @param ctx 表达式上下文
     * @return 渲染后的标签键值映射
     * @throws Exception 解析或渲染失败时抛出
     */
    @SuppressWarnings("unchecked")
    private Map<String, String> renderLabelsPayload(Object rawLabels, Map<String, Object> ctx) throws Exception {
        Map<String, String> result = new LinkedHashMap<>();
        if (rawLabels instanceof String str) {
            String rendered = evaluator.renderString(str, ctx);
            Map<String, Object> parsed = JacksonMapper.ofJson().readValue(rendered, JacksonMapper.MAP_TYPE_REFERENCE);
            for (Map.Entry<String, Object> e : parsed.entrySet()) {
                result.put(e.getKey(), e.getValue() == null ? "" : String.valueOf(e.getValue()));
            }
            return result;
        }
        if (rawLabels instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> entry) {
                    String k = evaluator.renderString(String.valueOf(entry.get("key")), ctx);
                    String v = evaluator.renderString(String.valueOf(entry.get("value")), ctx);
                    result.put(k, v);
                } else if (item instanceof Label label) {
                    result.put(evaluator.renderString(label.key(), ctx), evaluator.renderString(label.value(), ctx));
                }
            }
            return result;
        }
        if (rawLabels instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String k = evaluator.renderString(String.valueOf(entry.getKey()), ctx);
                String v = evaluator.renderString(entry.getValue() == null ? "" : String.valueOf(entry.getValue()), ctx);
                result.put(k, v);
            }
            return result;
        }
        throw new IllegalArgumentException("Unsupported labels payload type: " + (rawLabels == null ? "null" : rawLabels.getClass()));
    }

    /**
     * 输出动态日志至宿主 slf4j 日志通道（{@code RUN-14}）。
     *
     * @param level 日志级别
     * @param message 已渲染日志消息
     */
    private static void emitHostLog(Level level, String message) {
        switch (level) {
            case TRACE -> LOG.trace("{}", message);
            case DEBUG -> LOG.debug("{}", message);
            case INFO -> LOG.info("{}", message);
            case WARN -> LOG.warn("{}", message);
            case ERROR -> LOG.error("{}", message);
        }
    }

    /**
     * 收集流程内所有 {@code errors} 和 {@code finally} 块下的步骤定义标识。
     *
     * @param flow 流程定义
     * @return 错误与收尾步骤定义标识集合
     */
    private static Set<String> collectErrorAndFinallyTaskIds(FlowWithSource flow) {
        Set<String> ids = new HashSet<>();
        for (Task t : ListUtils.emptyOnNull(flow.allErrorsWithChildren())) {
            collectTaskSubtreeIds(t, ids);
        }
        for (Task t : ListUtils.emptyOnNull(flow.allFinallyWithChildren())) {
            collectTaskSubtreeIds(t, ids);
        }
        return ids;
    }

    /**
     * 递归收集任务及其全部子任务的步骤标识。
     *
     * @param task 任务节点
     * @param target 目标标识集合
     */
    private static void collectTaskSubtreeIds(Task task, Set<String> target) {
        if (task == null) {
            return;
        }
        target.add(task.getId());
        if (task instanceof FlowableTask<?> flowable) {
            for (Task child : ListUtils.emptyOnNull(flowable.allChildTasks())) {
                collectTaskSubtreeIds(child, target);
            }
        }
    }

    /**
     * 收集指定运行记录的全部祖先运行记录标识（不含自身）。
     *
     * @param allRuns 全部步骤运行记录
     * @param target 目标运行记录；允许为 {@code null}
     * @return 祖先运行记录标识集合
     */
    private static Set<String> computeAncestorRunIds(List<TaskRun> allRuns, @Nullable TaskRun target) {
        Set<String> ancestors = new LinkedHashSet<>();
        if (target == null) {
            return ancestors;
        }
        String parentId = target.getParentTaskRunId();
        while (parentId != null) {
            ancestors.add(parentId);
            TaskRun parent = findTaskRunInList(allRuns, parentId);
            parentId = parent == null ? null : parent.getParentTaskRunId();
        }
        return ancestors;
    }

    /**
     * 收集指定父运行记录的全部后代运行记录标识（不含自身）。
     *
     * @param allRuns 全部步骤运行记录
     * @param rootRunId 父运行记录标识
     * @return 全部后代运行记录标识集合
     */
    private static Set<String> collectDescendantRunIds(List<TaskRun> allRuns, String rootRunId) {
        Set<String> descendants = new LinkedHashSet<>();
        boolean added = true;
        while (added) {
            added = false;
            for (TaskRun run : allRuns) {
                if (descendants.contains(run.getId())) {
                    continue;
                }
                if (rootRunId.equals(run.getParentTaskRunId()) || descendants.contains(run.getParentTaskRunId())) {
                    descendants.add(run.getId());
                    added = true;
                }
            }
        }
        return descendants;
    }

    /**
     * 判断指定容器下是否仍有任意未终结后代步骤。
     *
     * @param session 当前工作会话
     * @param containerRunId 容器运行记录标识
     * @return 存在未终结后代返回 {@code true}
     */
    private static boolean hasAnyNonTerminatedDescendant(EngineSession session, String containerRunId) {
        Set<String> descendants = collectDescendantRunIds(session.taskRuns, containerRunId);
        for (TaskRun run : session.taskRuns) {
            if (descendants.contains(run.getId()) && !run.getState().isTerminated()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 查找指定父容器下属于给定任务定义集合的全部直接子运行记录。
     *
     * @param session 当前工作会话
     * @param parentId 父容器运行记录标识；根级为 {@code null}
     * @param tasks 任务定义列表
     * @return 匹配的直接子运行记录列表
     */
    private static List<TaskRun> findDirectChildRunsForTasks(
        EngineSession session,
        @Nullable String parentId,
        List<Task> tasks
    ) {
        if (tasks == null || tasks.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> taskIds = new HashSet<>();
        for (Task task : tasks) {
            taskIds.add(task.getId());
        }
        List<TaskRun> matched = new ArrayList<>();
        for (TaskRun run : session.taskRuns) {
            if (Objects.equals(parentId, run.getParentTaskRunId())
                && taskIds.contains(run.getTaskId())
                && !session.stateStore.isAfterExecutionTaskRun(run.getId())) {
                matched.add(run);
            }
        }
        return matched;
    }

    /**
     * 查找指定父容器及特定轮次下属于给定任务定义集合的直接子运行记录。
     *
     * @param session 当前工作会话
     * @param parentId 父容器运行记录标识
     * @param tasks 任务定义列表
     * @param iteration 轮次编号
     * @return 匹配的直接子运行记录列表
     */
    private static List<TaskRun> findDirectChildRunsForTasksAndIteration(
        EngineSession session,
        String parentId,
        List<Task> tasks,
        int iteration
    ) {
        List<TaskRun> all = findDirectChildRunsForTasks(session, parentId, tasks);
        List<TaskRun> filtered = new ArrayList<>();
        for (TaskRun run : all) {
            if (Objects.equals(iteration, run.getIteration())) {
                filtered.add(run);
            }
        }
        return filtered;
    }

    /**
     * 查找指定父容器下的全部直接子运行记录。
     *
     * @param session 当前工作会话
     * @param parentId 父容器运行记录标识
     * @return 直接子运行记录列表
     */
    private static List<TaskRun> findDirectChildRuns(EngineSession session, String parentId) {
        List<TaskRun> matched = new ArrayList<>();
        for (TaskRun run : session.taskRuns) {
            if (Objects.equals(parentId, run.getParentTaskRunId())) {
                matched.add(run);
            }
        }
        return matched;
    }

    /**
     * 查找指定父容器下匹配特定步骤定义标识的最新直接子运行记录。
     *
     * @param session 当前工作会话
     * @param parentId 父容器运行记录标识
     * @param taskId 步骤定义标识
     * @return 最新匹配的运行记录；不存在时返回 {@code null}
     */
    private static TaskRun findLatestDirectChildRunByTaskId(EngineSession session, String parentId, String taskId) {
        for (int i = session.taskRuns.size() - 1; i >= 0; i--) {
            TaskRun run = session.taskRuns.get(i);
            if (Objects.equals(parentId, run.getParentTaskRunId()) && taskId.equals(run.getTaskId())) {
                return run;
            }
        }
        return null;
    }

    /**
     * 判断顺序任务列表是否全部启动且全部进入终态。
     *
     * @param tasks 任务定义列表
     * @param runs 已存在的运行记录列表
     * @return 全部完成返回 {@code true}
     */
    private static boolean isTaskListCompleted(List<Task> tasks, List<TaskRun> runs) {
        if (tasks.isEmpty()) {
            return true;
        }
        Map<String, TaskRun> latestByTaskId = new LinkedHashMap<>();
        for (TaskRun run : runs) {
            latestByTaskId.put(run.getTaskId(), run);
        }
        for (Task task : tasks) {
            TaskRun run = latestByTaskId.get(task.getId());
            if (run == null || !run.getState().isTerminated()) {
                return false;
            }
        }
        return true;
    }

    /**
     * 判断给定运行记录列表中是否存在未终结记录。
     *
     * @param runs 运行记录列表
     * @return 存在未终结记录返回 {@code true}
     */
    private static boolean hasAnyNonTerminated(List<TaskRun> runs) {
        for (TaskRun run : runs) {
            if (!run.getState().isTerminated()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断给定运行记录列表中是否存在已终结的失败/取消/终止错误记录。
     *
     * @param runs 运行记录列表
     * @return 存在错误终态返回 {@code true}
     */
    private static boolean hasFailedTerminated(List<TaskRun> runs) {
        for (TaskRun run : runs) {
            if (run.getState().getCurrent().isTerminatedInError()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断给定运行记录列表中是否存在 {@code WARNING} 终态记录。
     *
     * @param runs 运行记录列表
     * @return 存在告警终态返回 {@code true}
     */
    private static boolean hasWarningTerminated(List<TaskRun> runs) {
        for (TaskRun run : runs) {
            if (run.getState().getCurrent() == State.Type.WARNING) {
                return true;
            }
        }
        return false;
    }

    /**
     * 创建新的 {@link TaskRun}，使用 {@link StringUtil#newId()} 与可控 UTC 毫秒时间戳。
     *
     * @param session 当前工作会话
     * @param task 步骤定义
     * @param parentRun 父容器运行记录；允许为 {@code null}
     * @param iteration 可选轮次编号
     * @param initialState 初始状态
     * @return 新创建的 {@link TaskRun}
     */
    private static TaskRun createTaskRun(
        EngineSession session,
        Task task,
        @Nullable TaskRun parentRun,
        @Nullable Integer iteration,
        State.Type initialState
    ) {
        return TaskRun.builder()
            .tenantId(session.tenantId())
            .id(StringUtil.newId())
            .executionId(session.executionId())
            .flowId(session.flow.getId())
            .taskId(task.getId())
            .parentTaskRunId(parentRun == null ? null : parentRun.getId())
            .iteration(iteration)
            .state(createState(initialState, session.now))
            .build();
    }

    /**
     * 使用可控 UTC 毫秒时间戳创建包含单条历史轨迹的 {@link State}。
     *
     * @param type 状态枚举
     * @param nowMillis UTC 毫秒时间戳
     * @return 新的 {@link State} 实例
     */
    private static State createState(State.Type type, long nowMillis) {
        List<State.History> histories = new ArrayList<>(1);
        histories.add(new State.History(type, Instant.ofEpochMilli(nowMillis)));
        return new State(type, histories);
    }

    /**
     * 使用严格单调非递减的 UTC 毫秒时间戳将旧 {@link State} 推进至目标状态（保障全局不变式 #2）。
     *
     * @param prev 原状态；不能为 {@code null}
     * @param next 目标状态；不能为 {@code null}
     * @param nowMillis 当前 UTC 毫秒时间戳
     * @return 推进后的新 {@link State}（若状态未变则返回原实例）
     */
    private static State transitionState(State prev, State.Type next, long nowMillis) {
        if (prev.getCurrent() == next) {
            return prev;
        }
        List<State.History> histories = new ArrayList<>(prev.getHistories());
        long lastMillis = histories.isEmpty() ? nowMillis : histories.getLast().getDate().toEpochMilli();
        long monotonicMillis = Math.max(nowMillis, lastMillis);
        histories.add(new State.History(next, Instant.ofEpochMilli(monotonicMillis)));
        return new State(next, histories);
    }

    /**
     * 返回推进状态后的 {@link TaskRun} 副本。
     *
     * @param taskRun 原步骤运行记录
     * @param next 目标状态
     * @param nowMillis 当前 UTC 毫秒时间戳
     * @return 更新状态后的新 {@link TaskRun}
     */
    private static TaskRun updateTaskRunState(TaskRun taskRun, State.Type next, long nowMillis) {
        return taskRun.toBuilder()
            .state(transitionState(taskRun.getState(), next, nowMillis))
            .build();
    }

    /**
     * 为步骤运行记录追加一条新的 {@code RUNNING} 尝试记录（用于首次执行与重试执行）。
     *
     * @param taskRun 原步骤运行记录
     * @param nowMillis 当前 UTC 毫秒时间戳
     * @return 追加新尝试并置 {@code RUNNING} 的 {@link TaskRun}
     */
    private static TaskRun startNewAttempt(TaskRun taskRun, long nowMillis) {
        List<TaskRunAttempt> attempts = taskRun.getAttempts() == null
            ? new ArrayList<>(1)
            : new ArrayList<>(taskRun.getAttempts());
        attempts.add(TaskRunAttempt.builder().state(createState(State.Type.RUNNING, nowMillis)).build());
        return taskRun.toBuilder()
            .attempts(attempts)
            .state(transitionState(taskRun.getState(), State.Type.RUNNING, nowMillis))
            .build();
    }

    /**
     * 将步骤运行记录及其最后一条尝试记录同时推进至目标结果状态。
     *
     * @param taskRun 原步骤运行记录
     * @param outcome 目标结果状态
     * @param nowMillis 当前 UTC 毫秒时间戳
     * @return 更新后的 {@link TaskRun}
     */
    private static TaskRun finishAttempt(TaskRun taskRun, State.Type outcome, long nowMillis) {
        List<TaskRunAttempt> attempts = taskRun.getAttempts() == null
            ? new ArrayList<>(1)
            : new ArrayList<>(taskRun.getAttempts());
        if (attempts.isEmpty()) {
            attempts.add(TaskRunAttempt.builder().state(createState(outcome, nowMillis)).build());
        } else {
            TaskRunAttempt last = attempts.getLast();
            TaskRunAttempt updatedLast = TaskRunAttempt.builder()
                .state(transitionState(last.getState(), outcome, nowMillis))
                .workerId(last.getWorkerId())
                .logFile(last.getLogFile())
                .build();
            attempts.set(attempts.size() - 1, updatedLast);
        }
        return taskRun.toBuilder()
            .attempts(attempts)
            .state(transitionState(taskRun.getState(), outcome, nowMillis))
            .build();
    }

    /**
     * 在给定列表中按标识查找 {@link TaskRun}。
     *
     * @param runs 运行记录列表
     * @param id 目标运行记录标识
     * @return 匹配的运行记录；不存在时返回 {@code null}
     */
    private static TaskRun findTaskRunInList(List<TaskRun> runs, String id) {
        for (TaskRun run : runs) {
            if (id.equals(run.getId())) {
                return run;
            }
        }
        return null;
    }

    /**
     * 判断任务列表中是否包含指定步骤标识。
     *
     * @param tasks 任务列表
     * @param taskId 步骤标识
     * @return 包含返回 {@code true}
     */
    private static boolean containsTaskId(@Nullable List<Task> tasks, String taskId) {
        if (tasks == null) {
            return false;
        }
        for (Task t : tasks) {
            if (taskId.equals(t.getId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 查找 {@link Switch} 中包含指定步骤标识的分支任务列表。
     *
     * @param switchTask 多路分支定义
     * @param taskId 步骤标识
     * @return 命中的分支任务列表；未命中返回空列表
     */
    private static List<Task> findSwitchBranchContaining(Switch switchTask, String taskId) {
        for (List<Task> branch : MapUtils.emptyOnNull(switchTask.getCases()).values()) {
            if (containsTaskId(branch, taskId)) {
                return ListUtils.emptyOnNull(branch);
            }
        }
        if (containsTaskId(switchTask.getDefaults(), taskId)) {
            return ListUtils.emptyOnNull(switchTask.getDefaults());
        }
        return List.of();
    }

    /**
     * 按点分路径从可变嵌套映射中移除变量键（供 {@link UnsetVariables} 使用）。
     *
     * @param vars 变量映射
     * @param key 点分键路径
     * @param ignoreMissing 缺失时是否忽略
     */
    @SuppressWarnings("unchecked")
    private static void removeDottedKey(Map<String, Object> vars, String key, boolean ignoreMissing) {
        int dot = key.indexOf('.');
        if (dot >= 0) {
            String prefix = key.substring(0, dot);
            String suffix = key.substring(dot + 1);
            Object child = vars.get(prefix);
            if (!(child instanceof Map<?, ?>)) {
                if (!ignoreMissing) {
                    throw new IllegalArgumentException("Variable '" + key + "' not found and ignoreMissing is false");
                }
                return;
            }
            removeDottedKey((Map<String, Object>) child, suffix, ignoreMissing);
        } else {
            if (!ignoreMissing && !vars.containsKey(key)) {
                throw new IllegalArgumentException("Variable '" + key + "' not found and ignoreMissing is false");
            }
            vars.remove(key);
        }
    }

    /**
     * 深拷贝嵌套 Map 以便安全执行变量删除而不影响原快照。
     *
     * @param source 原映射
     * @return 可变深拷贝映射
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopyMap(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> nested) {
                copy.put(entry.getKey(), deepCopyMap((Map<String, Object>) nested));
            } else {
                copy.put(entry.getKey(), entry.getValue());
            }
        }
        return copy;
    }

    /**
     * 从扩展状态映射中获取或初始化子映射。
     *
     * @param map 父映射
     * @param key 子映射键名
     * @return 可变子映射
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> getOrCreateMap(Map<String, Object> map, String key) {
        Object existing = map.get(key);
        if (existing instanceof Map<?, ?> m) {
            Map<String, Object> mutable = m instanceof LinkedHashMap<?, ?> ? (Map<String, Object>) m : new LinkedHashMap<>((Map<String, Object>) m);
            map.put(key, mutable);
            return mutable;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        map.put(key, created);
        return created;
    }

    /**
     * 从扩展状态映射读取元素为 Map 的列表。
     *
     * @param map 父映射
     * @param key 列表键名
     * @return 元素映射列表
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> getListOfMaps(Map<String, Object> map, String key) {
        Object existing = map.get(key);
        if (!(existing instanceof List<?> list)) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                result.add((Map<String, Object>) m);
            }
        }
        return result;
    }

    /**
     * 安全转换对象为整数，失败时返回默认值。
     *
     * @param value 原始值
     * @param fallback 默认值
     * @return 整数值
     */
    private static int asInt(Object value, int fallback) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * 安全转换对象为长整型，失败时返回默认值。
     *
     * @param value 原始值
     * @param fallback 默认值
     * @return 长整型值
     */
    private static long asLong(Object value, long fallback) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value == null) {
            return fallback;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * 作用域单步推进返回结果。
     */
    private static class ScopeProgress {
        private boolean progressed;
        private State.Type terminalState;

        /**
         * 构造作用域推进结果。
         *
         * @param progressed 是否产生推进
         * @param terminalState 收敛终态；未收敛为 {@code null}
         */
        private ScopeProgress(boolean progressed, State.Type terminalState) {
            this.progressed = progressed;
            this.terminalState = terminalState;
        }

        /**
         * 构造未终结的推进结果。
         *
         * @param progressed 是否产生推进
         * @return 推进结果
         */
        private static ScopeProgress progressed(boolean progressed) {
            return new ScopeProgress(progressed, null);
        }

        /**
         * 构造已终结的推进结果。
         *
         * @param terminalState 收敛终态
         * @return 终结结果
         */
        private static ScopeProgress terminated(State.Type terminalState) {
            return new ScopeProgress(true, terminalState);
        }
    }

    /**
     * 单次状态机推进或控制操作的工作上下文，隔离可变工作副本与原输入信封。
     */
    private class EngineSession {
        private ExecutionEnvelope initialEnvelope;
        private FlowWithSource flow;
        private Execution execution;
        private List<TaskRun> taskRuns;
        private EngineStateStore stateStore;
        private Map<String, Map<String, Object>> mergedOutputs;
        private List<OutboundAction> outboundActions;
        private List<ChildExecutionSpec> childExecutions;
        private Long queuedSeq;
        private Long endDate;
        private Map<String, Object> outputs;
        private long now;
        private boolean changed;
        private boolean terminalReached;

        /**
         * 初始化纯内存推进工作会话。
         *
         * @param initialEnvelope 原始持久化信封
         * @param flow 流程定义
         * @param persistedOutputs 外部持久化的步骤产出；允许为 {@code null}
         * @param now 当前 UTC 毫秒时间戳
         */
        private EngineSession(
            ExecutionEnvelope initialEnvelope,
            FlowWithSource flow,
            @Nullable Map<String, Map<String, Object>> persistedOutputs,
            long now
        ) {
            this.initialEnvelope = initialEnvelope;
            this.flow = flow;
            this.execution = initialEnvelope.execution();
            this.taskRuns = new ArrayList<>(ListUtils.emptyOnNull(this.execution.getTaskRunList()));
            this.stateStore = EngineStateStore.load(this.execution);
            this.mergedOutputs = new LinkedHashMap<>();
            if (persistedOutputs != null) {
                for (Map.Entry<String, Map<String, Object>> entry : persistedOutputs.entrySet()) {
                    this.mergedOutputs.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
                }
            }
            for (Map.Entry<String, Map<String, Object>> entry : this.stateStore.inlineOutputs().entrySet()) {
                this.mergedOutputs.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
            }
            this.outboundActions = new ArrayList<>();
            this.childExecutions = new ArrayList<>();
            this.queuedSeq = initialEnvelope.queuedSeq();
            this.endDate = initialEnvelope.endDate();
            this.outputs = initialEnvelope.outputs();
            this.now = now;
            this.changed = false;
            this.terminalReached = false;
        }

        /**
         * 返回企业标识。
         *
         * @return 企业标识
         */
        private String tenantId() {
            return execution.getTenantId();
        }

        /**
         * 返回执行实例编号。
         *
         * @return 实例编号
         */
        private String executionId() {
            return execution.getId();
        }

        /**
         * 返回当前执行实例状态枚举。
         *
         * @return 当前状态
         */
        private State.Type executionState() {
            return execution.getState().getCurrent();
        }

        /**
         * 返回当前执行嵌套深度。
         *
         * @return 嵌套深度（默认 0）
         */
        private int executionDepth() {
            return execution.getMetadata() == null ? 0 : execution.getMetadata().executionDepthOrZero();
        }

        /**
         * 推进执行实例状态并保证历史轨迹单调非递减。
         *
         * @param next 目标状态
         */
        private void setExecutionState(State.Type next) {
            State nextState = transitionState(execution.getState(), next, now);
            execution = execution.toBuilder().state(nextState).build();
        }

        /**
         * 标记本次推进产生了状态变化。
         */
        private void markChanged() {
            this.changed = true;
        }

        /**
         * 按运行记录标识查找当前工作副本中的 {@link TaskRun}。
         *
         * @param taskRunId 运行记录标识
         * @return 匹配的运行记录；不存在返回 {@code null}
         */
        private TaskRun findTaskRun(String taskRunId) {
            return findTaskRunInList(taskRuns, taskRunId);
        }

        /**
         * 原位替换工作副本中同 ID 的 {@link TaskRun}。
         *
         * @param updated 更新后的运行记录
         */
        private void replaceTaskRun(TaskRun updated) {
            for (int i = 0; i < taskRuns.size(); i++) {
                if (taskRuns.get(i).getId().equals(updated.getId())) {
                    taskRuns.set(i, updated);
                    return;
                }
            }
            taskRuns.add(updated);
        }

        /**
         * 记录步骤内联产出并立即刷新当前工作上下文合并产出视图。
         *
         * @param taskId 步骤定义标识
         * @param out 产出键值映射
         */
        private void putInlineOutput(String taskId, Map<String, Object> out) {
            stateStore.putInlineOutput(taskId, out);
            mergedOutputs.put(taskId, new LinkedHashMap<>(out));
        }

        /**
         * 查找当前工作副本中全部处于 {@code PAUSED} 态的 {@link Pause} 节点运行记录。
         *
         * @return 处于暂停态的 {@link Pause} 运行记录列表
         */
        private List<TaskRun> findPausedPauseTaskRuns() {
            List<TaskRun> result = new ArrayList<>();
            for (TaskRun run : taskRuns) {
                if (run.getState().getCurrent() == State.Type.PAUSED) {
                    Task def = flow.findTaskByTaskIdOrNull(run.getTaskId());
                    if (def instanceof Pause) {
                        result.add(run);
                    }
                }
            }
            return result;
        }

        /**
         * 构造供当前步骤渲染的表达式上下文。
         *
         * @param task 当前步骤定义；允许为 {@code null}
         * @param taskRun 当前运行记录；允许为 {@code null}
         * @param extra 附加变量；允许为 {@code null}
         * @return 表达式变量上下文
         */
        private Map<String, Object> buildExpressionContext(
            @Nullable Task task,
            @Nullable TaskRun taskRun,
            @Nullable Map<String, Object> extra
        ) {
            ExecutionEnvelope snapshotView = ExecutionEnvelope.from(
                execution.withTaskRunList(List.copyOf(taskRuns)),
                initialEnvelope.kind(),
                initialEnvelope.parentExecutionId(),
                initialEnvelope.originalExecutionId(),
                initialEnvelope.parentTaskRunId(),
                initialEnvelope.loopRun(),
                queuedSeq,
                initialEnvelope.awaitingCaller(),
                outputs,
                initialEnvelope.startDate(),
                endDate,
                now,
                initialEnvelope.snapshot(),
                initialEnvelope.pendingActions(),
                initialEnvelope.recentEventIds()
            );
            return evaluator.buildContext(snapshotView, flow, task, taskRun, mergedOutputs, extra);
        }

        /**
         * 将工作副本同步回不可变 {@link ExecutionEnvelope}。
         *
         * @return 更新后的执行信封
         */
        private ExecutionEnvelope buildUpdatedEnvelope() {
            Execution finalExec = stateStore.writeInto(execution.withTaskRunList(List.copyOf(taskRuns)));
            return ExecutionEnvelope.from(
                finalExec,
                initialEnvelope.kind(),
                initialEnvelope.parentExecutionId(),
                initialEnvelope.originalExecutionId(),
                initialEnvelope.parentTaskRunId(),
                initialEnvelope.loopRun(),
                queuedSeq,
                initialEnvelope.awaitingCaller(),
                outputs,
                initialEnvelope.startDate(),
                endDate,
                now,
                initialEnvelope.snapshot(),
                initialEnvelope.pendingActions(),
                initialEnvelope.recentEventIds()
            );
        }

        /**
         * 构造最终的 {@link AdvanceResult}。
         *
         * @return 不可变推进结果
         */
        private AdvanceResult buildResult() {
            if (!changed) {
                return AdvanceResult.unchanged(initialEnvelope);
            }
            return AdvanceResult.from(
                buildUpdatedEnvelope(),
                outboundActions,
                childExecutions,
                true,
                terminalReached
            );
        }
    }
}
