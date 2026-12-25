package org.flow.core.runtime.engine;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.flow.core.models.Label;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.ExecutionTrigger;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.models.triggers.AbstractTrigger;
import org.flow.core.models.triggers.TimeWindow;
import org.flow.core.models.triggers.multipleflows.MultipleCondition;
import org.flow.core.runtime.engine.support.EngineExpressionEvaluator;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.events.OutboundAction;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.model.Snapshot;
import org.flow.core.runtime.model.TaskOutputReceipt;
import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.runtime.persistence.ExecutionCasRepository;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.persistence.OutboundDispatchCoordinator;
import org.flow.core.runtime.persistence.TaskOutputRepository;
import org.flow.core.runtime.persistence.TriggerRepository;
import org.flow.core.serializers.JacksonMapper;
import org.flow.core.utils.Hashing;
import org.flow.core.utils.ListUtils;
import org.flow.core.utils.MapUtils;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.flow.plugin.core.trigger.Flow;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.paas.common.util.StringUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 实例级状态推进处理器，完整实现 4 步纯 CAS 无锁推进闭环（对应架构设计 5.2 节）：
 * <ol>
 *   <li>无锁加载执行信封，按 {@code recentEventIds}（C6 去重）与 {@code pendingActions}（C4 补发）幂等判定；</li>
 *   <li>纯内存调用 {@link FlowAdvanceEngine} 折叠状态机，在短事务内执行最多 3 次 {@code xmin::text} CAS 提交
 *       （终态同事务调用 {@link ExecutionStartCoordinator#dequeueNextOnTerminal} 出队下一排队实例，
 *       并追加同步回调唤醒、子执行回流与上游终态事件）；</li>
 *   <li>事务提交后派生 {@code Subflow}/{@code Loop}/新实例重试子执行，经 {@link OutboundDispatchCoordinator}
 *       同步投递全部外部动作并 CAS 销账；</li>
 *   <li>同时分流处理 {@code CRON_TRIGGER} 定时触发与同企业强隔离的 {@code UPSTREAM_TERMINATED} 单/多上游汇聚触发。</li>
 * </ol>
 */
@Singleton
@FlowDatasourceEnabled
public class FlowAdvanceProcessor {
    /** 实例推进 CAS 冲突时本地重读重试最大次数。 */
    public static final int MAX_CAS_RETRIES = 3;
    private static final long DEFAULT_WINDOW_DURATION_MILLIS = Duration.ofDays(1).toMillis();
    private static final Pattern OUTPUT_TASK_ID_PATTERN = Pattern.compile(
        "outputs(?:\\.([A-Za-z0-9_\\-]+)|\\[['\"]([A-Za-z0-9_\\-]+)['\"]\\])"
    );

    private static final Logger LOG = LoggerFactory.getLogger(FlowAdvanceProcessor.class);

    private FlowAdvanceEngine advanceEngine;
    private ExecutionStartCoordinator startCoordinator;
    private FlowDefinitionRepository flowDefinitionRepository;
    private ExecutionCasRepository executionCasRepository;
    private TaskOutputRepository taskOutputRepository;
    private TriggerRepository triggerRepository;
    private OutboundDispatchCoordinator outboundDispatchCoordinator;
    private EngineExpressionEvaluator expressionEvaluator;
    private JooqDSLContextWrapper dslContextWrapper;
    private FlowClock clock;

    /**
     * 使用状态机、启动协调器、四表仓储、外部动作协调器、表达式求值器、事务包装器与可控时钟构造推进处理器。
     *
     * @param advanceEngine 纯内存无锁状态机；不能为 {@code null}
     * @param startCoordinator 统一启动与出队协调器；不能为 {@code null}
     * @param flowDefinitionRepository 流程定义仓储；不能为 {@code null}
     * @param executionCasRepository 执行实例 CAS 仓储；不能为 {@code null}
     * @param taskOutputRepository 节点产出回执仓储；不能为 {@code null}
     * @param triggerRepository 触发器与多条件窗口仓储；不能为 {@code null}
     * @param outboundDispatchCoordinator 外部动作同步投递与销账协调器；不能为 {@code null}
     * @param expressionEvaluator 表达式求值器；为 {@code null} 时使用默认独立实例
     * @param dslContextWrapper PostgreSQL jOOQ 事务包装器；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     */
    @Inject
    public FlowAdvanceProcessor(
        FlowAdvanceEngine advanceEngine,
        ExecutionStartCoordinator startCoordinator,
        FlowDefinitionRepository flowDefinitionRepository,
        ExecutionCasRepository executionCasRepository,
        TaskOutputRepository taskOutputRepository,
        TriggerRepository triggerRepository,
        OutboundDispatchCoordinator outboundDispatchCoordinator,
        @Nullable EngineExpressionEvaluator expressionEvaluator,
        JooqDSLContextWrapper dslContextWrapper,
        FlowClock clock
    ) {
        this.advanceEngine = Objects.requireNonNull(advanceEngine, "advanceEngine must not be null");
        this.startCoordinator = Objects.requireNonNull(startCoordinator, "startCoordinator must not be null");
        this.flowDefinitionRepository = Objects.requireNonNull(flowDefinitionRepository, "flowDefinitionRepository must not be null");
        this.executionCasRepository = Objects.requireNonNull(executionCasRepository, "executionCasRepository must not be null");
        this.taskOutputRepository = Objects.requireNonNull(taskOutputRepository, "taskOutputRepository must not be null");
        this.triggerRepository = Objects.requireNonNull(triggerRepository, "triggerRepository must not be null");
        this.outboundDispatchCoordinator = Objects.requireNonNull(outboundDispatchCoordinator, "outboundDispatchCoordinator must not be null");
        this.expressionEvaluator = expressionEvaluator != null ? expressionEvaluator : EngineExpressionEvaluator.standalone();
        this.dslContextWrapper = Objects.requireNonNull(dslContextWrapper, "dslContextWrapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * 消费单条 {@link FlowAdvanceEvent}：分流定时触发与同企业上游终态评估，
     * 或对目标执行实例执行完整的 4 步纯 CAS 无锁推进与外部动作同步投递销账闭环。
     *
     * @param event 待处理的实例级推进事件；不能为 {@code null}
     * @throws NullPointerException 当 {@code event} 为 {@code null} 时抛出
     * @throws FlowConflictException 当连续 3 次 CAS 推进仍发生并发写冲突时抛出（交由通道 NACK 退避重投）
     */
    public void process(FlowAdvanceEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        if (event.type() == FlowAdvanceEvent.Type.CRON_TRIGGER) {
            handleCronTrigger(event);
            return;
        }
        if (event.type() == FlowAdvanceEvent.Type.UPSTREAM_TERMINATED) {
            handleUpstreamTerminated(event);
            return;
        }
        processExecutionAdvance(event);
    }

    /**
     * 执行常规实例推进事件的 4 步纯 CAS 闭环（含 C6 去重、C4 补发、最多 3 次 CAS 重试、
     * 终态同事务出队与外部动作投递销账）。
     *
     * @param event 实例推进事件
     */
    private void processExecutionAdvance(FlowAdvanceEvent event) {
        String tenantId = event.tenantId();
        String executionId = event.executionId();
        String eventId = event.eventId();

        for (int attempt = 0; attempt < MAX_CAS_RETRIES; attempt++) {
            Optional<ExecutionEnvelope> loadedOpt = executionCasRepository.loadEnvelope(tenantId, executionId);
            if (loadedOpt.isEmpty()) {
                return;
            }
            ExecutionEnvelope envelope = loadedOpt.get();

            // C6 去重：事件已完结并进入 recent_event_ids，直接幂等跳过
            if (envelope.hasCompletedEvent(eventId)) {
                return;
            }

            // C4 补发：事件已落入 pending_actions 但上次投递/销账前崩溃，绝不重算状态机，直接补发并销账
            if (envelope.hasPendingEvent(eventId)) {
                List<OutboundAction> pending = envelope.pendingActions().get(eventId);
                outboundDispatchCoordinator.dispatchAndClearPending(tenantId, executionId, eventId, pending);
                return;
            }

            Execution execution = envelope.execution();
            int revision = execution.getFlowRevision() == null ? 1 : execution.getFlowRevision();
            Optional<FlowWithSource> flowOpt = flowDefinitionRepository.findByRevision(
                tenantId,
                execution.getFlowId(),
                revision,
                true
            );
            if (flowOpt.isEmpty()) {
                LOG.warn(
                    "Flow definition not found for tenant={}, flowId={}, revision={} while advancing execution={}",
                    tenantId,
                    execution.getFlowId(),
                    revision,
                    executionId
                );
                return;
            }
            FlowWithSource flow = flowOpt.get();

            // P1-19: 按流程静态引用的 outputs.<taskId> 窄查询最新尝试回执，消灭全量扫描 task_outputs
            Map<String, Map<String, Object>> taskOutputsByTaskId = loadTaskOutputsMap(tenantId, executionId, flow);

            // 纯内存计算状态推进结果
            AdvanceResult result;
            if (event.type() == FlowAdvanceEvent.Type.CHILD_KILL) {
                List<String> openChildren = executionCasRepository.findOpenChildren(tenantId, executionId);
                result = advanceEngine.applyControl(
                    envelope,
                    flow,
                    ControlIntent.kill(eventId, null, clock.nowMillis()),
                    openChildren
                );
            } else {
                result = advanceEngine.advance(envelope, flow, event, taskOutputsByTaskId);
            }

            if (!result.changed() && result.outboundActions().isEmpty() && result.childExecutions().isEmpty()) {
                return;
            }

            // Step 1 短事务 CAS：将主动作、SPAWN_CHILD 子执行派生动作与终态联动动作一并落入 pending_actions[eventId]，
            // 终态同事务出队下一排队实例（彻底封死 C4 崩溃窗口丢子执行风险，#33 P0-5）
            CasCommitOutcome commitOutcome = commitAdvanceWithCas(envelope, result, eventId);
            if (!commitOutcome.committed) {
                continue;
            }

            // Step 2 & Step 3：同步投递全部外部动作（含 SPAWN_CHILD）并 CAS 销账
            if (!commitOutcome.actionsToDispatch.isEmpty()) {
                outboundDispatchCoordinator.dispatchAndClearPending(
                    tenantId,
                    executionId,
                    eventId,
                    commitOutcome.actionsToDispatch
                );
            }

            // 若终态同事务出队了下一排队实例，同步派发其 START 动作并对队头实例销账
            if (commitOutcome.dequeuedAction != null) {
                FlowAdvanceEvent dequeuedStart = commitOutcome.dequeuedAction.advanceEvent();
                outboundDispatchCoordinator.dispatchAndClearPending(
                    dequeuedStart.tenantId(),
                    dequeuedStart.executionId(),
                    ExecutionStartCoordinator.pendingKeyForStart(dequeuedStart.eventId()),
                    List.of(commitOutcome.dequeuedAction)
                );
            }
            return;
        }

        throw FlowConflictException.casConflict(tenantId, executionId);
    }

    /**
     * 在短事务内完成状态机结果的 {@code xmin::text} CAS 落库：
     * 拼装终态附加外部动作（同步回调唤醒、子流程/循环父回流、上游完成事件），并在终态同事务内出队下一排队实例。
     *
     * @param originalEnvelope 读取时的旧信封（携带 {@code xmin}）
     * @param result 状态机纯内存推进结果
     * @param eventId 本次推进事件标识
     * @return 短事务 CAS 提交结果
     */
    private CasCommitOutcome commitAdvanceWithCas(
        ExecutionEnvelope originalEnvelope,
        AdvanceResult result,
        String eventId
    ) {
        long now = clock.nowMillis();
        ExecutionEnvelope nextEnvelope = result.envelope();
        List<OutboundAction> actions = new ArrayList<>(result.outboundActions());
        actions.addAll(toSpawnChildActions(result.childExecutions()));

        if (result.terminalReached()) {
            appendTerminalActions(nextEnvelope, actions, now);
        }

        ExecutionEnvelope toPersist = actions.isEmpty()
            ? nextEnvelope.withPendingActionCleared(eventId, now)
            : nextEnvelope.withPendingActionAdded(eventId, actions, now);

        return dslContextWrapper.transactionResult(configuration -> {
            DSLContext dsl = DSL.using(configuration);
            Optional<Snapshot> newSnapshot = executionCasRepository.compareAndSwap(
                dsl,
                toPersist,
                originalEnvelope.snapshot()
            );
            if (newSnapshot.isEmpty()) {
                return CasCommitOutcome.conflict();
            }

            OutboundAction dequeuedAction = null;
            if (result.terminalReached() && nextEnvelope.kind() != ExecutionKind.LOOP) {
                dequeuedAction = startCoordinator.dequeueNextOnTerminal(
                    dsl,
                    nextEnvelope.execution().getTenantId(),
                    nextEnvelope.execution().getFlowId()
                ).orElse(null);
            }
            return CasCommitOutcome.committed(actions, dequeuedAction);
        });
    }

    /**
     * 为首次进入终态的执行实例拼装全部标准下游联动动作（供 {@link FlowAdvanceProcessor} 与
     * {@code ExecutionService.kill()} 共同复用，确保同步终止与异步终结语义 100% 一致，修复 #33 P0-6）：
     * <ul>
     *   <li>{@code awaitingCaller == true}（非 {@code RETRIED}）：广播 {@code EXECUTION_TERMINATED} 唤醒同步回调；</li>
     *   <li>{@code kind == SUBFLOW}：向父执行发送 {@code SUBFLOW_ENDED}；</li>
     *   <li>{@code kind == LOOP}：向父执行发送 {@code LOOP_ENDED}；</li>
     *   <li>{@code kind == NORMAL}（非 {@code RETRIED}）：发出 {@code UPSTREAM_TERMINATED} 驱动同企业下游触发评估。</li>
     * </ul>
     *
     * @param terminalEnvelope 已进入终态的最新执行信封；不能为 {@code null}
     * @param now 当前 UTC 毫秒时间戳
     * @return 待随主 CAS 一并落入 {@code pending_actions} 的终态联动动作列表
     */
    public static List<OutboundAction> buildTerminalOutboundActions(ExecutionEnvelope terminalEnvelope, long now) {
        Objects.requireNonNull(terminalEnvelope, "terminalEnvelope must not be null");
        List<OutboundAction> actions = new ArrayList<>();
        Execution exec = terminalEnvelope.execution();
        String tenantId = exec.getTenantId();
        String executionId = exec.getId();
        State.Type finalState = exec.getState().getCurrent();
        Map<String, Object> outputs = terminalEnvelope.outputs() == null ? Collections.emptyMap() : terminalEnvelope.outputs();

        // RETRIED 表示正在等待派生重试新实例，仅释放并发槽位而不提前向同步回调或下游广播终态
        if (finalState == State.Type.RETRIED) {
            return actions;
        }

        // 1. 宿主侧同步回调唤醒（TRG-06）
        if (terminalEnvelope.awaitingCaller()) {
            actions.add(OutboundAction.broadcastControl(
                FlowControlEvent.executionTerminated(
                    StringUtil.newId(),
                    tenantId,
                    executionId,
                    finalState,
                    outputs,
                    now
                )
            ));
        }

        // 2. 子流程终态回流父执行（CTL-30 / CTL-31 / INT-13）
        if (terminalEnvelope.kind() == ExecutionKind.SUBFLOW
            && terminalEnvelope.parentExecutionId() != null
            && terminalEnvelope.parentTaskRunId() != null) {
            actions.add(OutboundAction.advance(
                FlowAdvanceEvent.subflowEnded(
                    StringUtil.newId(),
                    tenantId,
                    terminalEnvelope.parentExecutionId(),
                    terminalEnvelope.parentTaskRunId(),
                    executionId,
                    finalState,
                    outputs,
                    now
                )
            ));
        }

        // 3. 循环子执行终态回流父执行（CTL-12 ~ CTL-18 / CMB-34）
        if (terminalEnvelope.kind() == ExecutionKind.LOOP
            && terminalEnvelope.parentExecutionId() != null
            && terminalEnvelope.parentTaskRunId() != null) {
            actions.add(OutboundAction.advance(
                FlowAdvanceEvent.loopEnded(
                    StringUtil.newId(),
                    tenantId,
                    terminalEnvelope.parentExecutionId(),
                    terminalEnvelope.parentTaskRunId(),
                    executionId,
                    finalState,
                    outputs,
                    now
                )
            ));
        }

        // 4. 普通顶层实例终态发出同企业上游完成事件（TRG-03 / TRG-04 / TRG-08）
        if (terminalEnvelope.kind() == ExecutionKind.NORMAL) {
            Map<String, Object> upstreamMeta = new LinkedHashMap<>();
            upstreamMeta.put("upstreamFlowId", exec.getFlowId());
            upstreamMeta.put("upstreamFlowRevision", exec.getFlowRevision());
            upstreamMeta.put("upstreamStartDate", terminalEnvelope.startDate());
            upstreamMeta.put("upstreamEndDate", terminalEnvelope.endDate());
            upstreamMeta.put("upstreamLabels", Label.toNestedMap(ListUtils.emptyOnNull(exec.getLabels())));
            upstreamMeta.put("upstreamOutputs", outputs);
            actions.add(OutboundAction.advance(
                FlowAdvanceEvent.upstreamTerminated(
                    StringUtil.newId(),
                    tenantId,
                    executionId,
                    finalState,
                    upstreamMeta,
                    now
                )
            ));
        }
        return actions;
    }

    /**
     * 为首次进入终态的执行实例追加标准下游联动动作。
     *
     * @param terminalEnvelope 已进入终态的最新信封
     * @param actions 待发动作累积列表
     * @param now 当前 UTC 毫秒时间戳
     */
    private void appendTerminalActions(ExecutionEnvelope terminalEnvelope, List<OutboundAction> actions, long now) {
        actions.addAll(buildTerminalOutboundActions(terminalEnvelope, now));
    }

    /**
     * 将状态机产出的 {@link ChildExecutionSpec} 列表编码为可持久化至 {@code executions.pending_actions} 的
     * {@link OutboundAction.Kind#SPAWN_CHILD} 外部动作列表（供 {@link FlowAdvanceProcessor} 与
     * {@code ExecutionService.restart()} 复用，彻底消除 C4 崩溃窗口子执行丢单，#33 P0-5）。
     *
     * @param childSpecs 子执行派生规格列表；允许为 {@code null} 或空
     * @return 对应的 {@code SPAWN_CHILD} 外部动作列表
     * @throws IllegalStateException 当规格 JSON 序列化失败时抛出
     */
    public static List<OutboundAction> toSpawnChildActions(@Nullable List<ChildExecutionSpec> childSpecs) {
        if (childSpecs == null || childSpecs.isEmpty()) {
            return List.of();
        }
        List<OutboundAction> actions = new ArrayList<>(childSpecs.size());
        for (ChildExecutionSpec spec : childSpecs) {
            try {
                String payloadJson = JacksonMapper.ofJson().writeValueAsString(spec);
                actions.add(OutboundAction.spawnChild(spec.executionId(), payloadJson));
            } catch (Exception e) {
                throw new IllegalStateException(
                    "Failed to serialize ChildExecutionSpec for childExecutionId=" + spec.executionId(),
                    e
                );
            }
        }
        return actions;
    }

    /**
     * 处理 {@code CRON_TRIGGER} 定时或指定日期触发事件（{@code TRG-01}/{@code TRG-02}/{@code TRG-08}），
     * 使用确定性幂等编号交由 {@link ExecutionStartCoordinator#startSync} 统一校验输入、前检与并发限流。
     *
     * @param event 定时触发事件
     */
    @SuppressWarnings("unchecked")
    private void handleCronTrigger(FlowAdvanceEvent event) {
        Map<String, Object> meta = event.triggerMeta();
        Object flowIdObj = meta.get("flowId");
        if (flowIdObj == null || String.valueOf(flowIdObj).isBlank()) {
            LOG.warn("Ignoring CRON_TRIGGER event {} without flowId in triggerMeta", event.eventId());
            return;
        }
        String flowId = String.valueOf(flowIdObj);
        String triggerId = meta.get("triggerId") == null ? "cron" : String.valueOf(meta.get("triggerId"));
        String triggerType = meta.get("triggerType") == null ? "org.flow.plugin.core.trigger.Schedule" : String.valueOf(meta.get("triggerType"));
        Map<String, Object> inputs = meta.get("inputs") instanceof Map<?, ?> m
            ? new LinkedHashMap<>((Map<String, Object>) m)
            : Collections.emptyMap();

        ExecutionTrigger trigger = ExecutionTrigger.builder()
            .id(triggerId)
            .type(triggerType)
            .variables(new LinkedHashMap<>(meta))
            .build();

        StartRequest startRequest = StartRequest.from(
            event.tenantId(),
            flowId,
            null,
            event.executionId(),
            true,
            ExecutionKind.NORMAL,
            null,
            null,
            null,
            null,
            inputs,
            null,
            List.of(),
            trigger,
            null,
            false,
            null,
            0,
            1,
            null,
            null,
            null
        );
        try {
            startCoordinator.startSync(startRequest);
        } catch (Exception e) {
            LOG.warn(
                "Cron trigger failed to start flow '{}' for tenant '{}' (triggerId={}): {}",
                flowId,
                event.tenantId(),
                triggerId,
                e.getMessage()
            );
        }
    }

    /**
     * 处理同企业上游实例终态事件（{@code UPSTREAM_TERMINATED}）：
     * 强企业隔离扫描同企业所有启用的触发器配置，评估单上游与多上游汇聚窗口（{@code triggers(WINDOW)}），
     * 达标时通过 {@link ExecutionStartCoordinator#startSync} 启动下游最新非草稿正式版本（{@code TRG-03}/{@code TRG-04}/{@code TRG-08}）。
     *
     * @param event 上游终态事件
     */
    @SuppressWarnings("unchecked")
    private void handleUpstreamTerminated(FlowAdvanceEvent event) {
        String tenantId = event.tenantId();
        String upstreamExecId = event.executionId();
        State.Type upstreamState = event.childState();
        Map<String, Object> meta = event.triggerMeta();
        String upstreamFlowId = meta.get("upstreamFlowId") == null ? null : String.valueOf(meta.get("upstreamFlowId"));
        if (upstreamFlowId == null || upstreamFlowId.isBlank() || upstreamState == null) {
            return;
        }

        Map<String, Object> upstreamOutputs = meta.get("upstreamOutputs") instanceof Map<?, ?> m
            ? (Map<String, Object>) m
            : Collections.emptyMap();
        Map<String, Object> upstreamLabels = meta.get("upstreamLabels") instanceof Map<?, ?> m
            ? (Map<String, Object>) m
            : Collections.emptyMap();

        List<TriggerRecord> enabledConfigs = triggerRepository.findEnabledConfigsByTenant(tenantId);
        if (enabledConfigs.isEmpty()) {
            return;
        }

        Map<String, Optional<FlowWithSource>> loadedDownstreamFlows = new LinkedHashMap<>();
        for (TriggerRecord config : enabledConfigs) {
            String downstreamFlowId = config.flowId();
            if (downstreamFlowId.equals(upstreamFlowId)) {
                // 禁止流程自我触发形成无限递归
                continue;
            }
            Optional<FlowWithSource> downstreamOpt = loadedDownstreamFlows.computeIfAbsent(
                downstreamFlowId,
                id -> flowDefinitionRepository.findLatestPublished(tenantId, id)
            );
            if (downstreamOpt.isEmpty()) {
                continue;
            }
            FlowWithSource downstreamFlow = downstreamOpt.get();
            if (downstreamFlow.isDisabled() || downstreamFlow.isDeleted() || downstreamFlow.isDraft()) {
                continue;
            }

            AbstractTrigger abstractTrigger = downstreamFlow.findTriggerByTriggerId(config.triggerId());
            if (!(abstractTrigger instanceof Flow flowTrigger) || flowTrigger.isDisabled()) {
                continue;
            }

            evaluateFlowTriggerForDownstream(
                downstreamFlow,
                flowTrigger,
                tenantId,
                upstreamFlowId,
                upstreamExecId,
                upstreamState,
                upstreamLabels,
                upstreamOutputs,
                meta
            );
        }
    }

    /**
     * 针对单个下游流程的 {@link Flow} 触发器执行单上游或多上游窗口条件评估并在达标时触发下游执行。
     *
     * @param downstreamFlow 下游流程定义
     * @param flowTrigger 上游完成触发器定义
     * @param tenantId 企业标识
     * @param upstreamFlowId 上游流程标识
     * @param upstreamExecId 上游执行编号
     * @param upstreamState 上游终态
     * @param upstreamLabels 上游标签映射
     * @param upstreamOutputs 上游流程输出
     * @param upstreamMeta 上游事件元数据
     */
    private void evaluateFlowTriggerForDownstream(
        FlowWithSource downstreamFlow,
        Flow flowTrigger,
        String tenantId,
        String upstreamFlowId,
        String upstreamExecId,
        State.Type upstreamState,
        Map<String, Object> upstreamLabels,
        Map<String, Object> upstreamOutputs,
        Map<String, Object> upstreamMeta
    ) {
        List<Flow.Dependency> dependencies = ListUtils.emptyOnNull(flowTrigger.getDependsOn());
        Map<String, Object> evalCtx = buildUpstreamTriggerEvalContext(
            downstreamFlow,
            upstreamFlowId,
            upstreamExecId,
            upstreamState,
            upstreamLabels,
            upstreamOutputs,
            upstreamMeta
        );

        // 情形 1：无 dependsOn（按 trigger.states 与 trigger.when 过滤）
        if (dependencies.isEmpty()) {
            List<State.Type> states = ListUtils.emptyOnNull(flowTrigger.getStates());
            if (!states.isEmpty() && !states.contains(upstreamState)) {
                return;
            }
            if (!evaluateOptionalWhen(flowTrigger.getWhen(), evalCtx)) {
                return;
            }
            String deterministicId = Hashing.hashToString(
                tenantId,
                downstreamFlow.getId(),
                flowTrigger.getId(),
                upstreamExecId,
                upstreamState.name()
            );
            triggerDownstreamExecution(downstreamFlow, flowTrigger, deterministicId, upstreamExecId, upstreamFlowId, upstreamState, upstreamOutputs, evalCtx);
            return;
        }

        // 情形 2：单依赖直接评估（TRG-03）
        if (dependencies.size() == 1) {
            Flow.Dependency dep = dependencies.getFirst();
            if (!matchesDependency(dep, upstreamFlowId, upstreamState, upstreamLabels, evalCtx)) {
                return;
            }
            if (!evaluateOptionalWhen(flowTrigger.getWhen(), evalCtx)) {
                return;
            }
            String deterministicId = Hashing.hashToString(
                tenantId,
                downstreamFlow.getId(),
                flowTrigger.getId(),
                upstreamExecId,
                upstreamState.name()
            );
            triggerDownstreamExecution(downstreamFlow, flowTrigger, deterministicId, upstreamExecId, upstreamFlowId, upstreamState, upstreamOutputs, evalCtx);
            return;
        }

        // 情形 3：多上游滑动汇聚窗口（TRG-04，基于 triggers(WINDOW) 行级 xmin CAS + 过期自动重置 + when 前置进达标判定防锁死）
        List<String> matchedDepKeys = new ArrayList<>();
        for (int i = 0; i < dependencies.size(); i++) {
            Flow.Dependency dep = dependencies.get(i);
            if (matchesDependency(dep, upstreamFlowId, upstreamState, upstreamLabels, evalCtx)) {
                matchedDepKeys.add("dep_" + i + "_" + (dep.getFlowId() == null ? "*" : dep.getFlowId()));
            }
        }
        if (matchedDepKeys.isEmpty()) {
            return;
        }

        long now = clock.nowMillis();
        long windowMillis = Math.max(1_000L, resolveWindowDurationMillis(flowTrigger));
        String windowKey = "sliding";
        long windowExpireAt = now + windowMillis;

        Map<String, Object> incomingPayload = new LinkedHashMap<>();
        Map<String, Object> depSnapshot = new LinkedHashMap<>();
        depSnapshot.put("executionId", upstreamExecId);
        depSnapshot.put("flowId", upstreamFlowId);
        depSnapshot.put("state", upstreamState.name());
        depSnapshot.put("outputs", upstreamOutputs);
        for (String depKey : matchedDepKeys) {
            incomingPayload.put(depKey, depSnapshot);
        }

        TriggerRecord windowRecord = TriggerRecord.window(
            tenantId,
            downstreamFlow.getId(),
            flowTrigger.getId(),
            windowKey,
            windowExpireAt,
            incomingPayload,
            now
        );

        int requiredCount = resolveRequiredDepCount(flowTrigger, dependencies.size());
        TriggerRepository.WindowMergeResult mergeResult = triggerRepository.mergeMultiConditionWindow(
            windowRecord,
            merged -> {
                if (countSatisfiedDependencies(merged) < requiredCount) {
                    return false;
                }
                Map<String, Object> candidateOutputs = collectWindowOutputs(merged);
                Map<String, Object> mergedEvalCtx = buildMergedWhenContext(evalCtx, candidateOutputs);
                return evaluateOptionalWhen(flowTrigger.getWhen(), mergedEvalCtx);
            },
            true
        );

        if (!mergeResult.matched()) {
            return;
        }

        Map<String, Object> mergedOutputs = collectWindowOutputs(mergeResult.record().statePayload());
        String deterministicId = Hashing.hashToString(
            tenantId,
            downstreamFlow.getId(),
            flowTrigger.getId(),
            buildMatchedExecutionSignature(mergeResult.record().statePayload())
        );
        triggerDownstreamExecution(downstreamFlow, flowTrigger, deterministicId, upstreamExecId, upstreamFlowId, upstreamState, mergedOutputs, evalCtx);
    }

    /**
     * 按确定性幂等编号启动下游流程实例，注入上游触发上下文与输出。
     *
     * @param downstreamFlow 下游流程定义
     * @param flowTrigger 上游触发器定义
     * @param deterministicExecutionId 确定性幂等执行编号
     * @param upstreamExecId 上游执行编号
     * @param upstreamFlowId 上游流程标识
     * @param upstreamState 上游终态
     * @param upstreamOutputs 上游输出映射
     * @param evalCtx 表达式上下文
     */
    private void triggerDownstreamExecution(
        FlowWithSource downstreamFlow,
        Flow flowTrigger,
        String deterministicExecutionId,
        String upstreamExecId,
        String upstreamFlowId,
        State.Type upstreamState,
        Map<String, Object> upstreamOutputs,
        Map<String, Object> evalCtx
    ) {
        Map<String, Object> triggerVars = new LinkedHashMap<>();
        triggerVars.put("executionId", upstreamExecId);
        triggerVars.put("flowId", upstreamFlowId);
        triggerVars.put("state", upstreamState.name());
        triggerVars.put("outputs", upstreamOutputs);

        Map<String, Object> renderCtx = new LinkedHashMap<>(evalCtx);
        renderCtx.put("trigger", triggerVars);

        Map<String, Object> renderedInputs = Collections.emptyMap();
        if (flowTrigger.getInputs() != null && !flowTrigger.getInputs().isEmpty()) {
            try {
                renderedInputs = expressionEvaluator.renderMap(flowTrigger.getInputs(), renderCtx);
            } catch (Exception e) {
                LOG.warn(
                    "Failed to render trigger inputs for downstream flow '{}' trigger '{}': {}",
                    downstreamFlow.getId(),
                    flowTrigger.getId(),
                    e.getMessage()
                );
                return;
            }
        }

        ExecutionTrigger executionTrigger = ExecutionTrigger.builder()
            .id(flowTrigger.getId())
            .type(flowTrigger.getType())
            .variables(triggerVars)
            .build();

        StartRequest startRequest = StartRequest.from(
            downstreamFlow.getTenantId(),
            downstreamFlow.getId(),
            null,
            deterministicExecutionId,
            true,
            ExecutionKind.NORMAL,
            null,
            null,
            null,
            null,
            renderedInputs,
            null,
            List.of(),
            executionTrigger,
            null,
            false,
            null,
            0,
            1,
            null,
            downstreamFlow,
            null
        );
        try {
            startCoordinator.startSync(startRequest);
        } catch (Exception e) {
            LOG.warn(
                "Downstream flow '{}' failed to start from upstream '{}' (trigger={}): {}",
                downstreamFlow.getId(),
                upstreamFlowId,
                flowTrigger.getId(),
                e.getMessage()
            );
        }
    }

    /**
     * 判断单条 {@link Flow.Dependency} 依赖是否与当前上游终态事件匹配。
     *
     * @param dep 依赖规则
     * @param upstreamFlowId 上游流程标识
     * @param upstreamState 上游终态
     * @param upstreamLabels 上游标签映射
     * @param evalCtx 求值上下文
     * @return 匹配返回 {@code true}
     */
    private boolean matchesDependency(
        Flow.Dependency dep,
        String upstreamFlowId,
        State.Type upstreamState,
        Map<String, Object> upstreamLabels,
        Map<String, Object> evalCtx
    ) {
        if (dep.getFlowId() != null && !dep.getFlowId().isBlank() && !dep.getFlowId().equals(upstreamFlowId)) {
            return false;
        }
        if (dep.getStates() != null && !dep.getStates().isEmpty() && !dep.getStates().contains(upstreamState)) {
            return false;
        }
        if (dep.getLabels() != null && !dep.getLabels().isEmpty()) {
            for (Map.Entry<String, Object> required : dep.getLabels().entrySet()) {
                Object actual = upstreamLabels.get(required.getKey());
                if (actual == null || !String.valueOf(required.getValue()).equals(String.valueOf(actual))) {
                    return false;
                }
            }
        }
        if (dep.getWhen() != null) {
            try {
                Optional<String> rendered = expressionEvaluator.renderProperty(dep.getWhen(), evalCtx, String.class);
                if (rendered.isPresent() && !org.flow.core.utils.TruthUtils.isTruthy(rendered.get())) {
                    return false;
                }
            } catch (Exception e) {
                return false;
            }
        }
        return true;
    }

    /**
     * 求值触发器可选顶层 {@code when} 过滤条件；为空时默认放行。
     *
     * @param whenCondition 可选条件表达式
     * @param evalCtx 求值上下文
     * @return 条件成立返回 {@code true}
     */
    private boolean evaluateOptionalWhen(@Nullable String whenCondition, Map<String, Object> evalCtx) {
        if (whenCondition == null || whenCondition.isBlank()) {
            return true;
        }
        try {
            return expressionEvaluator.evaluateTruthy(whenCondition, evalCtx);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 计算多上游汇聚触发需要满足的最少依赖数量（支持 {@code ALL}/{@code ANY}/{@code AT_LEAST}）。
     *
     * @param trigger 上游触发器定义
     * @param totalDeps 依赖总数
     * @return 达标所需的最少已满足依赖数
     */
    private static int resolveRequiredDepCount(Flow trigger, int totalDeps) {
        MultipleCondition.Mode mode = trigger.getMode() == null ? MultipleCondition.Mode.ALL : trigger.getMode();
        return switch (mode) {
            case ALL -> totalDeps;
            case ANY -> 1;
            case AT_LEAST -> trigger.getMinSatisfied() == null ? totalDeps : Math.min(totalDeps, Math.max(1, trigger.getMinSatisfied()));
        };
    }

    /**
     * 统计窗口载荷中已满足的上游依赖项数（忽略内部 {@code _satisfied} 标记键）。
     *
     * @param payload 窗口载荷映射
     * @return 已满足依赖数
     */
    private static int countSatisfiedDependencies(Map<String, Object> payload) {
        int count = 0;
        for (String key : payload.keySet()) {
            if (!key.startsWith("_")) {
                count++;
            }
        }
        return count;
    }

    /**
     * 汇总多上游窗口内各上游实例的输出映射（按 {@code upstreamFlowId} 归类）。
     *
     * @param payload 窗口载荷映射
     * @return 聚合后的上游输出映射
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> collectWindowOutputs(Map<String, Object> payload) {
        Map<String, Object> aggregated = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : payload.entrySet()) {
            if (entry.getKey().startsWith("_") || !(entry.getValue() instanceof Map<?, ?> depMap)) {
                continue;
            }
            Object flowId = depMap.get("flowId");
            Object outputs = depMap.get("outputs");
            if (flowId != null && outputs instanceof Map<?, ?> outMap) {
                aggregated.put(String.valueOf(flowId), new LinkedHashMap<>((Map<String, Object>) outMap));
            }
        }
        return aggregated;
    }

    /**
     * 解析多上游触发器的时间窗口时长（毫秒），未配置时默认 1 天。
     *
     * @param trigger 上游触发器定义
     * @return 窗口时长毫秒数
     */
    private static long resolveWindowDurationMillis(Flow trigger) {
        if (trigger.getWindow() == null) {
            return DEFAULT_WINDOW_DURATION_MILLIS;
        }
        TimeWindow tw = trigger.getWindow().toTimeWindow();
        if (tw != null && tw.getWindow() != null && tw.getWindow().toMillis() > 0L) {
            return tw.getWindow().toMillis();
        }
        return DEFAULT_WINDOW_DURATION_MILLIS;
    }

    /**
     * 构建评估上游触发器条件与输入渲染的上下文映射。
     *
     * @param downstreamFlow 下游流程
     * @param upstreamFlowId 上游流程标识
     * @param upstreamExecId 上游实例编号
     * @param upstreamState 上游终态
     * @param upstreamLabels 上游标签
     * @param upstreamOutputs 上游输出
     * @param upstreamMeta 上游元数据
     * @return 上下文映射
     */
    private static Map<String, Object> buildUpstreamTriggerEvalContext(
        FlowWithSource downstreamFlow,
        String upstreamFlowId,
        String upstreamExecId,
        State.Type upstreamState,
        Map<String, Object> upstreamLabels,
        Map<String, Object> upstreamOutputs,
        Map<String, Object> upstreamMeta
    ) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        Map<String, Object> flowMap = new LinkedHashMap<>();
        flowMap.put("id", upstreamFlowId);
        flowMap.put("tenantId", downstreamFlow.getTenantId());
        ctx.put("flow", flowMap);

        Map<String, Object> execMap = new LinkedHashMap<>();
        execMap.put("id", upstreamExecId);
        execMap.put("state", upstreamState.name());
        execMap.put("outputs", upstreamOutputs);
        ctx.put("execution", execMap);

        ctx.put("labels", upstreamLabels);
        Map<String, Object> triggerMap = new LinkedHashMap<>(upstreamMeta);
        triggerMap.put("executionId", upstreamExecId);
        triggerMap.put("flowId", upstreamFlowId);
        triggerMap.put("state", upstreamState.name());
        triggerMap.put("outputs", upstreamOutputs);
        ctx.put("trigger", triggerMap);
        return ctx;
    }

    /**
     * 按当前流程静态引用的 {@code outputs.<taskId>} 集合精准查询每个步骤的最新尝试产出，
     * 避免每次推进全量扫描 {@code task_outputs} 历史尝试（P1-19）。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param flow 当前流程定义
     * @return 按 {@code taskId} 索引的最新尝试产出映射
     */
    private Map<String, Map<String, Object>> loadTaskOutputsMap(
        String tenantId,
        String executionId,
        FlowWithSource flow
    ) {
        Set<String> referencedTaskIds = extractReferencedOutputTaskIds(flow);
        if (referencedTaskIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, TaskOutputReceipt> latestByTaskId = taskOutputRepository.findLatestByTaskIds(
            tenantId,
            executionId,
            referencedTaskIds
        );
        if (latestByTaskId.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Map<String, Object>> result = new LinkedHashMap<>(latestByTaskId.size());
        for (Map.Entry<String, TaskOutputReceipt> entry : latestByTaskId.entrySet()) {
            Map<String, Object> businessOutputs = entry.getValue().businessValues();
            if (!businessOutputs.isEmpty()) {
                result.put(entry.getKey(), new LinkedHashMap<>(businessOutputs));
            }
        }
        return result;
    }

    /**
     * 从流程定义文本（或序列化 JSON）静态提取所有 {@code outputs.<taskId>} 与 {@code outputs['<taskId>']} 引用的步骤标识。
     *
     * @param flow 流程定义
     * @return 被引用的步骤定义标识集合；未引用任何输出时返回空集合
     */
    private static Set<String> extractReferencedOutputTaskIds(FlowWithSource flow) {
        String text = flow.getSource();
        if (text == null || text.isBlank()) {
            try {
                text = JacksonMapper.ofJson().writeValueAsString(flow.toFlow());
            } catch (Exception e) {
                return Collections.emptySet();
            }
        }
        if (text == null || !text.contains("outputs")) {
            return Collections.emptySet();
        }
        Set<String> ids = new LinkedHashSet<>();
        Matcher matcher = OUTPUT_TASK_ID_PATTERN.matcher(text);
        while (matcher.find()) {
            String taskId = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            if (taskId != null && !taskId.isBlank()) {
                ids.add(taskId);
            }
        }
        return ids;
    }

    /**
     * 基于多上游窗口合并后的聚合输出构建供 {@code trigger.when} 求值的上下文映射。
     *
     * @param baseCtx 基础上下文
     * @param mergedOutputs 多上游聚合输出
     * @return 更新 {@code trigger.outputs} 后的求值上下文
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> buildMergedWhenContext(
        Map<String, Object> baseCtx,
        Map<String, Object> mergedOutputs
    ) {
        Map<String, Object> copy = new LinkedHashMap<>(baseCtx);
        Object rawTrigger = copy.get("trigger");
        Map<String, Object> triggerMap = rawTrigger instanceof Map<?, ?> m
            ? new LinkedHashMap<>((Map<String, Object>) m)
            : new LinkedHashMap<>();
        triggerMap.put("outputs", mergedOutputs);
        copy.put("trigger", triggerMap);
        return copy;
    }

    /**
     * 按窗口载荷中所有已满足上游依赖的稳定排序拼接签名，用于生成不依赖整点桶的确定性幂等下游实例编号。
     *
     * @param payload 已达标窗口载荷快照
     * @return 稳定签名文本
     */
    private static String buildMatchedExecutionSignature(Map<String, Object> payload) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Object> entry : payload.entrySet()) {
            if (entry.getKey().startsWith("_") || !(entry.getValue() instanceof Map<?, ?> depMap)) {
                continue;
            }
            Object execId = depMap.get("executionId");
            parts.add(entry.getKey() + "=" + (execId == null ? "" : String.valueOf(execId)));
        }
        Collections.sort(parts);
        return String.join("|", parts);
    }

    /**
     * 短事务 CAS 提交阶段返回结果。
     */
    private static class CasCommitOutcome {
        private boolean committed;
        private List<OutboundAction> actionsToDispatch;
        private OutboundAction dequeuedAction;

        /**
         * 构造 CAS 提交结果。
         *
         * @param committed 是否提交成功
         * @param actionsToDispatch 本次提交的待发外部动作列表
         * @param dequeuedAction 若终态出队了下一排队实例则非空
         */
        private CasCommitOutcome(
            boolean committed,
            List<OutboundAction> actionsToDispatch,
            OutboundAction dequeuedAction
        ) {
            this.committed = committed;
            this.actionsToDispatch = actionsToDispatch;
            this.dequeuedAction = dequeuedAction;
        }

        /**
         * 构造 CAS 冲突结果。
         *
         * @return 未提交冲突结果
         */
        private static CasCommitOutcome conflict() {
            return new CasCommitOutcome(false, List.of(), null);
        }

        /**
         * 构造 CAS 提交成功结果。
         *
         * @param actions 本次提交的待发外部动作
         * @param dequeuedAction 可选的队头出队启动动作
         * @return 提交成功结果
         */
        private static CasCommitOutcome committed(List<OutboundAction> actions, OutboundAction dequeuedAction) {
            return new CasCommitOutcome(true, actions, dequeuedAction);
        }
    }
}
