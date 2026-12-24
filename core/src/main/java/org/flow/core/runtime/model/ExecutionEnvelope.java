package org.flow.core.runtime.model;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.flow.core.models.executions.Execution;
import org.flow.core.runtime.events.OutboundAction;

/**
 * 执行实例持久化信封，封装领域对象 {@link Execution}、行级 CAS 凭据 {@link Snapshot}、
 * 按 {@code eventId} 分键的待发动作 {@code pendingActions}、最近 32 条已完结事件去重窗 {@code recentEventIds}
 * 及 {@code executions} 表物理列元数据。
 *
 * @param execution 核心领域执行对象；不能为 {@code null}
 * @param kind 执行实例类型（{@code NORMAL}/{@code SUBFLOW}/{@code LOOP}）；不能为 {@code null}
 * @param parentExecutionId 直接父或重放来源执行编号；顶层实例为 {@code null}
 * @param originalExecutionId 最初源执行编号；可为 {@code null}
 * @param parentTaskRunId 来源父步骤运行记录标识；可为 {@code null}
 * @param loopRun 循环子执行祖先栈元数据；非循环子执行为 {@code null}
 * @param queuedSeq 排队序号；仅 {@code QUEUED} 态有值，非排队态为 {@code null}
 * @param awaitingCaller 是否存在同步回调等待方
 * @param outputs 终态流程级输出映射；未终结或无输出时可为 {@code null} 或空映射
 * @param startDate 开始时间 UTC 毫秒值
 * @param endDate 结束时间 UTC 毫秒值；未终结时为 {@code null}
 * @param updatedAt 最近更新 UTC 毫秒值
 * @param snapshot PostgreSQL {@code xmin::text} 并发凭据；尚未入库的新实例允许为 {@code null}
 * @param pendingActions 按 {@code eventId} 分键的待发外部动作映射；防御性深复制为不可变结构
 * @param recentEventIds 最近已完结事件标识滑动去重窗（上限 {@value #MAX_RECENT_EVENT_IDS} 条）；防御性复制为不可变列表
 */
public record ExecutionEnvelope(
    Execution execution,
    ExecutionKind kind,
    String parentExecutionId,
    String originalExecutionId,
    String parentTaskRunId,
    LoopRunMeta loopRun,
    Long queuedSeq,
    boolean awaitingCaller,
    Map<String, Object> outputs,
    long startDate,
    Long endDate,
    long updatedAt,
    Snapshot snapshot,
    Map<String, List<OutboundAction>> pendingActions,
    List<String> recentEventIds
) {
    /** {@code executions.recent_event_ids} 滑动去重窗保留的最大事件数量。 */
    public static final int MAX_RECENT_EVENT_IDS = 32;

    /**
     * 紧凑构造方法，校验必填对象并对集合和映射执行防御性不可变复制及滑动窗口裁剪。
     *
     * @param execution 领域执行对象；不能为 {@code null}
     * @param kind 执行类型；为 {@code null} 时默认归一化为 {@link ExecutionKind#NORMAL}
     * @param parentExecutionId 直接父执行编号；允许为 {@code null}
     * @param originalExecutionId 最初源执行编号；允许为 {@code null}
     * @param parentTaskRunId 父步骤运行记录标识；允许为 {@code null}
     * @param loopRun 循环祖先栈元数据；允许为 {@code null}
     * @param queuedSeq 排队序号；允许为 {@code null}
     * @param awaitingCaller 同步回调等待标记
     * @param outputs 流程级输出；允许为 {@code null}
     * @param startDate 开始时间 UTC 毫秒值
     * @param endDate 结束时间 UTC 毫秒值；允许为 {@code null}
     * @param updatedAt 更新时间 UTC 毫秒值
     * @param snapshot 持久化并发快照凭据；新建未落库时允许为 {@code null}
     * @param pendingActions 待发动作映射；允许为 {@code null}
     * @param recentEventIds 最近已完结事件列表；允许为 {@code null}，超过 32 条仅保留最新 32 条
     * @throws NullPointerException 当 {@code execution} 为 {@code null} 时抛出
     */
    public ExecutionEnvelope {
        Objects.requireNonNull(execution, "execution must not be null");
        kind = kind == null ? ExecutionKind.NORMAL : kind;
        outputs = outputs == null ? null : copyNullableValueMap(outputs);
        pendingActions = copyPendingActions(pendingActions);
        recentEventIds = copyBoundedRecentEventIds(recentEventIds);
    }

    /**
     * 使用全部持久化元数据创建执行信封。外部调用方必须通过本工厂或重载工厂构造，不得直接调用构造方法。
     *
     * @param execution 领域执行对象；不能为 {@code null}
     * @param kind 执行类型；为 {@code null} 时默认为 {@link ExecutionKind#NORMAL}
     * @param parentExecutionId 直接父执行编号；允许为 {@code null}
     * @param originalExecutionId 最初源执行编号；允许为 {@code null}
     * @param parentTaskRunId 父步骤运行记录标识；允许为 {@code null}
     * @param loopRun 循环祖先栈元数据；允许为 {@code null}
     * @param queuedSeq 排队序号；允许为 {@code null}
     * @param awaitingCaller 同步回调等待标记
     * @param outputs 流程级输出；允许为 {@code null}
     * @param startDate 开始时间 UTC 毫秒值
     * @param endDate 结束时间 UTC 毫秒值；允许为 {@code null}
     * @param updatedAt 更新时间 UTC 毫秒值
     * @param snapshot 持久化并发快照凭据；允许为 {@code null}
     * @param pendingActions 按 eventId 分键的待发动作映射；允许为 {@code null}
     * @param recentEventIds 最近已完结事件去重窗；允许为 {@code null}
     * @return 不可变的 {@link ExecutionEnvelope} 实例
     */
    public static ExecutionEnvelope from(
        Execution execution,
        ExecutionKind kind,
        String parentExecutionId,
        String originalExecutionId,
        String parentTaskRunId,
        LoopRunMeta loopRun,
        Long queuedSeq,
        boolean awaitingCaller,
        Map<String, Object> outputs,
        long startDate,
        Long endDate,
        long updatedAt,
        Snapshot snapshot,
        Map<String, List<OutboundAction>> pendingActions,
        List<String> recentEventIds
    ) {
        return new ExecutionEnvelope(
            execution,
            kind,
            parentExecutionId,
            originalExecutionId,
            parentTaskRunId,
            loopRun,
            queuedSeq,
            awaitingCaller,
            outputs,
            startDate,
            endDate,
            updatedAt,
            snapshot,
            pendingActions,
            recentEventIds
        );
    }

    /**
     * 基于领域执行对象与并发控制元数据创建常规执行信封，时间戳默认从 {@link Execution} 状态历史提取。
     *
     * @param execution 领域执行对象；不能为 {@code null}
     * @param snapshot 持久化并发凭据；新建未入库时允许为 {@code null}
     * @param pendingActions 待发动作映射；允许为 {@code null}
     * @param recentEventIds 最近已完结事件去重窗；允许为 {@code null}
     * @param updatedAt 当前更新 UTC 毫秒时间戳
     * @return 不可变的 {@link ExecutionEnvelope} 实例
     */
    public static ExecutionEnvelope from(
        Execution execution,
        Snapshot snapshot,
        Map<String, List<OutboundAction>> pendingActions,
        List<String> recentEventIds,
        long updatedAt
    ) {
        Objects.requireNonNull(execution, "execution must not be null");
        long resolvedStart = resolveStartMillis(execution, updatedAt);
        Long resolvedEnd = resolveEndMillis(execution);
        ExecutionKind resolvedKind = resolveExecutionKind(execution);
        return from(
            execution,
            resolvedKind,
            execution.getParentId(),
            execution.getOriginalId(),
            null,
            null,
            null,
            false,
            null,
            resolvedStart,
            resolvedEnd,
            updatedAt,
            snapshot,
            pendingActions,
            recentEventIds
        );
    }

    /**
     * 构造该执行实例对应的 {@code executions.key} 复合主键（{@code tenantId_executionId}）。
     *
     * @return 格式为 {@code tenantId_executionId} 的主键字符串
     */
    public String primaryKey() {
        return buildKey(execution.getTenantId(), execution.getId());
    }

    /**
     * 按统一格式拼接 {@code executions.key} 复合主键。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 拼接后的主键字符串
     */
    public static String buildKey(String tenantId, String executionId) {
        return tenantId + "_" + executionId;
    }

    /**
     * 判断指定事件是否已在最近 32 条完结事件去重窗中。
     *
     * @param eventId 待检查事件标识；为 {@code null} 时返回 {@code false}
     * @return 若已完结返回 {@code true}，否则返回 {@code false}
     */
    public boolean hasCompletedEvent(String eventId) {
        return eventId != null && recentEventIds.contains(eventId);
    }

    /**
     * 判断指定事件是否仍存在待发动作记录。
     *
     * @param eventId 待检查事件标识；为 {@code null} 时返回 {@code false}
     * @return 若存在未销账待发动作返回 {@code true}，否则返回 {@code false}
     */
    public boolean hasPendingEvent(String eventId) {
        return eventId != null && pendingActions.containsKey(eventId);
    }

    /**
     * 返回替换最新并发凭据 {@link Snapshot} 后的新信封副本。
     *
     * @param nextSnapshot 新的并发凭据；允许为 {@code null}
     * @return 更新快照后的新 {@link ExecutionEnvelope}
     */
    public ExecutionEnvelope withSnapshot(Snapshot nextSnapshot) {
        return from(
            execution,
            kind,
            parentExecutionId,
            originalExecutionId,
            parentTaskRunId,
            loopRun,
            queuedSeq,
            awaitingCaller,
            outputs,
            startDate,
            endDate,
            updatedAt,
            nextSnapshot,
            pendingActions,
            recentEventIds
        );
    }

    /**
     * 返回更新领域执行对象与更新时间后的新信封副本。
     *
     * @param nextExecution 更新后的领域执行对象；不能为 {@code null}
     * @param nextUpdatedAt 新的更新 UTC 毫秒时间戳
     * @return 更新后的新 {@link ExecutionEnvelope}
     */
    public ExecutionEnvelope withExecution(Execution nextExecution, long nextUpdatedAt) {
        return from(
            nextExecution,
            kind,
            parentExecutionId,
            originalExecutionId,
            parentTaskRunId,
            loopRun,
            queuedSeq,
            awaitingCaller,
            outputs,
            startDate,
            endDate,
            nextUpdatedAt,
            snapshot,
            pendingActions,
            recentEventIds
        );
    }

    /**
     * 返回向 {@code pendingActions} 追加指定事件待发动作的新信封副本，不覆盖其他未销账事件。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param actions 本次事件待发外部动作列表；不能为 {@code null}
     * @param nextUpdatedAt 新的更新 UTC 毫秒时间戳
     * @return 追加待发动作后的新 {@link ExecutionEnvelope}
     */
    public ExecutionEnvelope withPendingActionAdded(String eventId, List<OutboundAction> actions, long nextUpdatedAt) {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        Objects.requireNonNull(actions, "actions must not be null");
        Map<String, List<OutboundAction>> nextPending = new LinkedHashMap<>(pendingActions);
        nextPending.put(eventId, List.copyOf(actions));
        return from(
            execution,
            kind,
            parentExecutionId,
            originalExecutionId,
            parentTaskRunId,
            loopRun,
            queuedSeq,
            awaitingCaller,
            outputs,
            startDate,
            endDate,
            nextUpdatedAt,
            snapshot,
            nextPending,
            recentEventIds
        );
    }

    /**
     * 返回从 {@code pendingActions} 销账指定事件并将其追加至 {@code recentEventIds}（上限 32 条）后的新信封副本。
     *
     * @param eventId 已完成投递的事件唯一标识；不能为 {@code null} 或空白
     * @param nextUpdatedAt 新的更新 UTC 毫秒时间戳
     * @return 完成销账并推进滑动去重窗的新 {@link ExecutionEnvelope}
     */
    public ExecutionEnvelope withPendingActionCleared(String eventId, long nextUpdatedAt) {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        Map<String, List<OutboundAction>> nextPending = new LinkedHashMap<>(pendingActions);
        nextPending.remove(eventId);
        List<String> nextRecent = new ArrayList<>(recentEventIds.size() + 1);
        for (String existing : recentEventIds) {
            if (!existing.equals(eventId)) {
                nextRecent.add(existing);
            }
        }
        nextRecent.add(eventId);
        return from(
            execution,
            kind,
            parentExecutionId,
            originalExecutionId,
            parentTaskRunId,
            loopRun,
            queuedSeq,
            awaitingCaller,
            outputs,
            startDate,
            endDate,
            nextUpdatedAt,
            snapshot,
            nextPending,
            nextRecent
        );
    }

    /**
     * 返回更新排队序号、结束时间、流程级输出与更新时间后的新信封副本。
     *
     * @param nextQueuedSeq 新的排队序号；出队或非排队态传 {@code null}
     * @param nextEndDate 新的结束时间 UTC 毫秒值；未终结传 {@code null}
     * @param nextOutputs 新的流程级输出映射；无输出传 {@code null}
     * @param nextUpdatedAt 新的更新 UTC 毫秒时间戳
     * @return 更新后的新 {@link ExecutionEnvelope}
     */
    public ExecutionEnvelope withLifecycleFields(
        Long nextQueuedSeq,
        Long nextEndDate,
        Map<String, Object> nextOutputs,
        long nextUpdatedAt
    ) {
        return from(
            execution,
            kind,
            parentExecutionId,
            originalExecutionId,
            parentTaskRunId,
            loopRun,
            nextQueuedSeq,
            awaitingCaller,
            nextOutputs,
            startDate,
            nextEndDate,
            nextUpdatedAt,
            snapshot,
            pendingActions,
            recentEventIds
        );
    }

    /**
     * 深复制待发动作映射为不可变映射及不可变列表。
     *
     * @param source 原始待发动作映射；允许为 {@code null}
     * @return 深不可变的待发动作映射
     */
    private static Map<String, List<OutboundAction>> copyPendingActions(Map<String, List<OutboundAction>> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, List<OutboundAction>> copied = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, List<OutboundAction>> entry : source.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("pendingActions eventId key must not be blank");
            }
            List<OutboundAction> actions = entry.getValue();
            copied.put(key, actions == null ? List.of() : List.copyOf(actions));
        }
        return Collections.unmodifiableMap(copied);
    }

    /**
     * 复制并按最大上限裁剪最近已完结事件列表，仅保留最新 {@value #MAX_RECENT_EVENT_IDS} 条。
     *
     * @param source 原始事件标识列表；允许为 {@code null}
     * @return 不可变且长度不超过 {@value #MAX_RECENT_EVENT_IDS} 的列表
     */
    private static List<String> copyBoundedRecentEventIds(List<String> source) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        int size = source.size();
        if (size <= MAX_RECENT_EVENT_IDS) {
            return List.copyOf(source);
        }
        return List.copyOf(source.subList(size - MAX_RECENT_EVENT_IDS, size));
    }

    /**
     * 防御性复制允许包含 {@code null} 值的映射为不可变映射。
     *
     * @param source 待复制映射；不能为 {@code null}
     * @return 不可变映射
     */
    private static Map<String, Object> copyNullableValueMap(Map<String, Object> source) {
        if (source.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    /**
     * 从领域执行对象提取开始 UTC 毫秒时间戳，缺失时回退为指定默认值。
     *
     * @param execution 领域执行对象
     * @param fallbackMillis 回退 UTC 毫秒值
     * @return 开始时间 UTC 毫秒值
     */
    private static long resolveStartMillis(Execution execution, long fallbackMillis) {
        if (execution.getState() == null) {
            return fallbackMillis;
        }
        Instant start = execution.getState().getStartDate();
        return start == null ? fallbackMillis : start.toEpochMilli();
    }

    /**
     * 从领域执行对象提取终结 UTC 毫秒时间戳，未终结时返回 {@code null}。
     *
     * @param execution 领域执行对象
     * @return 结束时间 UTC 毫秒值，或 {@code null}
     */
    private static Long resolveEndMillis(Execution execution) {
        if (execution.getState() == null || !execution.getState().isTerminated()) {
            return null;
        }
        return execution.getState().getEndDate().map(Instant::toEpochMilli).orElse(null);
    }

    /**
     * 将既有领域 {@link Execution} 上的类型映射为运行时 {@link ExecutionKind}。
     *
     * @param execution 领域执行对象
     * @return 运行时执行实例类型
     */
    private static ExecutionKind resolveExecutionKind(Execution execution) {
        if (execution.getKind() == org.flow.core.models.executions.ExecutionKind.LOOP) {
            return ExecutionKind.LOOP;
        }
        return ExecutionKind.NORMAL;
    }
}
