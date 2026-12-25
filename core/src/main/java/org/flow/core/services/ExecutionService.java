package org.flow.core.services;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.runtime.engine.AdvanceResult;
import org.flow.core.runtime.engine.ControlIntent;
import org.flow.core.runtime.engine.ExecutionStartCoordinator;
import org.flow.core.runtime.engine.FlowAdvanceEngine;
import org.flow.core.runtime.engine.FlowAdvanceProcessor;
import org.flow.core.runtime.engine.StartOutcome;
import org.flow.core.runtime.engine.StartRequest;
import org.flow.core.runtime.engine.support.EngineStateStore;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.OutboundAction;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.ExecutionSummary;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.model.NodeTrace;
import org.flow.core.runtime.model.Snapshot;
import org.flow.core.runtime.model.TaskOutputReceipt;
import org.flow.core.runtime.persistence.ExecutionCasRepository;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.persistence.OutboundDispatchCoordinator;
import org.flow.core.runtime.persistence.TaskOutputRepository;
import org.flow.core.utils.ListUtils;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.paas.common.util.StringUtil;
import org.paas.session.Session;
import org.paas.session.SessionUser;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 执行实例公开应用门面：直接接收可信宿主 {@link Session}，强校验租户与操作者隔离，
 * 将同步创建与重放统一委派至 {@link ExecutionStartCoordinator}，将暂停/定向恢复/强行终止/失败原位重启
 * 以“无锁读 → 状态机同步校验 → {@code xmin::text} 纯 CAS（最多重试 3 次，非法状态立即快败）→ 外部动作同步投递与销账”
 * 闭环落库（含终态联动广播、子执行派生落盘与重启流程级并发限流），并提供窄列分页、单列输出与单 SQL 批量节点轨迹查询。
 */
@Singleton
@FlowDatasourceEnabled
public class ExecutionService {
    /** 同步控制操作在 {@code xmin::text} CAS 并发冲突时的最大重试次数。 */
    public static final int MAX_CONTROL_CAS_RETRIES = 3;
    /** 同步控制写入 {@code pending_actions} 的独立销账键前缀，与出站推进事件 {@code eventId} 严格隔离防 C6 误杀。 */
    private static final String CONTROL_PENDING_KEY_PREFIX = "ctrl:";

    private ExecutionStartCoordinator executionStartCoordinator;
    private FlowAdvanceEngine flowAdvanceEngine;
    private ExecutionCasRepository executionCasRepository;
    private TaskOutputRepository taskOutputRepository;
    private FlowDefinitionRepository flowDefinitionRepository;
    private OutboundDispatchCoordinator outboundDispatchCoordinator;
    private JooqDSLContextWrapper dslContextWrapper;
    private FlowClock clock;

    /**
     * 使用启动协调器、无锁状态机、三张执行侧仓储、外部动作协调器、事务包装器与可控时钟构造执行服务门面。
     *
     * @param executionStartCoordinator 统一启动与出队协调器；不能为 {@code null}
     * @param flowAdvanceEngine 纯内存无锁编排状态机；不能为 {@code null}
     * @param executionCasRepository 执行实例 CAS 仓储；不能为 {@code null}
     * @param taskOutputRepository 节点产出回执仓储；不能为 {@code null}
     * @param flowDefinitionRepository 流程定义仓储；不能为 {@code null}
     * @param outboundDispatchCoordinator 外部动作同步投递与 CAS 销账协调器；允许为 {@code null}
     * @param dslContextWrapper jOOQ 事务包装器；允许为 {@code null}（纯内存单测场景）
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     * @throws NullPointerException 当核心依赖为 {@code null} 时抛出
     */
    @Inject
    public ExecutionService(
        ExecutionStartCoordinator executionStartCoordinator,
        FlowAdvanceEngine flowAdvanceEngine,
        ExecutionCasRepository executionCasRepository,
        TaskOutputRepository taskOutputRepository,
        FlowDefinitionRepository flowDefinitionRepository,
        @Nullable OutboundDispatchCoordinator outboundDispatchCoordinator,
        @Nullable JooqDSLContextWrapper dslContextWrapper,
        FlowClock clock
    ) {
        this.executionStartCoordinator = Objects.requireNonNull(executionStartCoordinator, "executionStartCoordinator must not be null");
        this.flowAdvanceEngine = Objects.requireNonNull(flowAdvanceEngine, "flowAdvanceEngine must not be null");
        this.executionCasRepository = Objects.requireNonNull(executionCasRepository, "executionCasRepository must not be null");
        this.taskOutputRepository = Objects.requireNonNull(taskOutputRepository, "taskOutputRepository must not be null");
        this.flowDefinitionRepository = Objects.requireNonNull(flowDefinitionRepository, "flowDefinitionRepository must not be null");
        this.outboundDispatchCoordinator = outboundDispatchCoordinator;
        this.dslContextWrapper = dslContextWrapper;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * 在当前会话企业下同步创建执行实例（自动生成实例编号），统一走版本解析、草稿校验、16 类非文件输入解析、
     * {@code Check} 启动前检查与流程级并发限流。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param flowId 目标流程标识；不能为 {@code null} 或空白
     * @param revision 指定版本号；为 {@code null} 时自动选取最新非草稿正式版
     * @param inputs 执行输入键值对；允许为 {@code null}
     * @return 创建落库后的领域执行实例对象
     */
    public <S extends Session<U>, U extends SessionUser> Execution create(
        S session,
        String flowId,
        @Nullable Integer revision,
        @Nullable Map<String, Object> inputs
    ) {
        return create(session, flowId, revision, null, inputs);
    }

    /**
     * 在当前会话企业下同步创建执行实例（支持同企业内自定义实例编号查重），委派 {@link ExecutionStartCoordinator#startSync}。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param flowId 目标流程标识；不能为 {@code null} 或空白
     * @param revision 指定版本号；为 {@code null} 时自动选取最新非草稿正式版
     * @param customExecutionId 可选自定义执行实例编号；非空时按企业内唯一查重，重复抛 {@link FlowConflictException}
     * @param inputs 执行输入键值对；允许为 {@code null}
     * @return 创建落库后的领域执行实例对象
     * @throws IllegalArgumentException 当会话无效或 {@code flowId} 为空白、自定义编号为空白串时抛出
     * @throws NoSuchElementException 当流程或指定版本不存在或已删除时抛出
     * @throws IllegalStateException 当目标流程已禁用时抛出
     * @throws FlowConflictException 当同企业内自定义编号已存在时抛出
     */
    public <S extends Session<U>, U extends SessionUser> Execution create(
        S session,
        String flowId,
        @Nullable Integer revision,
        @Nullable String customExecutionId,
        @Nullable Map<String, Object> inputs
    ) {
        SessionIdentity identity = requireSessionIdentity(session);
        String normalizedFlowId = requireText(flowId, "flowId");
        String normalizedCustomId = normalizeOptionalId(customExecutionId, "customExecutionId");

        StartRequest request = StartRequest.manual(
            identity.tenantId(),
            normalizedFlowId,
            revision,
            normalizedCustomId,
            inputs,
            List.of(),
            identity.actorId()
        );
        StartOutcome outcome = executionStartCoordinator.startSync(request);
        return outcome.execution();
    }

    /**
     * 同步主动暂停当前会话企业下的运行中执行实例：无锁读快照 + {@link FlowAdvanceEngine#applyControl}（仅 {@code RUNNING} 允许）
     * + {@code xmin::text} CAS 落库（冲突最多重试 3 次，重读发现状态非法立即快败抛 {@link IllegalStateException}）。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param executionId 目标执行实例编号；不能为 {@code null} 或空白
     * @return 置为 {@code PAUSED} 过渡态后的领域执行实例
     * @throws IllegalArgumentException 当会话无效或 {@code executionId} 为空白时抛出
     * @throws NoSuchElementException 当执行实例不存在或属于其他企业时抛出
     * @throws IllegalStateException 当执行实例不处于 {@code RUNNING} 状态时抛出
     * @throws FlowConflictException 当连续 3 次 CAS 写入仍发生并发写冲突时抛出
     */
    public <S extends Session<U>, U extends SessionUser> Execution pause(S session, String executionId) {
        SessionIdentity identity = requireSessionIdentity(session);
        String normalizedExecId = requireText(executionId, "executionId");
        return executeCasControl(
            identity.tenantId(),
            normalizedExecId,
            false,
            false,
            (envelope, flow, eventId, now) -> ControlOutcome.of(
                flowAdvanceEngine.applyControl(
                    envelope,
                    flow,
                    ControlIntent.pause(eventId, identity.actorId(), now),
                    null
                ),
                flow
            )
        );
    }

    /**
     * 同步恢复暂停中的执行实例（不指定步骤时适用于主动暂停或单暂停节点）。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param executionId 目标执行实例编号；不能为 {@code null} 或空白
     * @param onResumeInputs 恢复提交的输入键值对；允许为 {@code null}
     * @return 写入恢复过渡态后的领域执行实例
     */
    public <S extends Session<U>, U extends SessionUser> Execution resume(
        S session,
        String executionId,
        @Nullable Map<String, Object> onResumeInputs
    ) {
        return resume(session, executionId, null, onResumeInputs);
    }

    /**
     * 同步定向恢复当前会话企业下的暂停执行实例或指定暂停节点：同步校验 {@code PAUSED}、目标步骤 {@code PAUSED}
     * 与 {@code onResume} 输入合法性，CAS 落库并同步派发 {@code RESUME_ADVANCE} 及必要的 {@code CANCEL_DELAY}。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param executionId 目标执行实例编号；不能为 {@code null} 或空白
     * @param taskRunId 可选的目标暂停步骤运行记录标识；并行多暂停场景必填
     * @param onResumeInputs 恢复输入键值对；允许为 {@code null}
     * @return 写入恢复过渡态后的领域执行实例
     * @throws IllegalArgumentException 当会话无效或 {@code executionId} 为空白时抛出
     * @throws NoSuchElementException 当执行实例不存在或属于其他企业时抛出
     * @throws IllegalStateException 当实例或目标步骤不处于 {@code PAUSED}（含并发重复恢复）时抛出
     * @throws jakarta.validation.ConstraintViolationException 当 {@code onResume} 输入校验失败时抛出
     * @throws FlowConflictException 当连续 3 次 CAS 写入仍发生并发写冲突时抛出
     */
    public <S extends Session<U>, U extends SessionUser> Execution resume(
        S session,
        String executionId,
        @Nullable String taskRunId,
        @Nullable Map<String, Object> onResumeInputs
    ) {
        SessionIdentity identity = requireSessionIdentity(session);
        String normalizedExecId = requireText(executionId, "executionId");
        String normalizedTaskRunId = (taskRunId == null || taskRunId.isBlank()) ? null : taskRunId.trim();
        return executeCasControl(
            identity.tenantId(),
            normalizedExecId,
            false,
            false,
            (envelope, flow, eventId, now) -> ControlOutcome.of(
                flowAdvanceEngine.applyControl(
                    envelope,
                    flow,
                    ControlIntent.resume(eventId, identity.actorId(), normalizedTaskRunId, onResumeInputs, now),
                    null
                ),
                flow
            )
        );
    }

    /**
     * 同步强行终止当前会话企业下的执行实例：已处终态时幂等返回；非终态查询未终结子执行列表并由状态机
     * 推进为 {@code KILLING} 或直接收敛 {@code KILLED}（直接收敛终态时同事务释放并发配额并出队下一排队实例，
     * 并自动追加 {@code EXECUTION_TERMINATED}/{@code SUBFLOW_ENDED}/{@code LOOP_ENDED}/{@code UPSTREAM_TERMINATED}
     * 终态联动动作），CAS 落库后同步派发 {@code CHILD_KILL}、{@code BROADCAST_CONTROL(KILL)} 与 {@code CANCEL_DELAY}。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param executionId 目标执行实例编号；不能为 {@code null} 或空白
     * @return 更新为 {@code KILLING}/{@code KILLED} 或原终态的领域执行实例
     * @throws IllegalArgumentException 当会话无效或 {@code executionId} 为空白时抛出
     * @throws NoSuchElementException 当执行实例不存在或属于其他企业时抛出
     * @throws FlowConflictException 当连续 3 次 CAS 写入仍发生并发写冲突时抛出
     */
    public <S extends Session<U>, U extends SessionUser> Execution kill(S session, String executionId) {
        SessionIdentity identity = requireSessionIdentity(session);
        String normalizedExecId = requireText(executionId, "executionId");
        return executeCasControl(
            identity.tenantId(),
            normalizedExecId,
            true,
            false,
            (envelope, flow, eventId, now) -> {
                List<String> openChildren = executionCasRepository.findOpenChildren(identity.tenantId(), normalizedExecId);
                AdvanceResult advanceResult = flowAdvanceEngine.applyControl(
                    envelope,
                    flow,
                    ControlIntent.kill(eventId, identity.actorId(), now),
                    openChildren
                );
                return ControlOutcome.of(advanceResult, flow);
            }
        );
    }

    /**
     * 同步原位重启当前会话企业下的失败执行实例：校验 {@code FAILED} 前置状态；若指定 {@code newRevision}
     * 则加载新版本并强校验已成功步骤结构兼容性（不兼容抛 {@link IllegalStateException}）；兼容时在短事务内纳入
     * 流程级并发限流（{@code CON-06}，按 {@code ALLOW}/{@code QUEUE}/{@code CANCEL}/{@code FAIL} 裁决），
     * 放行时原位复用编号更新 {@code flowRevision} 为 {@code RESTARTED} 并同步派发推进与子执行重启动作。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param executionId 目标失败执行实例编号；不能为 {@code null} 或空白
     * @param newRevision 可选的新流程版本号；为 {@code null} 时沿用原版本
     * @return 原位更新后的领域执行实例（放行为 {@code RESTARTED}，超限按策略为 {@code QUEUED}/{@code CANCELLED}/{@code FAILED}）
     * @throws IllegalArgumentException 当会话无效、{@code executionId} 为空白或 {@code newRevision < 1} 时抛出
     * @throws NoSuchElementException 当执行实例或指定新版本不存在或属于其他企业时抛出
     * @throws IllegalStateException 当实例非 {@code FAILED}、指定新版本已禁用或结构不兼容时抛出
     * @throws FlowConflictException 当连续 3 次 CAS 写入仍发生并发写冲突时抛出
     */
    public <S extends Session<U>, U extends SessionUser> Execution restart(
        S session,
        String executionId,
        @Nullable Integer newRevision
    ) {
        SessionIdentity identity = requireSessionIdentity(session);
        String normalizedExecId = requireText(executionId, "executionId");
        if (newRevision != null && newRevision < 1) {
            throw new IllegalArgumentException("newRevision must be >= 1");
        }
        return executeCasControl(
            identity.tenantId(),
            normalizedExecId,
            false,
            true,
            (envelope, currentFlow, eventId, now) -> {
                FlowWithSource targetFlow = null;
                if (newRevision != null) {
                    targetFlow = flowDefinitionRepository.findByRevision(
                        identity.tenantId(),
                        envelope.execution().getFlowId(),
                        newRevision,
                        false
                    ).orElseThrow(() -> new NoSuchElementException(
                        "Flow '" + envelope.execution().getFlowId() + "' revision " + newRevision + " not found"
                    ));
                    if (targetFlow.isDisabled()) {
                        throw new IllegalStateException(
                            "Flow '" + targetFlow.getId() + "' revision " + newRevision + " is disabled"
                        );
                    }
                }
                AdvanceResult advanceResult = flowAdvanceEngine.applyControl(
                    envelope,
                    currentFlow,
                    ControlIntent.restart(eventId, identity.actorId(), targetFlow, now),
                    null
                );
                return ControlOutcome.of(advanceResult, targetFlow != null ? targetFlow : currentFlow);
            }
        );
    }

    /**
     * 同步基于源执行实例从指定步骤派生全新重放实例：不修改源实例，记录 {@code originalExecutionId} 与
     * {@code parentExecutionId}，统一经 {@link ExecutionStartCoordinator#startSync} 参与流程级并发限流；
     * 仅在 {@code startSync} 成功落库后于单短事务内批量复制未受影响兄弟分支的持久化 {@code task_outputs} 回执，
     * 避免启动失败留下孤儿产出行。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param executionId 源执行实例编号；不能为 {@code null} 或空白
     * @param taskRunId 源实例中的重放起点步骤运行记录标识；为 {@code null} 或空白时从流程起点重放
     * @param newRevision 可选的目标流程版本号；为 {@code null} 时沿用源实例版本
     * @return 新建落库的派生重放执行实例
     * @throws IllegalArgumentException 当会话无效、源编号为空白、{@code newRevision < 1} 或 {@code taskRunId} 不存在时抛出
     * @throws NoSuchElementException 当源执行实例或指定版本不存在或跨企业时抛出
     * @throws IllegalStateException 当目标版本已禁用时抛出
     */
    public <S extends Session<U>, U extends SessionUser> Execution replay(
        S session,
        String executionId,
        @Nullable String taskRunId,
        @Nullable Integer newRevision
    ) {
        SessionIdentity identity = requireSessionIdentity(session);
        String tenantId = identity.tenantId();
        String normalizedExecId = requireText(executionId, "executionId");
        String normalizedTaskRunId = (taskRunId == null || taskRunId.isBlank()) ? null : taskRunId.trim();
        if (newRevision != null && newRevision < 1) {
            throw new IllegalArgumentException("newRevision must be >= 1");
        }

        ExecutionEnvelope sourceEnvelope = executionCasRepository.loadEnvelope(tenantId, normalizedExecId)
            .orElseThrow(() -> new NoSuchElementException("Execution '" + normalizedExecId + "' not found"));
        Execution sourceExec = sourceEnvelope.execution();
        int sourceRevision = sourceExec.getFlowRevision() == null ? 1 : sourceExec.getFlowRevision();
        FlowWithSource sourceFlow = flowDefinitionRepository.findByRevision(tenantId, sourceExec.getFlowId(), sourceRevision, true)
            .orElseThrow(() -> new NoSuchElementException(
                "Flow '" + sourceExec.getFlowId() + "' revision " + sourceRevision + " not found"
            ));

        FlowWithSource effectiveTargetFlow = sourceFlow;
        if (newRevision != null) {
            effectiveTargetFlow = flowDefinitionRepository.findByRevision(tenantId, sourceExec.getFlowId(), newRevision, false)
                .orElseThrow(() -> new NoSuchElementException(
                    "Flow '" + sourceExec.getFlowId() + "' revision " + newRevision + " not found"
                ));
            if (effectiveTargetFlow.isDisabled()) {
                throw new IllegalStateException(
                    "Flow '" + effectiveTargetFlow.getId() + "' revision " + newRevision + " is disabled"
                );
            }
        }

        long now = clock.nowMillis();
        String newExecutionId = StringUtil.newId();
        AdvanceResult replayResult = flowAdvanceEngine.applyControl(
            sourceEnvelope,
            sourceFlow,
            ControlIntent.replay(
                StringUtil.newId(),
                identity.actorId(),
                normalizedTaskRunId,
                newRevision != null ? effectiveTargetFlow : null,
                newExecutionId,
                now
            ),
            null
        );

        Execution replayedExecution = replayResult.envelope().execution();
        List<TaskOutputReceipt> preservedReceipts = buildPreservedTaskOutputs(
            tenantId,
            sourceExec.getId(),
            replayedExecution,
            now
        );

        String originalId = (sourceExec.getOriginalId() != null && !sourceExec.getOriginalId().isBlank())
            ? sourceExec.getOriginalId()
            : sourceExec.getId();

        StartRequest startRequest = StartRequest.from(
            tenantId,
            effectiveTargetFlow.getId(),
            effectiveTargetFlow.getRevision(),
            newExecutionId,
            false,
            ExecutionKind.NORMAL,
            sourceExec.getId(),
            originalId,
            null,
            null,
            replayedExecution.getInputs(),
            null,
            replayedExecution.getLabels(),
            replayedExecution.getTrigger(),
            identity.actorId(),
            false,
            null,
            0,
            1,
            null,
            effectiveTargetFlow,
            replayedExecution
        );
        StartOutcome outcome = executionStartCoordinator.startSync(startRequest);
        // 仅在 startSync 成功落库后批量复制保留步骤产出，杜绝启动失败留下孤儿 task_outputs 行（#33 P2-2）
        if (!outcome.duplicatedIgnored() && !preservedReceipts.isEmpty()) {
            persistPreservedTaskOutputs(preservedReceipts);
        }
        return outcome.execution();
    }

    /**
     * 按当前会话企业查询单个执行实例快照；跨企业或不存在时返回 {@link Optional#empty()}。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 匹配的领域执行实例；不存在或跨企业时返回空
     * @throws IllegalArgumentException 当会话无效或 {@code executionId} 为空白时抛出
     */
    public <S extends Session<U>, U extends SessionUser> Optional<Execution> findById(S session, String executionId) {
        SessionIdentity identity = requireSessionIdentity(session);
        String normalizedExecId = requireText(executionId, "executionId");
        return executionCasRepository.loadEnvelope(identity.tenantId(), normalizedExecId)
            .map(ExecutionEnvelope::execution);
    }

    /**
     * 按当前会话企业与流程标识分页查询窄列执行摘要列表（绝不查询 {@code outputs} 与大 {@code value} 列）。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param flowId 目标流程标识；不能为 {@code null} 或空白
     * @param offset 偏移量；必须大于等于 0
     * @param limit 返回条数上限；必须大于 0
     * @return 窄列投影列表；无记录时返回空列表
     * @throws IllegalArgumentException 当会话无效、{@code flowId} 为空白或分页参数非法时抛出
     */
    public <S extends Session<U>, U extends SessionUser> List<ExecutionSummary> findByFlowId(
        S session,
        String flowId,
        int offset,
        int limit
    ) {
        SessionIdentity identity = requireSessionIdentity(session);
        String normalizedFlowId = requireText(flowId, "flowId");
        return executionCasRepository.findByFlowId(identity.tenantId(), normalizedFlowId, offset, limit);
    }

    /**
     * 按当前会话企业仅查询执行实例的流程级 {@code outputs} 列；跨企业或实例不存在时抛出 {@link NoSuchElementException}。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 不可变的流程级输出映射（无输出时返回空映射）
     * @throws IllegalArgumentException 当会话无效或 {@code executionId} 为空白时抛出
     * @throws NoSuchElementException 当执行实例不存在或属于其他企业时抛出
     */
    public <S extends Session<U>, U extends SessionUser> Map<String, Object> getOutputs(S session, String executionId) {
        SessionIdentity identity = requireSessionIdentity(session);
        String normalizedExecId = requireText(executionId, "executionId");
        return executionCasRepository.getOutputs(identity.tenantId(), normalizedExecId)
            .orElseThrow(() -> new NoSuchElementException("Execution '" + normalizedExecId + "' not found"));
    }

    /**
     * 按当前会话企业批量查询执行实例的全部节点轨迹投影：仅执行单条 SQL 查 {@code task_outputs}
     * 并与执行快照中的 {@code taskRunList} 在内存中装配为 {@link NodeTrace} 列表，彻底消灭 N+1 查询。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 按执行步骤顺序排列的只读节点轨迹不可变列表
     * @throws IllegalArgumentException 当会话无效或 {@code executionId} 为空白时抛出
     * @throws NoSuchElementException 当执行实例不存在或属于其他企业时抛出
     */
    public <S extends Session<U>, U extends SessionUser> List<NodeTrace> findNodeTraces(S session, String executionId) {
        SessionIdentity identity = requireSessionIdentity(session);
        String tenantId = identity.tenantId();
        String normalizedExecId = requireText(executionId, "executionId");

        ExecutionEnvelope envelope = executionCasRepository.loadEnvelope(tenantId, normalizedExecId)
            .orElseThrow(() -> new NoSuchElementException("Execution '" + normalizedExecId + "' not found"));
        Execution execution = envelope.execution();
        List<TaskRun> taskRuns = ListUtils.emptyOnNull(execution.getTaskRunList());
        if (taskRuns.isEmpty()) {
            return List.of();
        }

        // 单 SQL 批量读取全部尝试回执，并按 taskRunId 归并最新一次尝试
        List<TaskOutputReceipt> receipts = ListUtils.emptyOnNull(
            taskOutputRepository.findByExecutionId(tenantId, normalizedExecId)
        );
        Map<String, TaskOutputReceipt> latestReceiptByTaskRunId = new LinkedHashMap<>();
        for (TaskOutputReceipt receipt : receipts) {
            TaskOutputReceipt existing = latestReceiptByTaskRunId.get(receipt.taskRunId());
            if (existing == null || receipt.attempt() >= existing.attempt()) {
                latestReceiptByTaskRunId.put(receipt.taskRunId(), receipt);
            }
        }

        EngineStateStore stateStore = EngineStateStore.load(execution);
        Map<String, Map<String, Object>> inlineOutputs = stateStore.inlineOutputs();

        List<NodeTrace> traces = new ArrayList<>(taskRuns.size());
        for (TaskRun run : taskRuns) {
            TaskOutputReceipt receipt = latestReceiptByTaskRunId.get(run.getId());
            State state = run.getState();
            State.Type stateType = state != null ? state.getCurrent() : State.Type.CREATED;

            Long startedAt = extractStartMillis(state);
            Long endedAt = extractEndMillis(state);
            Long durationMillis = (startedAt != null && endedAt != null)
                ? Math.max(0L, endedAt - startedAt)
                : null;

            int attempt = receipt != null
                ? receipt.attempt()
                : (run.getAttempts() == null ? 0 : run.getAttempts().size());

            Map<String, Object> outputs = Collections.emptyMap();
            String errorMessage = null;
            if (receipt != null) {
                outputs = receipt.businessValues();
                errorMessage = receipt.errorMessage();
            } else if (inlineOutputs.containsKey(run.getTaskId())) {
                outputs = inlineOutputs.get(run.getTaskId());
            }

            traces.add(NodeTrace.from(
                run.getTaskId(),
                run.getId(),
                run.getParentTaskRunId(),
                attempt,
                stateType,
                startedAt,
                endedAt,
                durationMillis,
                outputs,
                errorMessage
            ));
        }
        return List.copyOf(traces);
    }

    /**
     * 执行通用同步控制 CAS 闭环（最多重试 {@value #MAX_CONTROL_CAS_RETRIES} 次）：
     * 无锁读快照 → 内存状态机校验与计算（业务状态非法立即快败不重试）→ 短事务内执行重启并发限流裁决
     * 与 {@code xmin::text} CAS 提交（终态联动动作与子执行派生动作一并落盘 {@code pending_actions}，
     * 终态且允许出队时同事务释放并发配额唤醒队头）→ 事务外同步派发外部动作并 CAS 销账。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param dequeueOnTerminal 当控制指令直接将实例推进至终态时是否同事务出队下一排队实例
     * @param evaluateRestartConcurrency 是否在短事务内执行重启流程级并发限流裁决（{@code CON-06}）
     * @param controlAction 状态机控制回调函数
     * @return 更新并提交后的领域执行实例
     */
    private Execution executeCasControl(
        String tenantId,
        String executionId,
        boolean dequeueOnTerminal,
        boolean evaluateRestartConcurrency,
        ControlAction controlAction
    ) {
        for (int attempt = 0; attempt < MAX_CONTROL_CAS_RETRIES; attempt++) {
            ExecutionEnvelope current = executionCasRepository.loadEnvelope(tenantId, executionId)
                .orElseThrow(() -> new NoSuchElementException("Execution '" + executionId + "' not found"));
            Execution currentExecution = current.execution();
            int revision = currentExecution.getFlowRevision() == null ? 1 : currentExecution.getFlowRevision();
            FlowWithSource flow = flowDefinitionRepository.findByRevision(tenantId, currentExecution.getFlowId(), revision, true)
                .orElseThrow(() -> new NoSuchElementException(
                    "Flow '" + currentExecution.getFlowId() + "' revision " + revision + " not found"
                ));

            String eventId = StringUtil.newId();
            String controlPendingKey = CONTROL_PENDING_KEY_PREFIX + eventId;
            long now = clock.nowMillis();
            ControlOutcome outcome = controlAction.apply(current, flow, eventId, now);
            AdvanceResult result = outcome.result();
            FlowWithSource effectiveFlow = outcome.effectiveFlow();
            if (!result.changed() && result.outboundActions().isEmpty() && result.childExecutions().isEmpty()) {
                return currentExecution;
            }

            List<OutboundAction> baseActions = new ArrayList<>(result.outboundActions());
            baseActions.addAll(FlowAdvanceProcessor.toSpawnChildActions(result.childExecutions()));
            if (result.terminalReached()) {
                baseActions.addAll(FlowAdvanceProcessor.buildTerminalOutboundActions(result.envelope(), now));
            }

            CasCommitResult commitResult = runInTransaction(dsl -> {
                ExecutionEnvelope candidateEnvelope = result.envelope();
                List<OutboundAction> finalActions = new ArrayList<>(baseActions);
                boolean finalTerminalReached = result.terminalReached();

                // 重启纳入流程级并发限流（CON-06）：在短事务内持顾问锁评估配额并按策略调整状态与动作
                if (evaluateRestartConcurrency
                    && dsl != null
                    && candidateEnvelope.kind() != ExecutionKind.LOOP) {
                    ExecutionStartCoordinator.ConcurrencyDecision decision =
                        executionStartCoordinator.evaluateConcurrencyOnRestart(dsl, effectiveFlow, tenantId);
                    if (decision.outcome() == ExecutionStartCoordinator.ConcurrencyDecision.Outcome.QUEUE) {
                        Execution queuedExec = transitionExecutionState(
                            candidateEnvelope.execution(),
                            State.Type.QUEUED,
                            now
                        );
                        candidateEnvelope = candidateEnvelope
                            .withExecution(queuedExec, now)
                            .withLifecycleFields(decision.queuedSeq(), null, null, now);
                        finalActions = List.of();
                        finalTerminalReached = false;
                    } else if (decision.outcome() == ExecutionStartCoordinator.ConcurrencyDecision.Outcome.CANCEL) {
                        Execution cancelledExec = transitionExecutionState(
                            candidateEnvelope.execution(),
                            State.Type.CANCELLED,
                            now
                        );
                        candidateEnvelope = candidateEnvelope
                            .withExecution(cancelledExec, now)
                            .withLifecycleFields(null, now, Collections.emptyMap(), now);
                        finalActions = new ArrayList<>(
                            FlowAdvanceProcessor.buildTerminalOutboundActions(candidateEnvelope, now)
                        );
                        finalTerminalReached = true;
                    } else if (decision.outcome() == ExecutionStartCoordinator.ConcurrencyDecision.Outcome.FAIL) {
                        Execution failedExec = transitionExecutionState(
                            candidateEnvelope.execution(),
                            State.Type.FAILED,
                            now
                        );
                        candidateEnvelope = candidateEnvelope
                            .withExecution(failedExec, now)
                            .withLifecycleFields(null, now, Collections.emptyMap(), now);
                        finalActions = new ArrayList<>(
                            FlowAdvanceProcessor.buildTerminalOutboundActions(candidateEnvelope, now)
                        );
                        finalTerminalReached = true;
                    }
                }

                ExecutionEnvelope toPersist = finalActions.isEmpty()
                    ? candidateEnvelope.withPendingActionCleared(controlPendingKey, now)
                    : candidateEnvelope.withPendingActionAdded(controlPendingKey, finalActions, now);

                Optional<Snapshot> newSnapshot = executionCasRepository.compareAndSwap(dsl, toPersist, current.snapshot());
                if (newSnapshot.isEmpty()) {
                    return CasCommitResult.conflict();
                }

                OutboundAction dequeuedAction = null;
                if (dequeueOnTerminal && finalTerminalReached && toPersist.kind() != ExecutionKind.LOOP && dsl != null) {
                    dequeuedAction = executionStartCoordinator.dequeueNextOnTerminal(
                        dsl,
                        tenantId,
                        toPersist.execution().getFlowId()
                    ).orElse(null);
                }
                return CasCommitResult.committed(toPersist.execution(), List.copyOf(finalActions), dequeuedAction);
            });

            if (!commitResult.committed) {
                continue;
            }

            if (outboundDispatchCoordinator != null) {
                if (!commitResult.actionsToDispatch.isEmpty()) {
                    outboundDispatchCoordinator.dispatchAndClearPending(
                        tenantId,
                        executionId,
                        controlPendingKey,
                        commitResult.actionsToDispatch
                    );
                }
                if (commitResult.dequeuedAction != null) {
                    FlowAdvanceEvent startEvent = commitResult.dequeuedAction.advanceEvent();
                    outboundDispatchCoordinator.dispatchAndClearPending(
                        startEvent.tenantId(),
                        startEvent.executionId(),
                        ExecutionStartCoordinator.pendingKeyForStart(startEvent.eventId()),
                        List.of(commitResult.dequeuedAction)
                    );
                }
            }
            return commitResult.execution;
        }
        throw FlowConflictException.casConflict(tenantId, executionId);
    }

    /**
     * 在内存中为重放实例的保留步骤构造待复制的 {@link TaskOutputReceipt} 列表，不提前写入数据库。
     *
     * @param tenantId 企业标识
     * @param sourceExecutionId 源执行实例编号
     * @param replayedExecution 新生成的重放执行实例
     * @param now 当前 UTC 毫秒时间戳
     * @return 待写入新实例的不可变产出回执列表
     */
    private List<TaskOutputReceipt> buildPreservedTaskOutputs(
        String tenantId,
        String sourceExecutionId,
        Execution replayedExecution,
        long now
    ) {
        List<TaskRun> preservedRuns = ListUtils.emptyOnNull(replayedExecution.getTaskRunList());
        if (preservedRuns.isEmpty()) {
            return List.of();
        }
        List<TaskOutputReceipt> sourceReceipts = ListUtils.emptyOnNull(
            taskOutputRepository.findByExecutionId(tenantId, sourceExecutionId)
        );
        if (sourceReceipts.isEmpty()) {
            return List.of();
        }
        Map<String, TaskOutputReceipt> latestByTaskId = new LinkedHashMap<>();
        for (TaskOutputReceipt receipt : sourceReceipts) {
            TaskOutputReceipt prev = latestByTaskId.get(receipt.taskId());
            if (prev == null || receipt.attempt() >= prev.attempt()) {
                latestByTaskId.put(receipt.taskId(), receipt);
            }
        }
        List<TaskOutputReceipt> copiedList = new ArrayList<>();
        for (TaskRun run : preservedRuns) {
            TaskOutputReceipt sourceReceipt = latestByTaskId.get(run.getTaskId());
            if (sourceReceipt == null) {
                continue;
            }
            copiedList.add(TaskOutputReceipt.from(
                tenantId,
                replayedExecution.getId(),
                run.getTaskId(),
                run.getId(),
                sourceReceipt.attempt(),
                sourceReceipt.outcomeState(),
                sourceReceipt.values(),
                sourceReceipt.errorMessage(),
                now
            ));
        }
        return List.copyOf(copiedList);
    }

    /**
     * 在单个短事务内批量持久化重放保留步骤的产出回执。
     *
     * @param receipts 待写入的产出回执列表
     */
    private void persistPreservedTaskOutputs(List<TaskOutputReceipt> receipts) {
        runInTransaction(dsl -> {
            for (TaskOutputReceipt receipt : receipts) {
                if (dsl != null) {
                    taskOutputRepository.upsertReceipt(dsl, receipt);
                } else {
                    taskOutputRepository.upsertReceipt(receipt);
                }
            }
            return null;
        });
    }

    /**
     * 按可控 UTC 毫秒时间戳构造带单调历史时间戳的新执行状态快照。
     *
     * @param execution 原始执行对象
     * @param nextType 目标状态类型
     * @param nowMillis 当前 UTC 毫秒时间戳
     * @return 更新状态后的执行对象副本
     */
    private static Execution transitionExecutionState(Execution execution, State.Type nextType, long nowMillis) {
        State current = execution.getState();
        List<State.History> histories = current == null || current.getHistories() == null
            ? new ArrayList<>()
            : new ArrayList<>(current.getHistories());
        long monotonicMillis = nowMillis;
        if (!histories.isEmpty()) {
            Instant lastDate = histories.getLast().getDate();
            if (lastDate != null && lastDate.toEpochMilli() > monotonicMillis) {
                monotonicMillis = lastDate.toEpochMilli();
            }
        }
        histories.add(new State.History(nextType, Instant.ofEpochMilli(monotonicMillis)));
        return execution.toBuilder()
            .state(new State(nextType, histories))
            .build();
    }

    /**
     * 从 {@link State} 历史中提取起始时间 UTC 毫秒值。
     *
     * @param state 步骤状态对象
     * @return 首条状态记录时间戳毫秒值；无历史时返回 {@code null}
     */
    private static Long extractStartMillis(@Nullable State state) {
        if (state == null || state.getHistories() == null || state.getHistories().isEmpty()) {
            return null;
        }
        State.History first = state.getHistories().getFirst();
        return first.getDate() == null ? null : first.getDate().toEpochMilli();
    }

    /**
     * 从 {@link State} 历史中提取终态结束时间 UTC 毫秒值（未终结时返回 {@code null}）。
     *
     * @param state 步骤状态对象
     * @return 终态末条历史时间戳毫秒值；未终结或无历史时返回 {@code null}
     */
    private static Long extractEndMillis(@Nullable State state) {
        if (state == null || !state.isTerminated() || state.getHistories() == null || state.getHistories().isEmpty()) {
            return null;
        }
        State.History last = state.getHistories().getLast();
        return last.getDate() == null ? null : last.getDate().toEpochMilli();
    }

    /**
     * 在 jOOQ 事务包装器存在时开启本地短事务，不存在（纯内存单测）时以 {@code null} 上下文直接执行回调。
     *
     * @param <T> 回调返回值类型
     * @param action 事务回调
     * @return 回调返回值
     */
    private <T> T runInTransaction(TransactionWork<T> action) {
        if (dslContextWrapper != null) {
            return dslContextWrapper.transactionResult(configuration -> action.execute(DSL.using(configuration)));
        }
        return action.execute(null);
    }

    /**
     * 严格校验宿主可信会话并提取 {@code tenantId} 与 {@code actorId}（{@code SEC-03}）。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 宿主会话
     * @return 校验通过的会话身份
     * @throws IllegalArgumentException 当会话、企业或操作者标识为空时抛出
     */
    private static <S extends Session<U>, U extends SessionUser> SessionIdentity requireSessionIdentity(S session) {
        if (session == null) {
            throw new IllegalArgumentException("session must not be null");
        }
        String tenantId = session.getCompanyId();
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("Session.companyId must not be blank");
        }
        U user = session.getUser();
        if (user == null || user.getId() == null || user.getId().isBlank()) {
            throw new IllegalArgumentException("Session.user.id must not be blank");
        }
        return SessionIdentity.from(tenantId.trim(), user.getId().trim());
    }

    /**
     * 校验必填字符串参数非空非空白并返回去空白后的值。
     *
     * @param value 待校验值
     * @param fieldName 参数名称
     * @return 规范化后的非空白字符串
     * @throws IllegalArgumentException 当参数为空或空白时抛出
     */
    private static String requireText(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value.trim();
    }

    /**
     * 规范化可选自定义标识：为 {@code null} 时返回 {@code null}，传入非空全空白字符串时拒绝。
     *
     * @param value 可选自定义标识
     * @param fieldName 参数名称
     * @return 去空白后的字符串或 {@code null}
     * @throws IllegalArgumentException 当传入非空全空白字符串时抛出
     */
    private static String normalizeOptionalId(@Nullable String value, String fieldName) {
        if (value == null) {
            return null;
        }
        if (value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank when provided");
        }
        return value.trim();
    }

    /**
     * 内部会话身份值对象。
     *
     * @param tenantId 企业标识
     * @param actorId 操作者标识
     */
    private record SessionIdentity(String tenantId, String actorId) {
        /**
         * 创建内部会话身份实例。
         *
         * @param tenantId 企业标识
         * @param actorId 操作者标识
         * @return 不可变 {@link SessionIdentity} 实例
         */
        static SessionIdentity from(String tenantId, String actorId) {
            return new SessionIdentity(tenantId, actorId);
        }
    }

    /**
     * 内部状态机控制计算输出包装（附带本次控制实际生效的目标流程版本）。
     *
     * @param result 状态机推进结果
     * @param effectiveFlow 实际生效的目标流程定义
     */
    private record ControlOutcome(AdvanceResult result, FlowWithSource effectiveFlow) {
        /**
         * 创建控制计算输出包装。
         *
         * @param result 状态机推进结果
         * @param effectiveFlow 生效的目标流程定义
         * @return 不可变 {@link ControlOutcome} 实例
         */
        static ControlOutcome of(AdvanceResult result, FlowWithSource effectiveFlow) {
            return new ControlOutcome(result, effectiveFlow);
        }
    }

    /**
     * 状态机同步控制计算函数式接口。
     */
    @FunctionalInterface
    private interface ControlAction {
        /**
         * 在纯内存中校验前置状态并计算控制指令后的执行信封与外部动作。
         *
         * @param envelope 当前读取的执行信封
         * @param flow 实例对应流程定义
         * @param eventId 本次控制事件标识
         * @param now 当前 UTC 毫秒时间戳
         * @return 状态机推进结果与生效流程定义
         */
        ControlOutcome apply(ExecutionEnvelope envelope, FlowWithSource flow, String eventId, long now);
    }

    /**
     * 事务回调接口。
     *
     * @param <T> 返回值类型
     */
    @FunctionalInterface
    private interface TransactionWork<T> {
        /**
         * 在事务上下文内执行操作。
         *
         * @param dsl jOOQ 上下文；纯内存单测允许为 {@code null}
         * @return 操作结果
         */
        T execute(@Nullable DSLContext dsl);
    }

    /**
     * 单次控制 CAS 提交结果。
     */
    private static class CasCommitResult {
        private boolean committed;
        private Execution execution;
        private List<OutboundAction> actionsToDispatch;
        private OutboundAction dequeuedAction;

        /**
         * 构造控制 CAS 提交结果。
         *
         * @param committed 是否提交成功
         * @param execution 更新后的执行实例
         * @param actionsToDispatch 待派发的外部动作列表
         * @param dequeuedAction 终态同事务出队的下一排队启动动作；无出队时为 {@code null}
         */
        private CasCommitResult(
            boolean committed,
            @Nullable Execution execution,
            List<OutboundAction> actionsToDispatch,
            @Nullable OutboundAction dequeuedAction
        ) {
            this.committed = committed;
            this.execution = execution;
            this.actionsToDispatch = actionsToDispatch;
            this.dequeuedAction = dequeuedAction;
        }

        /**
         * 构造 CAS 并发冲突结果。
         *
         * @return {@code committed = false} 的结果
         */
        private static CasCommitResult conflict() {
            return new CasCommitResult(false, null, List.of(), null);
        }

        /**
         * 构造 CAS 提交成功结果。
         *
         * @param execution 更新后的执行实例
         * @param actionsToDispatch 本次提交待派发动作
         * @param dequeuedAction 可选出队动作
         * @return {@code committed = true} 的结果
         */
        private static CasCommitResult committed(
            Execution execution,
            List<OutboundAction> actionsToDispatch,
            @Nullable OutboundAction dequeuedAction
        ) {
            return new CasCommitResult(true, execution, actionsToDispatch, dequeuedAction);
        }
    }
}
