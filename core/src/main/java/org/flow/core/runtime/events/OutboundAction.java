package org.flow.core.runtime.events;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 持久化于 {@code executions.pending_actions} 的待发外部动作，用于在 CAS 提交后可靠投递并防止崩溃丢单。
 *
 * @param kind 动作类型；不能为 {@code null}
 * @param advanceEvent {@link Kind#ADVANCE} 对应的推进事件；其他类型为 {@code null}
 * @param taskEvent {@link Kind#TASK} 或 {@link Kind#TASK_DELAYED} 对应的任务派发事件；其他类型为 {@code null}
 * @param deliverAtMillis {@link Kind#TASK_DELAYED} 对应的延后投递 UTC 毫秒时间戳；其他类型为 {@code null}
 * @param controlEvent {@link Kind#BROADCAST_CONTROL} 对应的广播控制事件；其他类型为 {@code null}
 * @param delayRequest {@link Kind#SCHEDULE_DELAY} 对应的延迟调度请求；其他类型为 {@code null}
 * @param cancelWorkflowId {@link Kind#CANCEL_DELAY} 对应的待取消 Temporal 工作流标识；其他类型为 {@code null}
 * @param cronSyncEvent {@link Kind#CRON_SYNC} 对应的定时触发同步事件；其他类型为 {@code null}
 * @param childExecutionId {@link Kind#SPAWN_CHILD} 对应的目标子执行实例编号；其他类型为 {@code null}
 * @param payloadJson {@link Kind#SPAWN_CHILD} 对应的子执行启动载荷 JSON 字符串；其他类型为 {@code null}
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OutboundAction(
    Kind kind,
    FlowAdvanceEvent advanceEvent,
    FlowTaskDispatchEvent taskEvent,
    Long deliverAtMillis,
    FlowControlEvent controlEvent,
    DelayRequest delayRequest,
    String cancelWorkflowId,
    CronSyncEvent cronSyncEvent,
    String childExecutionId,
    String payloadJson
) {
    /**
     * 待发外部动作类型枚举。
     */
    public enum Kind {
        /** 同步发送推进事件到 {@code flow_advance}。 */
        ADVANCE,
        /** 同步发送叶子任务派发事件到 {@code flow_task}。 */
        TASK,
        /** 同步发送延后投递任务到 {@code flow_task}。 */
        TASK_DELAYED,
        /** 同步广播控制事件到 {@code flow_control}。 */
        BROADCAST_CONTROL,
        /** 同步登记 Temporal 耐用延迟任务。 */
        SCHEDULE_DELAY,
        /** 同步取消 Temporal 耐用延迟任务。 */
        CANCEL_DELAY,
        /** 同步发送触发器配置同步事件。 */
        CRON_SYNC,
        /** 同步幂等派生子执行实例（{@code Subflow}/{@code Loop}/{@code CREATE_NEW_EXECUTION}）。 */
        SPAWN_CHILD
    }

    /**
     * 紧凑构造方法，校验动作类型与对应必填载荷的一致性。
     *
     * @param kind 动作类型；不能为 {@code null}
     * @param advanceEvent 推进事件载荷
     * @param taskEvent 任务派发载荷
     * @param deliverAtMillis 延后投递时间 UTC 毫秒值
     * @param controlEvent 控制广播载荷
     * @param delayRequest 延迟调度载荷
     * @param cancelWorkflowId 取消延迟的目标工作流标识
     * @param cronSyncEvent 定时配置同步载荷
     * @param childExecutionId 目标子执行实例编号
     * @param payloadJson 子执行启动载荷 JSON 字符串
     * @throws NullPointerException 当 {@code kind} 或该类型必需的载荷为 {@code null} 时抛出
     * @throws IllegalArgumentException 当 {@link Kind#CANCEL_DELAY} 的 {@code cancelWorkflowId} 或 {@link Kind#SPAWN_CHILD} 的必填字段为空白时抛出
     */
    public OutboundAction {
        Objects.requireNonNull(kind, "kind must not be null");
        switch (kind) {
            case ADVANCE -> Objects.requireNonNull(advanceEvent, "advanceEvent is required for ADVANCE");
            case TASK -> Objects.requireNonNull(taskEvent, "taskEvent is required for TASK");
            case TASK_DELAYED -> {
                Objects.requireNonNull(taskEvent, "taskEvent is required for TASK_DELAYED");
                Objects.requireNonNull(deliverAtMillis, "deliverAtMillis is required for TASK_DELAYED");
            }
            case BROADCAST_CONTROL -> Objects.requireNonNull(controlEvent, "controlEvent is required for BROADCAST_CONTROL");
            case SCHEDULE_DELAY -> Objects.requireNonNull(delayRequest, "delayRequest is required for SCHEDULE_DELAY");
            case CANCEL_DELAY -> {
                if (cancelWorkflowId == null || cancelWorkflowId.isBlank()) {
                    throw new IllegalArgumentException("cancelWorkflowId is required for CANCEL_DELAY");
                }
            }
            case CRON_SYNC -> Objects.requireNonNull(cronSyncEvent, "cronSyncEvent is required for CRON_SYNC");
            case SPAWN_CHILD -> {
                if (childExecutionId == null || childExecutionId.isBlank()) {
                    throw new IllegalArgumentException("childExecutionId is required for SPAWN_CHILD");
                }
                if (payloadJson == null || payloadJson.isBlank()) {
                    throw new IllegalArgumentException("payloadJson is required for SPAWN_CHILD");
                }
            }
        }
    }

    /**
     * 创建包含全部载荷参数的待发外部动作实例。外部调用方必须通过本工厂或语义工厂构造，不得直接调用构造方法。
     *
     * @param kind 动作类型；不能为 {@code null}
     * @param advanceEvent 推进事件载荷；仅 {@link Kind#ADVANCE} 非空
     * @param taskEvent 任务派发载荷；仅 {@link Kind#TASK}/{@link Kind#TASK_DELAYED} 非空
     * @param deliverAtMillis 延后投递 UTC 毫秒时间戳；仅 {@link Kind#TASK_DELAYED} 非空
     * @param controlEvent 控制广播载荷；仅 {@link Kind#BROADCAST_CONTROL} 非空
     * @param delayRequest 延迟调度请求；仅 {@link Kind#SCHEDULE_DELAY} 非空
     * @param cancelWorkflowId 取消延迟工作流标识；仅 {@link Kind#CANCEL_DELAY} 非空
     * @param cronSyncEvent 定时配置同步载荷；仅 {@link Kind#CRON_SYNC} 非空
     * @param childExecutionId 目标子执行编号；仅 {@link Kind#SPAWN_CHILD} 非空
     * @param payloadJson 子执行启动载荷 JSON 字符串；仅 {@link Kind#SPAWN_CHILD} 非空
     * @return 不可变的 {@link OutboundAction} 实例
     */
    public static OutboundAction from(
        Kind kind,
        FlowAdvanceEvent advanceEvent,
        FlowTaskDispatchEvent taskEvent,
        Long deliverAtMillis,
        FlowControlEvent controlEvent,
        DelayRequest delayRequest,
        String cancelWorkflowId,
        CronSyncEvent cronSyncEvent,
        String childExecutionId,
        String payloadJson
    ) {
        return new OutboundAction(
            kind,
            advanceEvent,
            taskEvent,
            deliverAtMillis,
            controlEvent,
            delayRequest,
            cancelWorkflowId,
            cronSyncEvent,
            childExecutionId,
            payloadJson
        );
    }

    /**
     * 创建非 {@link Kind#SPAWN_CHILD} 类型的待发外部动作实例（兼容 8 参工厂重载）。
     *
     * @param kind 动作类型；不能为 {@code null}
     * @param advanceEvent 推进事件载荷；仅 {@link Kind#ADVANCE} 非空
     * @param taskEvent 任务派发载荷；仅 {@link Kind#TASK}/{@link Kind#TASK_DELAYED} 非空
     * @param deliverAtMillis 延后投递 UTC 毫秒时间戳；仅 {@link Kind#TASK_DELAYED} 非空
     * @param controlEvent 控制广播载荷；仅 {@link Kind#BROADCAST_CONTROL} 非空
     * @param delayRequest 延迟调度请求；仅 {@link Kind#SCHEDULE_DELAY} 非空
     * @param cancelWorkflowId 取消延迟工作流标识；仅 {@link Kind#CANCEL_DELAY} 非空
     * @param cronSyncEvent 定时配置同步载荷；仅 {@link Kind#CRON_SYNC} 非空
     * @return 不可变的 {@link OutboundAction} 实例
     */
    public static OutboundAction from(
        Kind kind,
        FlowAdvanceEvent advanceEvent,
        FlowTaskDispatchEvent taskEvent,
        Long deliverAtMillis,
        FlowControlEvent controlEvent,
        DelayRequest delayRequest,
        String cancelWorkflowId,
        CronSyncEvent cronSyncEvent
    ) {
        return from(
            kind,
            advanceEvent,
            taskEvent,
            deliverAtMillis,
            controlEvent,
            delayRequest,
            cancelWorkflowId,
            cronSyncEvent,
            null,
            null
        );
    }

    /**
     * 创建发送实例推进事件的外部动作（{@link Kind#ADVANCE}）。
     *
     * @param event 待发送推进事件；不能为 {@code null}
     * @return {@link Kind#ADVANCE} 动作
     */
    public static OutboundAction advance(FlowAdvanceEvent event) {
        return from(Kind.ADVANCE, event, null, null, null, null, null, null, null, null);
    }

    /**
     * 创建立即派发叶子任务的外部动作（{@link Kind#TASK}）。
     *
     * @param event 待派发任务事件；不能为 {@code null}
     * @return {@link Kind#TASK} 动作
     */
    public static OutboundAction task(FlowTaskDispatchEvent event) {
        return from(Kind.TASK, null, event, null, null, null, null, null, null, null);
    }

    /**
     * 创建延后投递叶子任务的外部动作（{@link Kind#TASK_DELAYED}）。
     *
     * @param event 待派发任务事件；不能为 {@code null}
     * @param deliverAtMillis 预定投递的 UTC 毫秒时间戳
     * @return {@link Kind#TASK_DELAYED} 动作
     */
    public static OutboundAction taskDelayed(FlowTaskDispatchEvent event, long deliverAtMillis) {
        return from(Kind.TASK_DELAYED, null, event, deliverAtMillis, null, null, null, null, null, null);
    }

    /**
     * 创建广播控制事件的外部动作（{@link Kind#BROADCAST_CONTROL}）。
     *
     * @param event 待广播控制事件；不能为 {@code null}
     * @return {@link Kind#BROADCAST_CONTROL} 动作
     */
    public static OutboundAction broadcastControl(FlowControlEvent event) {
        return from(Kind.BROADCAST_CONTROL, null, null, null, event, null, null, null, null, null);
    }

    /**
     * 创建登记耐用延迟任务的外部动作（{@link Kind#SCHEDULE_DELAY}）。
     *
     * @param request 延迟调度请求；不能为 {@code null}
     * @return {@link Kind#SCHEDULE_DELAY} 动作
     */
    public static OutboundAction scheduleDelay(DelayRequest request) {
        return from(Kind.SCHEDULE_DELAY, null, null, null, null, request, null, null, null, null);
    }

    /**
     * 创建取消耐用延迟任务的外部动作（{@link Kind#CANCEL_DELAY}）。
     *
     * @param workflowId 待取消的 Temporal 工作流标识；不能为 {@code null} 或空白
     * @return {@link Kind#CANCEL_DELAY} 动作
     */
    public static OutboundAction cancelDelay(String workflowId) {
        return from(Kind.CANCEL_DELAY, null, null, null, null, null, workflowId, null, null, null);
    }

    /**
     * 创建发送触发器同步事件的外部动作（{@link Kind#CRON_SYNC}）。
     *
     * @param event 待发送定时配置同步事件；不能为 {@code null}
     * @return {@link Kind#CRON_SYNC} 动作
     */
    public static OutboundAction cronSync(CronSyncEvent event) {
        return from(Kind.CRON_SYNC, null, null, null, null, null, null, event, null, null);
    }

    /**
     * 创建幂等派生子执行实例的外部动作（{@link Kind#SPAWN_CHILD}），
     * 持久化至 {@code pending_actions} 以消除 C4 崩溃窗口导致的子流程、循环或重试新实例丢单风险。
     *
     * @param childExecutionId 目标子执行实例编号；不能为 {@code null} 或空白
     * @param payloadJson 序列化后的子执行启动载荷 JSON 字符串；不能为 {@code null} 或空白
     * @return {@link Kind#SPAWN_CHILD} 动作
     */
    public static OutboundAction spawnChild(String childExecutionId, String payloadJson) {
        return from(Kind.SPAWN_CHILD, null, null, null, null, null, null, null, childExecutionId, payloadJson);
    }
}
