package org.flow.core.runtime.events;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.flow.core.models.flows.State;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 实例级状态推进事件，经由 {@code flow_advance} 通道投递并驱动无锁状态机推进。
 *
 * @param eventId 全局唯一事件标识（通常由 {@code StringUtil.newId()} 生成）；不能为 {@code null} 或空白
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param executionId 目标执行实例编号；不能为 {@code null} 或空白
 * @param type 推进事件类型；不能为 {@code null}
 * @param taskRunId 关联的步骤运行记录标识；非步骤事件可为 {@code null}
 * @param attempt 关联的尝试序号；非步骤结果/重试事件可为 {@code null}
 * @param delayId 关联的延迟标识；仅 {@link Type#DELAY_FIRED} 等延迟事件有值，可为 {@code null}
 * @param childExecutionId 关联的子执行实例编号；仅子流程或循环子执行事件有值，可为 {@code null}
 * @param childState 子执行收敛状态；仅 {@link Type#SUBFLOW_ENDED}、{@link Type#LOOP_ENDED}、{@link Type#UPSTREAM_TERMINATED} 有值，可为 {@code null}
 * @param outcomeState 步骤执行收敛状态；仅 {@link Type#TASK_RESULT} 有值，可为 {@code null}
 * @param outputs 携带的输出键值映射；防御性复制为不可变映射
 * @param errorMessage 失败原因摘要；无错误时为 {@code null}
 * @param triggerMeta 触发或上游上下文元数据；防御性复制为不可变映射
 * @param occurredAt 事件产生时的 UTC 毫秒时间戳
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FlowAdvanceEvent(
    String eventId,
    String tenantId,
    String executionId,
    Type type,
    String taskRunId,
    Integer attempt,
    String delayId,
    String childExecutionId,
    State.Type childState,
    State.Type outcomeState,
    Map<String, Object> outputs,
    String errorMessage,
    Map<String, Object> triggerMeta,
    long occurredAt
) {
    /**
     * 实例推进事件子类型枚举。
     */
    public enum Type {
        /** 新建或出队实例首次启动推进。 */
        START,
        /** 叶子节点单次尝试执行结果回流。 */
        TASK_RESULT,
        /** 人工恢复暂停节点后的续跑推进。 */
        RESUME_ADVANCE,
        /** Temporal 定时器或延迟任务到期唤醒。 */
        DELAY_FIRED,
        /** 子流程实例进入终态后向父执行回流。 */
        SUBFLOW_ENDED,
        /** 循环子执行进入终态后向父执行回流。 */
        LOOP_ENDED,
        /** 父执行终止向子执行下发级联终止信号。 */
        CHILD_KILL,
        /** 重试退避窗口到期重新触发推进。 */
        RETRY_FIRED,
        /** Cron 或指定日期触发器到期触发流程启动。 */
        CRON_TRIGGER,
        /** 同企业上游流程终态触发下游单/多条件评估。 */
        UPSTREAM_TERMINATED
    }

    /**
     * 紧凑构造方法，校验核心标识与事件类型并对载荷映射做防御性不可变复制。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param type 事件类型；不能为 {@code null}
     * @param taskRunId 步骤运行记录标识；允许为 {@code null}
     * @param attempt 尝试序号；允许为 {@code null}
     * @param delayId 延迟标识；允许为 {@code null}
     * @param childExecutionId 子执行编号；允许为 {@code null}
     * @param childState 子执行终态；允许为 {@code null}
     * @param outcomeState 步骤结果状态；允许为 {@code null}
     * @param outputs 输出映射；允许为 {@code null}
     * @param errorMessage 错误摘要；允许为 {@code null}
     * @param triggerMeta 触发元数据；允许为 {@code null}
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @throws IllegalArgumentException 当 {@code eventId}、{@code tenantId} 或 {@code executionId} 为空白时抛出
     * @throws NullPointerException 当 {@code type} 为 {@code null} 时抛出
     */
    public FlowAdvanceEvent {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("executionId must not be blank");
        }
        Objects.requireNonNull(type, "type must not be null");
        outputs = copyNullableValueMap(outputs);
        triggerMeta = copyNullableValueMap(triggerMeta);
    }

    /**
     * 创建完整的实例推进事件。外部调用方必须通过本工厂或语义工厂构造，不得直接调用构造方法。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param type 事件类型；不能为 {@code null}
     * @param taskRunId 步骤运行记录标识；允许为 {@code null}
     * @param attempt 尝试序号；允许为 {@code null}
     * @param delayId 延迟标识；允许为 {@code null}
     * @param childExecutionId 子执行编号；允许为 {@code null}
     * @param childState 子执行状态；允许为 {@code null}
     * @param outcomeState 步骤结果状态；允许为 {@code null}
     * @param outputs 输出映射；允许为 {@code null}
     * @param errorMessage 错误摘要；允许为 {@code null}
     * @param triggerMeta 触发元数据；允许为 {@code null}
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @return 不可变的 {@link FlowAdvanceEvent} 实例
     */
    public static FlowAdvanceEvent from(
        String eventId,
        String tenantId,
        String executionId,
        Type type,
        String taskRunId,
        Integer attempt,
        String delayId,
        String childExecutionId,
        State.Type childState,
        State.Type outcomeState,
        Map<String, Object> outputs,
        String errorMessage,
        Map<String, Object> triggerMeta,
        long occurredAt
    ) {
        return new FlowAdvanceEvent(
            eventId,
            tenantId,
            executionId,
            type,
            taskRunId,
            attempt,
            delayId,
            childExecutionId,
            childState,
            outcomeState,
            outputs,
            errorMessage,
            triggerMeta,
            occurredAt
        );
    }

    /**
     * 创建启动推进事件（{@link Type#START}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @return {@link Type#START} 推进事件
     */
    public static FlowAdvanceEvent start(String eventId, String tenantId, String executionId, long occurredAt) {
        return from(eventId, tenantId, executionId, Type.START, null, null, null, null, null, null, null, null, null, occurredAt);
    }

    /**
     * 创建叶子节点结果回流事件（{@link Type#TASK_RESULT}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param taskRunId 步骤运行记录标识
     * @param attempt 尝试序号
     * @param outcomeState 步骤收敛状态
     * @param outputs 步骤产出映射；允许为 {@code null}
     * @param errorMessage 错误摘要；允许为 {@code null}
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @return {@link Type#TASK_RESULT} 推进事件
     */
    public static FlowAdvanceEvent taskResult(
        String eventId,
        String tenantId,
        String executionId,
        String taskRunId,
        int attempt,
        State.Type outcomeState,
        Map<String, Object> outputs,
        String errorMessage,
        long occurredAt
    ) {
        return from(
            eventId,
            tenantId,
            executionId,
            Type.TASK_RESULT,
            taskRunId,
            attempt,
            null,
            null,
            null,
            outcomeState,
            outputs,
            errorMessage,
            null,
            occurredAt
        );
    }

    /**
     * 创建恢复暂停推进事件（{@link Type#RESUME_ADVANCE}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param taskRunId 被恢复的步骤运行记录标识；整体恢复时可为 {@code null}
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @return {@link Type#RESUME_ADVANCE} 推进事件
     */
    public static FlowAdvanceEvent resumeAdvance(
        String eventId,
        String tenantId,
        String executionId,
        String taskRunId,
        long occurredAt
    ) {
        return from(eventId, tenantId, executionId, Type.RESUME_ADVANCE, taskRunId, null, null, null, null, null, null, null, null, occurredAt);
    }

    /**
     * 创建定时器到期唤醒事件（{@link Type#DELAY_FIRED}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param taskRunId 关联步骤运行记录标识；允许为 {@code null}
     * @param delayId 延迟标识
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @return {@link Type#DELAY_FIRED} 推进事件
     */
    public static FlowAdvanceEvent delayFired(
        String eventId,
        String tenantId,
        String executionId,
        String taskRunId,
        String delayId,
        long occurredAt
    ) {
        return from(eventId, tenantId, executionId, Type.DELAY_FIRED, taskRunId, null, delayId, null, null, null, null, null, null, occurredAt);
    }

    /**
     * 创建子流程终结回流事件（{@link Type#SUBFLOW_ENDED}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param parentExecutionId 父执行实例编号
     * @param parentTaskRunId 父步骤运行记录标识
     * @param childExecutionId 子流程执行实例编号
     * @param childState 子流程终态
     * @param outputs 子流程输出映射；允许为 {@code null}
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @return {@link Type#SUBFLOW_ENDED} 推进事件
     */
    public static FlowAdvanceEvent subflowEnded(
        String eventId,
        String tenantId,
        String parentExecutionId,
        String parentTaskRunId,
        String childExecutionId,
        State.Type childState,
        Map<String, Object> outputs,
        long occurredAt
    ) {
        return from(
            eventId,
            tenantId,
            parentExecutionId,
            Type.SUBFLOW_ENDED,
            parentTaskRunId,
            null,
            null,
            childExecutionId,
            childState,
            null,
            outputs,
            null,
            null,
            occurredAt
        );
    }

    /**
     * 创建循环子执行终结回流事件（{@link Type#LOOP_ENDED}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param parentExecutionId 父执行实例编号
     * @param parentTaskRunId 父步骤运行记录标识
     * @param childExecutionId 循环子执行实例编号
     * @param childState 循环子执行终态
     * @param outputs 子执行输出映射；允许为 {@code null}
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @return {@link Type#LOOP_ENDED} 推进事件
     */
    public static FlowAdvanceEvent loopEnded(
        String eventId,
        String tenantId,
        String parentExecutionId,
        String parentTaskRunId,
        String childExecutionId,
        State.Type childState,
        Map<String, Object> outputs,
        long occurredAt
    ) {
        return from(
            eventId,
            tenantId,
            parentExecutionId,
            Type.LOOP_ENDED,
            parentTaskRunId,
            null,
            null,
            childExecutionId,
            childState,
            null,
            outputs,
            null,
            null,
            occurredAt
        );
    }

    /**
     * 创建级联终止子执行事件（{@link Type#CHILD_KILL}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param childExecutionId 目标子执行实例编号
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @return {@link Type#CHILD_KILL} 推进事件
     */
    public static FlowAdvanceEvent childKill(
        String eventId,
        String tenantId,
        String childExecutionId,
        long occurredAt
    ) {
        return from(eventId, tenantId, childExecutionId, Type.CHILD_KILL, null, null, null, childExecutionId, null, null, null, null, null, occurredAt);
    }

    /**
     * 创建重试退避到期推进事件（{@link Type#RETRY_FIRED}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param taskRunId 关联步骤运行记录标识；流程级重试时可为 {@code null}
     * @param attempt 下一尝试序号
     * @param delayId 延迟标识；允许为 {@code null}
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @return {@link Type#RETRY_FIRED} 推进事件
     */
    public static FlowAdvanceEvent retryFired(
        String eventId,
        String tenantId,
        String executionId,
        String taskRunId,
        int attempt,
        String delayId,
        long occurredAt
    ) {
        return from(eventId, tenantId, executionId, Type.RETRY_FIRED, taskRunId, attempt, delayId, null, null, null, null, null, null, occurredAt);
    }

    /**
     * 创建定时或指定日期触发推进事件（{@link Type#CRON_TRIGGER}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param deterministicExecutionId 确定性幂等执行实例编号
     * @param triggerMeta 触发元数据（含 flowId、triggerId、fireAtMillis 等）
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @return {@link Type#CRON_TRIGGER} 推进事件
     */
    public static FlowAdvanceEvent cronTrigger(
        String eventId,
        String tenantId,
        String deterministicExecutionId,
        Map<String, Object> triggerMeta,
        long occurredAt
    ) {
        return from(eventId, tenantId, deterministicExecutionId, Type.CRON_TRIGGER, null, null, null, null, null, null, null, null, triggerMeta, occurredAt);
    }

    /**
     * 创建上游执行终态事件（{@link Type#UPSTREAM_TERMINATED}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param upstreamExecutionId 上游执行实例编号
     * @param finalState 上游终态
     * @param triggerMeta 上游元数据（含 upstreamFlowId 等）
     * @param occurredAt 事件发生 UTC 毫秒时间戳
     * @return {@link Type#UPSTREAM_TERMINATED} 推进事件
     */
    public static FlowAdvanceEvent upstreamTerminated(
        String eventId,
        String tenantId,
        String upstreamExecutionId,
        State.Type finalState,
        Map<String, Object> triggerMeta,
        long occurredAt
    ) {
        return from(eventId, tenantId, upstreamExecutionId, Type.UPSTREAM_TERMINATED, null, null, null, null, finalState, null, null, null, triggerMeta, occurredAt);
    }

    /**
     * 返回 Pulsar {@code Key_Shared} 分区路由键（{@code tenantId:executionId}）。
     *
     * @return 保证同实例事件保序的分区键
     */
    public String routingKey() {
        return tenantId + ":" + executionId;
    }

    /**
     * 防御性复制允许包含 {@code null} 值的映射为不可变映射。
     *
     * @param source 待复制映射；允许为 {@code null}
     * @return 不可变映射；输入为空时返回空映射
     */
    private static Map<String, Object> copyNullableValueMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
