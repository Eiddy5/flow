package org.flow.core.runtime.persistence;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.flow.core.runtime.events.OutboundAction;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.model.Snapshot;
import org.flow.core.runtime.ports.FlowChildExecutionSpawner;
import org.flow.core.runtime.ports.FlowTimerPort;
import org.flow.core.runtime.ports.FlowTransportPort;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;

/**
 * 外部动作同步投递与 CAS 销账协调器：在状态机或同步入口 CAS 提交 {@code pending_actions} 后，
 * 负责逐条同步投递至 {@link FlowTransportPort} / {@link FlowTimerPort} / {@link FlowChildExecutionSpawner}
 * 并 CAS 销账入 {@code recent_event_ids}，同时通过空部分索引兜底恢复 C2/C4 崩溃窗口滞留动作。
 */
@Singleton
@FlowDatasourceEnabled
@Requires(beans = { FlowTransportPort.class, FlowTimerPort.class })
@Slf4j
public class OutboundDispatchCoordinator {
    /** 默认判定为 C2 崩溃滞留的超时阈值（10 秒）。 */
    public static final long DEFAULT_STALE_THRESHOLD_MILLIS = 10_000L;
    /** 默认单次滞留扫描批量大小。 */
    public static final int DEFAULT_RECOVERY_BATCH_SIZE = 100;
    /** CAS 销账单次调用最大重试次数。 */
    private static final int MAX_CLEAR_CAS_RETRIES = 3;

    private ExecutionCasRepository executionCasRepository;
    private FlowTransportPort transportPort;
    private FlowTimerPort timerPort;
    private JooqDSLContextWrapper dslContextWrapper;
    private FlowClock clock;
    private FlowChildExecutionSpawner childExecutionSpawner;

    /**
     * 使用执行实例 CAS 仓储、消息与计时端口、事务包装器、可控时钟及可选子执行派生器构造协调器。
     *
     * @param executionCasRepository 执行实例 CAS 仓储；不能为 {@code null}
     * @param transportPort 同步消息传输端口；不能为 {@code null}
     * @param timerPort 同步耐用计时端口；不能为 {@code null}
     * @param dslContextWrapper PostgreSQL jOOQ 事务包装器；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     * @param childExecutionSpawner 可选子执行幂等派生端口；允许为 {@code null}，仅在分发 {@code SPAWN_CHILD} 时必需
     * @throws NullPointerException 当除 {@code childExecutionSpawner} 外的任意依赖为 {@code null} 时抛出
     */
    @Inject
    public OutboundDispatchCoordinator(
        ExecutionCasRepository executionCasRepository,
        FlowTransportPort transportPort,
        FlowTimerPort timerPort,
        JooqDSLContextWrapper dslContextWrapper,
        FlowClock clock,
        @Nullable FlowChildExecutionSpawner childExecutionSpawner
    ) {
        this.executionCasRepository = Objects.requireNonNull(executionCasRepository, "executionCasRepository must not be null");
        this.transportPort = Objects.requireNonNull(transportPort, "transportPort must not be null");
        this.timerPort = Objects.requireNonNull(timerPort, "timerPort must not be null");
        this.dslContextWrapper = Objects.requireNonNull(dslContextWrapper, "dslContextWrapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.childExecutionSpawner = childExecutionSpawner;
    }

    /**
     * 不绑定子执行派生器的兼容构造器，便于无子流程派生的单元测试直接实例化。
     *
     * @param executionCasRepository 执行实例 CAS 仓储；不能为 {@code null}
     * @param transportPort 同步消息传输端口；不能为 {@code null}
     * @param timerPort 同步耐用计时端口；不能为 {@code null}
     * @param dslContextWrapper PostgreSQL jOOQ 事务包装器；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     */
    public OutboundDispatchCoordinator(
        ExecutionCasRepository executionCasRepository,
        FlowTransportPort transportPort,
        FlowTimerPort timerPort,
        JooqDSLContextWrapper dslContextWrapper,
        FlowClock clock
    ) {
        this(executionCasRepository, transportPort, timerPort, dslContextWrapper, clock, null);
    }

    /**
     * 逐条同步投递指定事件的全部外部动作；全部投递成功后执行 {@code xmin::text} CAS 销账，
     * 将 {@code eventId} 从 {@code pending_actions} 移除并追加至 {@code recent_event_ids}（限长 32 条）。
     * 若任意一条外部投递失败，则抛出异常且不执行销账，保留 {@code pending_actions} 供重投或恢复任务补发。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param eventId 本批外部动作归属的事件唯一标识；不能为 {@code null} 或空白
     * @param actions 待投递动作列表；允许为空列表，不能为 {@code null}
     * @throws FlowConflictException 当 CAS 销账连续 3 次发生并发写冲突时抛出
     */
    public void dispatchAndClearPending(
        String tenantId,
        String executionId,
        String eventId,
        List<OutboundAction> actions
    ) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("executionId must not be blank");
        }
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        Objects.requireNonNull(actions, "actions must not be null");

        for (OutboundAction action : actions) {
            dispatchSingleAction(action);
        }
        clearPendingEventWithCas(tenantId, executionId, eventId);
    }

    /**
     * 按默认阈值（早于当前时间 10 秒）和默认批量大小（100 条）扫描滞留 {@code pending_actions}，
     * 补发未销账动作（含 {@code SPAWN_CHILD}）并执行 CAS 销账，用于兜底 C2/C4 崩溃窗口。
     *
     * @return 本次成功补发并完成销账的事件总数
     */
    public int recoverStalePendingActions() {
        long staleBeforeMillis = clock.nowMillis() - DEFAULT_STALE_THRESHOLD_MILLIS;
        return recoverStalePendingActions(staleBeforeMillis, DEFAULT_RECOVERY_BATCH_SIZE);
    }

    /**
     * 按指定滞留时间阈值与批量上限扫描并补发未销账动作。
     *
     * @param staleBeforeMillis 仅恢复 {@code updated_at < staleBeforeMillis} 的执行实例
     * @param limit 单次扫描的最大执行实例条数；必须大于 0
     * @return 本次成功补发并完成销账的事件总数
     */
    public int recoverStalePendingActions(long staleBeforeMillis, int limit) {
        List<ExecutionEnvelope> staleEnvelopes = executionCasRepository.findStalePendingActions(staleBeforeMillis, limit);
        int recoveredEvents = 0;
        for (ExecutionEnvelope envelope : staleEnvelopes) {
            String tenantId = envelope.execution().getTenantId();
            String executionId = envelope.execution().getId();
            for (Map.Entry<String, List<OutboundAction>> pendingEntry : envelope.pendingActions().entrySet()) {
                String eventId = pendingEntry.getKey();
                List<OutboundAction> actions = pendingEntry.getValue();
                try {
                    dispatchAndClearPending(tenantId, executionId, eventId, actions);
                    recoveredEvents++;
                } catch (RuntimeException e) {
                    log.warn(
                        "Failed to recover stale pending actions for tenant={}, executionId={}, eventId={}",
                        tenantId,
                        executionId,
                        eventId,
                        e
                    );
                }
            }
        }
        return recoveredEvents;
    }

    /**
     * 将单条 {@link OutboundAction} 路由并同步投递到对应的传输、计时或子执行派生端口。
     *
     * @param action 待投递的单条外部动作；不能为 {@code null}
     * @throws IllegalStateException 当分发 {@code SPAWN_CHILD} 但未装配 {@link FlowChildExecutionSpawner} 时抛出
     */
    private void dispatchSingleAction(OutboundAction action) {
        Objects.requireNonNull(action, "outbound action must not be null");
        switch (action.kind()) {
            case ADVANCE -> transportPort.publishAdvanceSync(action.advanceEvent());
            case TASK -> transportPort.publishTaskSync(action.taskEvent());
            case TASK_DELAYED -> transportPort.publishTaskDelayedSync(action.taskEvent(), action.deliverAtMillis());
            case BROADCAST_CONTROL -> transportPort.broadcastControlSync(action.controlEvent());
            case SCHEDULE_DELAY -> timerPort.scheduleDelaySync(action.delayRequest());
            case CANCEL_DELAY -> timerPort.cancelDelaySync(action.cancelWorkflowId());
            case CRON_SYNC -> transportPort.publishCronSync(action.cronSyncEvent());
            case SPAWN_CHILD -> {
                if (childExecutionSpawner == null) {
                    throw new IllegalStateException(
                        "FlowChildExecutionSpawner is required to dispatch SPAWN_CHILD for childExecutionId="
                            + action.childExecutionId()
                    );
                }
                childExecutionSpawner.spawnFromPayload(action.payloadJson());
            }
        }
    }

    /**
     * 通过行级 {@code xmin::text} CAS 将指定事件从 {@code pending_actions} 移除并追加到 {@code recent_event_ids}，
     * 最多本地重读最新快照重试 3 次；若事件已被其他并发路径销账则幂等返回。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param eventId 待销账事件标识
     * @throws FlowConflictException 当连续 3 次 CAS 销账均发生并发冲突时抛出
     */
    private void clearPendingEventWithCas(String tenantId, String executionId, String eventId) {
        for (int attempt = 0; attempt < MAX_CLEAR_CAS_RETRIES; attempt++) {
            boolean done = dslContextWrapper.transactionResult(configuration -> {
                DSLContext dsl = DSL.using(configuration);
                Optional<ExecutionEnvelope> loaded = executionCasRepository.loadEnvelope(dsl, tenantId, executionId);
                if (loaded.isEmpty()) {
                    return true;
                }
                ExecutionEnvelope current = loaded.get();
                if (!current.hasPendingEvent(eventId)) {
                    return true;
                }
                ExecutionEnvelope cleared = current.withPendingActionCleared(eventId, clock.nowMillis());
                Optional<Snapshot> updated = executionCasRepository.compareAndSwap(dsl, cleared, current.snapshot());
                return updated.isPresent();
            });
            if (done) {
                return;
            }
        }
        throw FlowConflictException.casConflict(tenantId, executionId);
    }
}
