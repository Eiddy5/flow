package org.flow.core.runtime.engine;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

import org.flow.core.models.Label;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.ExecutionMetadata;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.models.flows.check.Check;
import org.flow.core.runtime.engine.support.EngineExpressionEvaluator;
import org.flow.core.runtime.engine.support.EngineInputResolver;
import org.flow.core.runtime.engine.support.EngineStateStore;
import org.flow.core.runtime.events.DelayRequest;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.OutboundAction;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.FlowCheckBlockedException;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.model.Snapshot;
import org.flow.core.runtime.persistence.ExecutionCasRepository;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.persistence.OutboundDispatchCoordinator;
import org.flow.core.runtime.ports.FlowChildExecutionSpawner;
import org.flow.core.runtime.ports.FlowTransportPort;
import org.flow.core.serializers.JacksonMapper;
import org.flow.core.services.LabelService;
import org.flow.core.utils.ListUtils;
import org.flow.core.validations.FlowValidationService;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.paas.common.util.StringUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;

/**
 * 统一执行实例启动协调器：收口手动创建、指定重放、子流程派生、循环子执行、定时触发、
 * 上游完成触发与外部回调触发的全部启动链路，在短事务外完成版本加载、草稿校验、16 类非文件输入解析
 * 与 {@code Check} 启动前检查，在短事务内通过顾问锁与部分索引完成流程级并发限流占槽及幂等入库，
 * 事务提交后同步派发初始启动动作并 CAS 销账。
 */
@Singleton
@FlowDatasourceEnabled
public class ExecutionStartCoordinator implements FlowChildExecutionSpawner {
    private static final String DELAY_PURPOSE_DELAYED_START = "DELAYED_START";
    private static final String PENDING_KEY_DISPATCH_PREFIX = "dispatch:";
    private static final String PENDING_KEY_CONTROL_PREFIX = "ctrl:";
    private static final int MAX_DEQUEUE_CAS_ATTEMPTS = 16;
    private static final int MAX_SUBFLOW_RESTART_CAS_ATTEMPTS = 3;
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionStartCoordinator.class);

    private FlowDefinitionRepository flowDefinitionRepository;
    private ExecutionCasRepository executionCasRepository;
    private Provider<OutboundDispatchCoordinator> outboundDispatchCoordinatorProvider;
    private FlowTransportPort transportPort;
    private FlowAdvanceEngine advanceEngine;
    private FlowValidationService flowValidationService;
    private EngineExpressionEvaluator expressionEvaluator;
    private EngineInputResolver inputResolver;
    private JooqDSLContextWrapper dslContextWrapper;
    private FlowClock clock;

    /**
     * 使用仓储、校验服务、状态机、传输端口、延迟解析的外部动作协调器（避免与 {@link OutboundDispatchCoordinator}
     * 循环依赖）、事务包装器与可控时钟构造启动协调器。
     *
     * @param flowDefinitionRepository 流程定义仓储；不能为 {@code null}
     * @param executionCasRepository 执行实例 CAS 仓储；不能为 {@code null}
     * @param outboundDispatchCoordinatorProvider 外部动作同步投递与销账协调器延迟提供者；允许为 {@code null}
     * @param transportPort 同步消息传输端口（用于子流程启动失败快速回流父执行）；允许为 {@code null}
     * @param advanceEngine 无锁编排状态机（用于 {@code Subflow.restartBehavior=RETRY_FAILED} 原位重启）；允许为 {@code null}
     * @param flowValidationService 零污染统一流程校验服务；不能为 {@code null}
     * @param expressionEvaluator 表达式求值器；为 {@code null} 时使用默认独立实例
     * @param inputResolver 16 类非文件输入解析器；为 {@code null} 时自动构建
     * @param dslContextWrapper jOOQ 事务包装器；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     */
    @Inject
    public ExecutionStartCoordinator(
        FlowDefinitionRepository flowDefinitionRepository,
        ExecutionCasRepository executionCasRepository,
        @Nullable Provider<OutboundDispatchCoordinator> outboundDispatchCoordinatorProvider,
        @Nullable FlowTransportPort transportPort,
        @Nullable FlowAdvanceEngine advanceEngine,
        FlowValidationService flowValidationService,
        @Nullable EngineExpressionEvaluator expressionEvaluator,
        @Nullable EngineInputResolver inputResolver,
        JooqDSLContextWrapper dslContextWrapper,
        FlowClock clock
    ) {
        this.flowDefinitionRepository = Objects.requireNonNull(flowDefinitionRepository, "flowDefinitionRepository must not be null");
        this.executionCasRepository = Objects.requireNonNull(executionCasRepository, "executionCasRepository must not be null");
        this.outboundDispatchCoordinatorProvider = outboundDispatchCoordinatorProvider;
        this.transportPort = transportPort;
        this.advanceEngine = advanceEngine;
        this.flowValidationService = Objects.requireNonNull(flowValidationService, "flowValidationService must not be null");
        this.expressionEvaluator = expressionEvaluator != null ? expressionEvaluator : EngineExpressionEvaluator.standalone();
        this.inputResolver = inputResolver != null ? inputResolver : new EngineInputResolver(this.expressionEvaluator);
        this.dslContextWrapper = Objects.requireNonNull(dslContextWrapper, "dslContextWrapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * 兼容直接传入 {@link OutboundDispatchCoordinator} 的非注入构造器，便于单元测试直接实例化。
     *
     * @param flowDefinitionRepository 流程定义仓储；不能为 {@code null}
     * @param executionCasRepository 执行实例 CAS 仓储；不能为 {@code null}
     * @param outboundDispatchCoordinator 外部动作同步投递与销账协调器；允许为 {@code null}
     * @param flowValidationService 零污染统一流程校验服务；不能为 {@code null}
     * @param expressionEvaluator 表达式求值器；为 {@code null} 时使用默认独立实例
     * @param inputResolver 16 类非文件输入解析器；为 {@code null} 时自动构建
     * @param dslContextWrapper jOOQ 事务包装器；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     */
    public ExecutionStartCoordinator(
        FlowDefinitionRepository flowDefinitionRepository,
        ExecutionCasRepository executionCasRepository,
        @Nullable OutboundDispatchCoordinator outboundDispatchCoordinator,
        FlowValidationService flowValidationService,
        @Nullable EngineExpressionEvaluator expressionEvaluator,
        @Nullable EngineInputResolver inputResolver,
        JooqDSLContextWrapper dslContextWrapper,
        FlowClock clock
    ) {
        this(
            flowDefinitionRepository,
            executionCasRepository,
            outboundDispatchCoordinator == null ? null : () -> outboundDispatchCoordinator,
            null,
            FlowAdvanceEngine.standalone(clock),
            flowValidationService,
            expressionEvaluator,
            inputResolver,
            dslContextWrapper,
            clock
        );
    }

    /**
     * 同步执行完整的流程启动管线：版本解析与可用性校验 → 草稿校验 → 16 类非文件输入解析校验 →
     * {@code Check} 前检优先级裁决 → 短事务并发限流占槽与幂等入库 → 事务外同步派发初始动作并 CAS 销账。
     *
     * @param request 统一启动请求；不能为 {@code null}
     * @return 启动结果（含落库后的领域执行对象及是否为幂等吸收重复请求）
     * @throws NoSuchElementException 当目标流程或指定版本不存在或已软删除时抛出
     * @throws IllegalStateException 当目标流程处于禁用态时抛出
     * @throws jakarta.validation.ConstraintViolationException 当草稿流程校验失败或输入解析校验失败时抛出
     * @throws FlowCheckBlockedException 当启动前检查命中 {@code BLOCK_EXECUTION} 或表达式求值异常时抛出
     * @throws FlowConflictException 当同企业内自定义实例编号已存在且非幂等模式时抛出
     */
    public StartOutcome startSync(StartRequest request) {
        Objects.requireNonNull(request, "request must not be null");

        String tenantId = request.tenantId();
        String flowId = request.flowId();
        long now = clock.nowMillis();

        // 1. 解析并校验目标流程版本（未指定版本自动跳过草稿，RUN-01 ~ RUN-05）
        FlowWithSource flow = resolveExecutableFlow(request);
        if (flow.isDraft()) {
            flowValidationService.validateFlow(flow, null, tenantId);
        }

        String executionId = request.executionId() != null ? request.executionId() : StringUtil.newId();
        String originalId = (request.originalExecutionId() != null && !request.originalExecutionId().isBlank())
            ? request.originalExecutionId()
            : executionId;

        // 2. 合并变量、标签与解析 16 类非文件输入（循环子执行与重放预构建快照跳过重复输入解析与前检）
        Execution preparedExecution;
        CheckEvaluation checkEval = CheckEvaluation.passed();
        if (request.prebuiltExecution() != null) {
            preparedExecution = request.prebuiltExecution();
            if (request.actorId() != null && !request.actorId().isBlank()) {
                EngineStateStore store = EngineStateStore.load(preparedExecution);
                store.setActorId(request.actorId());
                preparedExecution = store.writeInto(preparedExecution);
            }
        } else {
            Map<String, Object> mergedVariables = new LinkedHashMap<>();
            if (flow.getVariables() != null) {
                mergedVariables.putAll(flow.getVariables());
            }
            if (!request.initialVariables().isEmpty()) {
                mergedVariables.putAll(request.initialVariables());
            }

            List<Label> mergedLabels = LabelService.forExecution(flow, new ArrayList<>(request.labels()), executionId);
            Map<String, Object> baseContext = buildPreStartContext(flow, executionId, originalId, mergedVariables, mergedLabels, request, now);

            Map<String, Object> resolvedInputs;
            if (request.kind() == ExecutionKind.LOOP) {
                resolvedInputs = new LinkedHashMap<>(request.inputs());
            } else {
                resolvedInputs = inputResolver.resolveAndValidateInputs(flow.getInputs(), request.inputs(), baseContext);
                checkEval = evaluateChecks(flow, baseContext, resolvedInputs);
                if (checkEval.behavior == Check.Behavior.BLOCK_EXECUTION) {
                    throw FlowCheckBlockedException.blocked(flowId, Check.Behavior.BLOCK_EXECUTION.name(), checkEval.messages);
                }
            }

            ExecutionMetadata metadata = ExecutionMetadata.builder()
                .attemptNumber(request.attemptNumber())
                .originalCreatedDate(Instant.ofEpochMilli(now))
                .executionDepth(request.executionDepth())
                .build();
            State initialState = createState(State.Type.CREATED, now);
            org.flow.core.models.executions.ExecutionKind domainKind = request.kind() == ExecutionKind.LOOP
                ? org.flow.core.models.executions.ExecutionKind.LOOP
                : null;

            preparedExecution = new Execution(
                tenantId,
                executionId,
                flowId,
                flow.getRevision() == null ? 1 : flow.getRevision(),
                List.of(),
                resolvedInputs,
                mergedLabels,
                mergedVariables,
                initialState,
                request.parentExecutionId(),
                originalId,
                request.trigger(),
                false,
                metadata,
                request.scheduleAtMillis() == null ? null : Instant.ofEpochMilli(request.scheduleAtMillis()),
                null,
                null,
                domainKind,
                null,
                null
            );
            // P1-12: 持久化启动操作者标识，供后续所有异步叶子任务透传至 FlowSessionResolver
            if (request.actorId() != null && !request.actorId().isBlank()) {
                EngineStateStore store = EngineStateStore.load(preparedExecution);
                store.setActorId(request.actorId());
                preparedExecution = store.writeInto(preparedExecution);
            }
        }

        // 3. 解析流程级并发限流策略（LOOP 子执行不参与流程级并发实例限流，避免死锁父循环）
        ConcurrencyPolicy concurrencyPolicy = request.kind() == ExecutionKind.LOOP
            ? null
            : (request.concurrencyOverride() != null
                ? request.concurrencyOverride()
                : ConcurrencyPolicy.resolveFromFlow(flow).orElse(null));

        // 4. 短事务内：必要时获取顾问锁检查并发配额 -> insertIfAbsent 原子落库
        CheckEvaluation finalCheckEval = checkEval;
        Execution basePreparedExecution = preparedExecution;
        TxStartResult txResult = dslContextWrapper.transactionResult(configuration -> {
            DSLContext dsl = DSL.using(configuration);
            State.Type targetState = State.Type.CREATED;
            Long queuedSeq = null;
            Long endDate = null;

            if (finalCheckEval.behavior == Check.Behavior.FAIL_EXECUTION) {
                targetState = State.Type.FAILED;
                endDate = now;
            } else if (concurrencyPolicy != null) {
                executionCasRepository.lockFlowConcurrency(dsl, tenantId, flowId);
                int activeCount = executionCasRepository.countActiveForFlow(dsl, tenantId, flowId);
                if (activeCount >= concurrencyPolicy.limit()) {
                    switch (concurrencyPolicy.behavior()) {
                        case QUEUE -> {
                            targetState = State.Type.QUEUED;
                            queuedSeq = executionCasRepository.allocateNextQueuedSeq(dsl, tenantId, flowId);
                        }
                        case CANCEL -> {
                            targetState = State.Type.CANCELLED;
                            endDate = now;
                        }
                        case FAIL -> {
                            targetState = State.Type.FAILED;
                            endDate = now;
                        }
                    }
                }
            }

            Execution toPersist = targetState == State.Type.CREATED
                ? basePreparedExecution
                : basePreparedExecution.toBuilder().state(createState(targetState, now)).build();

            String pendingKey = null;
            List<OutboundAction> initialActions = List.of();
            Map<String, List<OutboundAction>> pendingMap = Collections.emptyMap();

            if (targetState == State.Type.CREATED) {
                String startEventId = StringUtil.newId();
                pendingKey = pendingKeyForStart(startEventId);
                OutboundAction startAction;
                if (request.scheduleAtMillis() != null && request.scheduleAtMillis() > now) {
                    // P0-1 (CTL-34): 持久化 delayedStartDelayId 到 EngineStateStore，支持 DELAY_FIRED 唤醒与 kill() 取消
                    String delayId = StringUtil.newId();
                    String workflowId = DelayRequest.delayWorkflowId(tenantId, executionId, null, delayId);
                    EngineStateStore delayStore = EngineStateStore.load(toPersist);
                    delayStore.setDelayedStartDelay(delayId, workflowId);
                    toPersist = delayStore.writeInto(toPersist);
                    startAction = OutboundAction.scheduleDelay(
                        DelayRequest.from(
                            workflowId,
                            tenantId,
                            executionId,
                            null,
                            delayId,
                            request.scheduleAtMillis(),
                            DELAY_PURPOSE_DELAYED_START
                        )
                    );
                } else {
                    startAction = OutboundAction.advance(
                        FlowAdvanceEvent.start(startEventId, tenantId, executionId, now)
                    );
                }
                initialActions = List.of(startAction);
                pendingMap = Map.of(pendingKey, initialActions);
            }

            ExecutionEnvelope envelope = ExecutionEnvelope.from(
                toPersist,
                request.kind(),
                request.parentExecutionId(),
                originalId,
                request.parentTaskRunId(),
                request.loopRun(),
                queuedSeq,
                request.awaitingCaller(),
                null,
                now,
                endDate,
                now,
                null,
                pendingMap,
                List.of()
            );

            boolean inserted = executionCasRepository.insertIfAbsent(dsl, envelope);
            if (!inserted) {
                if (request.idempotentExecutionId()) {
                    Execution existing = executionCasRepository.loadEnvelope(dsl, tenantId, executionId)
                        .map(ExecutionEnvelope::execution)
                        .orElse(toPersist);
                    return new TxStartResult(existing, true, null, List.of());
                }
                throw FlowConflictException.duplicateExecutionId(tenantId, executionId);
            }
            return new TxStartResult(toPersist, false, pendingKey, initialActions);
        });

        // 5. 事务提交后同步派发初始动作并 CAS 销账（C2 崩溃窗口由 pending_actions 空索引兜底）
        OutboundDispatchCoordinator coordinator = resolveOutboundCoordinator();
        if (!txResult.duplicatedIgnored
            && txResult.pendingKey != null
            && !txResult.initialActions.isEmpty()
            && coordinator != null) {
            coordinator.dispatchAndClearPending(
                tenantId,
                executionId,
                txResult.pendingKey,
                txResult.initialActions
            );
        }

        return StartOutcome.from(txResult.execution, txResult.duplicatedIgnored);
    }

    /**
     * 按持久化于 {@code OutboundAction.SPAWN_CHILD} 的 JSON 载荷幂等派生子执行实例
     *（{@code Subflow}/{@code Loop}/{@code CREATE_NEW_EXECUTION}）或原位重启原失败子流程实例
     *（{@code Subflow.restartBehavior=RETRY_FAILED}），实现 C2/C4 崩溃窗口零丢单（#33 P0-5 / P1-13）。
     *
     * @param payloadJson 序列化后的 {@link ChildExecutionSpec} JSON 字符串；不能为 {@code null} 或空白
     * @throws IllegalArgumentException 当载荷为空白或 JSON 格式非法时抛出
     */
    @Override
    public void spawnFromPayload(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            throw new IllegalArgumentException("payloadJson must not be blank");
        }
        ChildExecutionSpec spec;
        try {
            spec = JacksonMapper.ofJson().readValue(payloadJson, ChildExecutionSpec.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to decode ChildExecutionSpec payloadJson: " + e.getMessage(), e);
        }
        if (spec == null) {
            throw new IllegalArgumentException("Decoded ChildExecutionSpec must not be null");
        }

        if (spec.restartExisting()) {
            restartExistingSubflow(spec);
            return;
        }

        try {
            StartOutcome outcome = startSync(StartRequest.fromChildSpec(spec));
            State.Type initialState = outcome.execution().getState().getCurrent();
            if (spec.kind() == ExecutionKind.SUBFLOW && spec.waitForCompletion() && initialState.isTerminated()) {
                emitSubflowEndedToParent(spec, initialState, Collections.emptyMap());
            }
        } catch (Exception e) {
            LOG.warn(
                "Failed to spawn child execution '{}' (kind={}, targetFlow={}) for parent '{}': {}",
                spec.executionId(),
                spec.kind(),
                spec.flowId(),
                spec.parentExecutionId(),
                e.getMessage()
            );
            if (spec.kind() == ExecutionKind.SUBFLOW && spec.waitForCompletion() && spec.parentTaskRunId() != null) {
                emitSubflowEndedToParent(spec, State.Type.FAILED, Collections.emptyMap());
            } else if (spec.kind() == ExecutionKind.LOOP && spec.parentTaskRunId() != null) {
                emitLoopEndedToParent(spec, State.Type.FAILED);
            }
        }
    }

    /**
     * 按 {@code Subflow.restartBehavior=RETRY_FAILED} 原位重启原失败子流程实例（{@code INT-16}）；
     * 若子实例已处于活跃态则幂等跳过，若子实例丢失或无法重启则回流 {@code SUBFLOW_ENDED(FAILED)}。
     *
     * @param spec 标记 {@code restartExisting = true} 的子流程重启规格
     */
    private void restartExistingSubflow(ChildExecutionSpec spec) {
        FlowAdvanceEngine engine = advanceEngine != null ? advanceEngine : FlowAdvanceEngine.standalone(clock);
        String tenantId = spec.tenantId();
        String childExecId = spec.executionId();

        for (int attempt = 0; attempt < MAX_SUBFLOW_RESTART_CAS_ATTEMPTS; attempt++) {
            Optional<ExecutionEnvelope> childEnvOpt = executionCasRepository.loadEnvelope(tenantId, childExecId);
            if (childEnvOpt.isEmpty()) {
                emitSubflowEndedToParent(spec, State.Type.FAILED, Collections.emptyMap());
                return;
            }
            ExecutionEnvelope childEnv = childEnvOpt.get();
            State.Type currentState = childEnv.execution().getState().getCurrent();
            if (currentState == State.Type.RESTARTED || currentState == State.Type.RUNNING || currentState == State.Type.QUEUED) {
                // C2/C4 重放幂等：原失败子实例已被成功重启
                return;
            }
            if (currentState != State.Type.FAILED) {
                if (currentState.isTerminated()) {
                    emitSubflowEndedToParent(
                        spec,
                        currentState,
                        childEnv.outputs() == null ? Collections.emptyMap() : childEnv.outputs()
                    );
                }
                return;
            }

            int childRev = childEnv.execution().getFlowRevision() == null ? 1 : childEnv.execution().getFlowRevision();
            Optional<FlowWithSource> childFlowOpt = flowDefinitionRepository.findByRevision(
                tenantId,
                childEnv.execution().getFlowId(),
                childRev,
                true
            );
            if (childFlowOpt.isEmpty()) {
                emitSubflowEndedToParent(spec, State.Type.FAILED, Collections.emptyMap());
                return;
            }
            FlowWithSource childFlow = childFlowOpt.get();
            long now = clock.nowMillis();
            String restartEventId = StringUtil.newId();
            AdvanceResult restartResult = engine.applyControl(
                childEnv,
                childFlow,
                ControlIntent.restart(restartEventId, spec.actorId(), null, now),
                List.of()
            );

            List<OutboundAction> actions = new ArrayList<>(restartResult.outboundActions());
            actions.addAll(FlowAdvanceProcessor.toSpawnChildActions(restartResult.childExecutions()));
            String pendingKey = PENDING_KEY_CONTROL_PREFIX + restartEventId;
            ExecutionEnvelope toPersist = restartResult.envelope().withPendingActionAdded(pendingKey, actions, now);

            Optional<Snapshot> swapped = dslContextWrapper.transactionResult(configuration ->
                executionCasRepository.compareAndSwap(DSL.using(configuration), toPersist, childEnv.snapshot())
            );
            if (swapped.isPresent()) {
                OutboundDispatchCoordinator coordinator = resolveOutboundCoordinator();
                if (coordinator != null && !actions.isEmpty()) {
                    coordinator.dispatchAndClearPending(tenantId, childExecId, pendingKey, actions);
                }
                return;
            }
        }
        throw FlowConflictException.casConflict(tenantId, childExecId);
    }

    /**
     * 安全获取可选的 {@link OutboundDispatchCoordinator} 实例。
     *
     * @return 外部动作协调器；未装配时返回 {@code null}
     */
    private OutboundDispatchCoordinator resolveOutboundCoordinator() {
        return outboundDispatchCoordinatorProvider == null ? null : outboundDispatchCoordinatorProvider.get();
    }

    /**
     * 在同步子流程启动失败或立即终结时向父执行发送 {@code SUBFLOW_ENDED} 回流事件。
     *
     * @param spec 子执行规格
     * @param childState 子执行终态
     * @param outputs 子执行输出
     */
    private void emitSubflowEndedToParent(ChildExecutionSpec spec, State.Type childState, Map<String, Object> outputs) {
        if (transportPort == null || spec.parentTaskRunId() == null) {
            return;
        }
        transportPort.publishAdvanceSync(
            FlowAdvanceEvent.subflowEnded(
                StringUtil.newId(),
                spec.tenantId(),
                spec.parentExecutionId(),
                spec.parentTaskRunId(),
                spec.executionId(),
                childState,
                outputs,
                clock.nowMillis()
            )
        );
    }

    /**
     * 在循环子执行启动失败时向父执行发送 {@code LOOP_ENDED} 回流事件。
     *
     * @param spec 循环子执行规格
     * @param childState 子执行终态
     */
    private void emitLoopEndedToParent(ChildExecutionSpec spec, State.Type childState) {
        if (transportPort == null || spec.parentTaskRunId() == null) {
            return;
        }
        transportPort.publishAdvanceSync(
            FlowAdvanceEvent.loopEnded(
                StringUtil.newId(),
                spec.tenantId(),
                spec.parentExecutionId(),
                spec.parentTaskRunId(),
                spec.executionId(),
                childState,
                Collections.emptyMap(),
                clock.nowMillis()
            )
        );
    }

    /**
     * 生成启动或排队出队动作在 {@code executions.pending_actions} 中使用的独立销账键，
     * 使其与出站 {@code FlowAdvanceEvent.start(startEventId, ...)} 的 {@code eventId} 严格分离，
     * 防止同步派发销账写入 {@code recent_event_ids} 后触发 C6 去重窗误杀真正到达的 {@code START} 推进事件。
     *
     * @param startEventId 启动推进事件标识（或延迟启动标识）；不能为 {@code null} 或空白
     * @return 以 {@code dispatch:} 为前缀的 {@code pending_actions} 销账键
     */
    public static String pendingKeyForStart(String startEventId) {
        if (startEventId == null || startEventId.isBlank()) {
            throw new IllegalArgumentException("startEventId must not be blank");
        }
        return PENDING_KEY_DISPATCH_PREFIX + startEventId;
    }

    /**
     * 在终态短事务内先加流程级并发顾问锁检查活跃实例数，若有空余名额则按 {@code queued_seq ASC}
     * 取出队头 {@code QUEUED} 实例，通过 {@code xmin::text} CAS 将其推进为 {@code CREATED}、
     * 清空 {@code queued_seq} 并将待发 {@code START} 动作持久化进队头实例的 {@code pending_actions}，
     * 最后返回该 {@code START} 动作供事务提交后派发。
     *
     * @param dsl 调用方传入的终态事务 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 成功出队时返回包含待发 {@code START} 动作的 {@link Optional}；无空余名额或无排队实例时返回空
     */
    public Optional<OutboundAction> dequeueNextOnTerminal(DSLContext dsl, String tenantId, String flowId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (flowId == null || flowId.isBlank()) {
            throw new IllegalArgumentException("flowId must not be blank");
        }

        executionCasRepository.lockFlowConcurrency(dsl, tenantId, flowId);

        Optional<FlowWithSource> latestFlow = flowDefinitionRepository.findLatestPublished(dsl, tenantId, flowId);
        Optional<ConcurrencyPolicy> policy = latestFlow.flatMap(ConcurrencyPolicy::resolveFromFlow);
        if (policy.isPresent()) {
            int activeCount = executionCasRepository.countActiveForFlow(dsl, tenantId, flowId);
            if (activeCount >= policy.get().limit()) {
                return Optional.empty();
            }
        }

        // P1-16 (CON-02 竞态): 队头恰被并发 kill 时 CAS 返回空，循环重捞下一队头直至成功或队空
        for (int attempt = 0; attempt < MAX_DEQUEUE_CAS_ATTEMPTS; attempt++) {
            Optional<ExecutionEnvelope> oldestOpt = executionCasRepository.pollOldestQueued(dsl, tenantId, flowId);
            if (oldestOpt.isEmpty()) {
                return Optional.empty();
            }

            ExecutionEnvelope queuedEnvelope = oldestOpt.get();
            long now = clock.nowMillis();
            Execution queuedExec = queuedEnvelope.execution();
            State createdState = transitionState(queuedExec.getState(), State.Type.CREATED, now);
            Execution dequeuedExec = queuedExec.toBuilder().state(createdState).build();

            String startEventId = StringUtil.newId();
            OutboundAction startAction = OutboundAction.advance(
                FlowAdvanceEvent.start(startEventId, tenantId, dequeuedExec.getId(), now)
            );
            ExecutionEnvelope updatedEnvelope = queuedEnvelope
                .withExecution(dequeuedExec, now)
                .withLifecycleFields(null, null, queuedEnvelope.outputs(), now)
                .withPendingActionAdded(pendingKeyForStart(startEventId), List.of(startAction), now);

            Optional<Snapshot> casResult = executionCasRepository.compareAndSwap(dsl, updatedEnvelope, queuedEnvelope.snapshot());
            if (casResult.isPresent()) {
                return Optional.of(startAction);
            }
        }
        return Optional.empty();
    }

    /**
     * 在短事务内为失败原位重启（{@code ExecutionService.restart}，{@code CON-06}）评估流程级并发限流：
     * 若流程配置了并发限流，则先加 {@code pg_advisory_xact_lock} 并检查活跃实例数，
     * 返回放行、排队（附分配的 {@code queuedSeq}）、取消或失败裁决。
     *
     * @param dsl 调用方传入的事务 jOOQ 上下文；不能为 {@code null}
     * @param flow 目标流程定义；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @return 并发限流裁决结果
     */
    public ConcurrencyDecision evaluateConcurrencyOnRestart(DSLContext dsl, FlowWithSource flow, String tenantId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        Objects.requireNonNull(flow, "flow must not be null");
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        Optional<ConcurrencyPolicy> policyOpt = ConcurrencyPolicy.resolveFromFlow(flow);
        if (policyOpt.isEmpty()) {
            return ConcurrencyDecision.allow();
        }
        ConcurrencyPolicy policy = policyOpt.get();
        executionCasRepository.lockFlowConcurrency(dsl, tenantId, flow.getId());
        int activeCount = executionCasRepository.countActiveForFlow(dsl, tenantId, flow.getId());
        if (activeCount < policy.limit()) {
            return ConcurrencyDecision.allow();
        }
        return switch (policy.behavior()) {
            case QUEUE -> ConcurrencyDecision.queue(executionCasRepository.allocateNextQueuedSeq(dsl, tenantId, flow.getId()));
            case CANCEL -> ConcurrencyDecision.cancel();
            case FAIL -> ConcurrencyDecision.fail();
        };
    }

    /**
     * 流程级并发限流裁决结果，供 {@code ExecutionService.restart()} 复用（{@code CON-06}）。
     *
     * @param outcome 裁决结果类型；不能为 {@code null}
     * @param queuedSeq 裁决为 {@link Outcome#QUEUE} 时分配的单调排队序号；其余情况为 {@code null}
     */
    public record ConcurrencyDecision(Outcome outcome, Long queuedSeq) {
        /**
         * 并发限流裁决类型枚举。
         */
        public enum Outcome {
            /** 未超限，允许立即重启运行。 */
            ALLOW,
            /** 超限排队，置为 {@code QUEUED} 并等待前序释放名额。 */
            QUEUE,
            /** 超限取消，直接收敛为 {@code CANCELLED}。 */
            CANCEL,
            /** 超限失败，直接维持或收敛为 {@code FAILED}。 */
            FAIL
        }

        /**
         * 紧凑构造方法，校验裁决结果非空且排队序号一致性。
         *
         * @param outcome 裁决结果类型；不能为 {@code null}
         * @param queuedSeq 排队序号；{@link Outcome#QUEUE} 时不能为 {@code null}
         * @throws NullPointerException 当 {@code outcome} 为 {@code null} 或 {@code QUEUE} 缺失序号时抛出
         */
        public ConcurrencyDecision {
            Objects.requireNonNull(outcome, "outcome must not be null");
            if (outcome == Outcome.QUEUE) {
                Objects.requireNonNull(queuedSeq, "queuedSeq is required for QUEUE decision");
            }
        }

        /**
         * 创建并发限流裁决结果实例。外部调用方必须通过本工厂或语义工厂构造，不得直接调用构造方法。
         *
         * @param outcome 裁决结果类型；不能为 {@code null}
         * @param queuedSeq 排队序号；仅 {@link Outcome#QUEUE} 非空
         * @return 不可变的 {@link ConcurrencyDecision} 实例
         */
        public static ConcurrencyDecision from(Outcome outcome, Long queuedSeq) {
            return new ConcurrencyDecision(outcome, queuedSeq);
        }

        /**
         * 返回放行裁决（{@link Outcome#ALLOW}）。
         *
         * @return 放行裁决
         */
        public static ConcurrencyDecision allow() {
            return from(Outcome.ALLOW, null);
        }

        /**
         * 返回排队裁决（{@link Outcome#QUEUE}）。
         *
         * @param queuedSeq 分配的单调递增排队序号
         * @return 排队裁决
         */
        public static ConcurrencyDecision queue(long queuedSeq) {
            return from(Outcome.QUEUE, queuedSeq);
        }

        /**
         * 返回直接取消裁决（{@link Outcome#CANCEL}）。
         *
         * @return 取消裁决
         */
        public static ConcurrencyDecision cancel() {
            return from(Outcome.CANCEL, null);
        }

        /**
         * 返回直接失败裁决（{@link Outcome#FAIL}）。
         *
         * @return 失败裁决
         */
        public static ConcurrencyDecision fail() {
            return from(Outcome.FAIL, null);
        }
    }

    /**
     * 解析并校验目标可执行流程定义：未指定版本取最新非草稿正式版，指定版本时先确认流程未被整体删除再精确读取。
     *
     * @param request 启动请求
     * @return 可执行流程定义
     * @throws NoSuchElementException 当流程不存在或已删除时抛出
     * @throws IllegalStateException 当流程已禁用时抛出
     */
    private FlowWithSource resolveExecutableFlow(StartRequest request) {
        FlowWithSource flow;
        if (request.preloadedFlow() != null) {
            flow = request.preloadedFlow();
            if (flow.isDeleted()) {
                throw new NoSuchElementException("Requested Flow '" + request.flowId() + "' is deleted");
            }
        } else if (request.flowRevision() != null) {
            Optional<FlowWithSource> latest = flowDefinitionRepository.findLatest(request.tenantId(), request.flowId());
            if (latest.isEmpty() || latest.get().isDeleted()) {
                throw new NoSuchElementException("Requested Flow '" + request.flowId() + "' is not found");
            }
            flow = flowDefinitionRepository.findByRevision(request.tenantId(), request.flowId(), request.flowRevision(), false)
                .orElseThrow(() -> new NoSuchElementException(
                    "Requested Flow '" + request.flowId() + "' revision " + request.flowRevision() + " is not found"
                ));
        } else {
            flow = flowDefinitionRepository.findLatestPublished(request.tenantId(), request.flowId())
                .orElseThrow(() -> new NoSuchElementException("Requested Flow '" + request.flowId() + "' is not found"));
        }

        if (flow.isDisabled()) {
            throw new IllegalStateException("Requested Flow '" + flow.getId() + "' is disabled");
        }
        return flow;
    }

    /**
     * 按严格布尔语义求值流程的全部 {@code Check} 启动前检查，并按 {@code BLOCK_EXECUTION > FAIL_EXECUTION > CREATE_EXECUTION}
     * 优先级裁决最终行为；任意表达式求值异常强制降级为 {@code BLOCK_EXECUTION}（{@code RUN-08}~{@code RUN-11}）。
     *
     * @param flow 目标流程定义
     * @param baseContext 基础启动上下文
     * @param resolvedInputs 已解析完成的输入映射
     * @return 启动前检查聚合裁决结果
     */
    private CheckEvaluation evaluateChecks(
        FlowWithSource flow,
        Map<String, Object> baseContext,
        Map<String, Object> resolvedInputs
    ) {
        List<Check> checks = ListUtils.emptyOnNull(flow.getChecks());
        if (checks.isEmpty()) {
            return CheckEvaluation.passed();
        }
        Map<String, Object> evalContext = new LinkedHashMap<>(baseContext);
        evalContext.put("inputs", resolvedInputs);

        List<Check> failedChecks = new ArrayList<>();
        List<String> failedMessages = new ArrayList<>();
        boolean hardBlockedByError = false;

        for (Check check : checks) {
            if (check == null) {
                continue;
            }
            try {
                boolean passed = expressionEvaluator.evaluateStrictBoolean(check.getWhen(), evalContext);
                if (!passed) {
                    failedChecks.add(check);
                    failedMessages.add(renderCheckMessage(check, evalContext));
                }
            } catch (Exception e) {
                hardBlockedByError = true;
                failedChecks.add(Check.builder()
                    .when(check.getWhen())
                    .message(check.getMessage())
                    .behavior(Check.Behavior.BLOCK_EXECUTION)
                    .style(Check.Style.ERROR)
                    .build());
                failedMessages.add("Check expression failed: " + e.getMessage());
            }
        }

        if (failedChecks.isEmpty()) {
            return CheckEvaluation.passed();
        }
        Check.Behavior resolved = hardBlockedByError
            ? Check.Behavior.BLOCK_EXECUTION
            : Check.resolveBehavior(failedChecks);
        return new CheckEvaluation(resolved, List.copyOf(failedMessages));
    }

    /**
     * 渲染单条失败检查项的提示消息（渲染失败时退回原消息文本）。
     *
     * @param check 检查定义
     * @param context 求值上下文
     * @return 提示消息
     */
    private String renderCheckMessage(Check check, Map<String, Object> context) {
        if (check.getMessage() == null || check.getMessage().isBlank()) {
            return "Pre-start check failed: " + check.getWhen();
        }
        try {
            return expressionEvaluator.renderString(check.getMessage(), context);
        } catch (Exception e) {
            return check.getMessage();
        }
    }

    /**
     * 构建启动前输入解析与 {@code Check} 求值共用的上下文变量映射。
     *
     * @param flow 流程定义
     * @param executionId 实例编号
     * @param originalId 最初源实例编号
     * @param variables 合并变量
     * @param labels 合并标签
     * @param request 启动请求
     * @param now 当前 UTC 毫秒时间
     * @return 表达式求值上下文
     */
    private Map<String, Object> buildPreStartContext(
        FlowWithSource flow,
        String executionId,
        String originalId,
        Map<String, Object> variables,
        List<Label> labels,
        StartRequest request,
        long now
    ) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        Map<String, Object> flowMap = new LinkedHashMap<>();
        flowMap.put("id", flow.getId());
        flowMap.put("revision", flow.getRevision() == null ? 1 : flow.getRevision());
        flowMap.put("tenantId", flow.getTenantId());
        ctx.put("flow", flowMap);

        Map<String, Object> execMap = new LinkedHashMap<>();
        execMap.put("id", executionId);
        execMap.put("originalId", originalId);
        execMap.put("startDate", Instant.ofEpochMilli(now));
        ctx.put("execution", execMap);

        ctx.put("vars", variables);
        ctx.put("labels", Label.toNestedMap(labels));
        if (request.trigger() != null && request.trigger().getVariables() != null) {
            ctx.put("trigger", request.trigger().getVariables());
        }
        return ctx;
    }

    /**
     * 使用可控 UTC 毫秒时间戳创建初始状态。
     *
     * @param type 状态枚举
     * @param nowMillis UTC 毫秒时间戳
     * @return 新的 {@link State}
     */
    private static State createState(State.Type type, long nowMillis) {
        List<State.History> histories = new ArrayList<>(1);
        histories.add(new State.History(type, Instant.ofEpochMilli(nowMillis)));
        return new State(type, histories);
    }

    /**
     * 使用严格单调非递减时间戳推进已有状态。
     *
     * @param prev 原状态
     * @param next 目标状态
     * @param nowMillis 当前 UTC 毫秒时间戳
     * @return 新状态
     */
    private static State transitionState(State prev, State.Type next, long nowMillis) {
        if (prev.getCurrent() == next) {
            return prev;
        }
        List<State.History> histories = new ArrayList<>(prev.getHistories());
        long lastMillis = histories.isEmpty() ? nowMillis : histories.getLast().getDate().toEpochMilli();
        long effectiveMillis = Math.max(nowMillis, lastMillis);
        histories.add(new State.History(next, Instant.ofEpochMilli(effectiveMillis)));
        return new State(next, histories);
    }

    /**
     * 启动前检查裁决内部结果。
     */
    private static class CheckEvaluation {
        private Check.Behavior behavior;
        private List<String> messages;

        /**
         * 构造前检裁决结果。
         *
         * @param behavior 最终生效行为
         * @param messages 失败提示消息列表
         */
        private CheckEvaluation(Check.Behavior behavior, List<String> messages) {
            this.behavior = behavior;
            this.messages = messages;
        }

        /**
         * 返回全部通过的前检结果。
         *
         * @return 放行结果
         */
        private static CheckEvaluation passed() {
            return new CheckEvaluation(Check.Behavior.CREATE_EXECUTION, List.of());
        }
    }

    /**
     * 短事务入库阶段返回给事务外派发阶段的内部载体。
     */
    private static class TxStartResult {
        private Execution execution;
        private boolean duplicatedIgnored;
        private String pendingKey;
        private List<OutboundAction> initialActions;

        /**
         * 构造事务落库阶段结果。
         *
         * @param execution 落库或命中的执行实例
         * @param duplicatedIgnored 是否幂等忽略
         * @param pendingKey 初始待发动作在 {@code pending_actions} 中的独立销账键；无待发动作时为 {@code null}
         * @param initialActions 初始待发动作列表
         */
        private TxStartResult(
            Execution execution,
            boolean duplicatedIgnored,
            String pendingKey,
            List<OutboundAction> initialActions
        ) {
            this.execution = execution;
            this.duplicatedIgnored = duplicatedIgnored;
            this.pendingKey = pendingKey;
            this.initialActions = initialActions;
        }
    }
}
