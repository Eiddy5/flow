package org.flow.core.runtime.events;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.flow.core.models.flows.State;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 集群广播控制事件，经由 {@code flow_control} 广播通道通知所有节点中断在途任务或唤醒跨 Pod 同步回调。
 *
 * @param eventId 事件唯一标识；不能为 {@code null} 或空白
 * @param type 控制事件类型（{@link Type#KILL} 或 {@link Type#EXECUTION_TERMINATED}）；不能为 {@code null}
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param executionId 执行实例编号；不能为 {@code null} 或空白
 * @param taskRunIds 需要中断的目标步骤运行记录标识列表；空列表表示整实例中断，防御性复制为不可变列表
 * @param finalState 终态通知时的最终状态；{@link Type#KILL} 时可为 {@code null}
 * @param outputs 终态通知携带的流程级输出；防御性复制为不可变映射
 * @param occurredAt 事件产生的 UTC 毫秒时间戳
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FlowControlEvent(
    String eventId,
    Type type,
    String tenantId,
    String executionId,
    List<String> taskRunIds,
    State.Type finalState,
    Map<String, Object> outputs,
    long occurredAt
) {
    /**
     * 控制广播事件类型枚举。
     */
    public enum Type {
        /** 终止执行或定向中断部分兄弟在途步骤。 */
        KILL,
        /** 执行进入终态，用于跨 Pod 唤醒同步等待的回调调用方。 */
        EXECUTION_TERMINATED
    }

    /**
     * 紧凑构造方法，校验必填标识与类型并对集合和映射做防御性不可变复制。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param type 控制事件类型；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskRunIds 目标步骤运行记录标识列表；允许为 {@code null}
     * @param finalState 最终状态；允许为 {@code null}
     * @param outputs 流程输出映射；允许为 {@code null}
     * @param occurredAt UTC 毫秒时间戳
     * @throws IllegalArgumentException 当必填标识为空白时抛出
     * @throws NullPointerException 当 {@code type} 为 {@code null} 时抛出
     */
    public FlowControlEvent {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        Objects.requireNonNull(type, "type must not be null");
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("executionId must not be blank");
        }
        taskRunIds = taskRunIds == null ? List.of() : List.copyOf(taskRunIds);
        outputs = copyNullableValueMap(outputs);
    }

    /**
     * 创建集群控制广播事件。外部调用方必须通过本工厂或语义工厂构造，不得直接调用构造方法。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param type 控制事件类型；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskRunIds 目标步骤运行记录标识列表；允许为 {@code null}
     * @param finalState 最终状态；允许为 {@code null}
     * @param outputs 流程输出映射；允许为 {@code null}
     * @param occurredAt UTC 毫秒时间戳
     * @return 不可变的 {@link FlowControlEvent} 实例
     */
    public static FlowControlEvent from(
        String eventId,
        Type type,
        String tenantId,
        String executionId,
        List<String> taskRunIds,
        State.Type finalState,
        Map<String, Object> outputs,
        long occurredAt
    ) {
        return new FlowControlEvent(eventId, type, tenantId, executionId, taskRunIds, finalState, outputs, occurredAt);
    }

    /**
     * 创建终止在途任务控制广播事件（{@link Type#KILL}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param taskRunIds 指定中断的步骤运行记录标识列表；整实例终止可传空列表或 {@code null}
     * @param occurredAt UTC 毫秒时间戳
     * @return {@link Type#KILL} 控制事件
     */
    public static FlowControlEvent kill(
        String eventId,
        String tenantId,
        String executionId,
        List<String> taskRunIds,
        long occurredAt
    ) {
        return from(eventId, Type.KILL, tenantId, executionId, taskRunIds, null, null, occurredAt);
    }

    /**
     * 创建执行终态唤醒广播事件（{@link Type#EXECUTION_TERMINATED}）。
     *
     * @param eventId 事件唯一标识
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param finalState 最终状态；不能为 {@code null}
     * @param outputs 流程级输出映射；允许为 {@code null}
     * @param occurredAt UTC 毫秒时间戳
     * @return {@link Type#EXECUTION_TERMINATED} 控制事件
     */
    public static FlowControlEvent executionTerminated(
        String eventId,
        String tenantId,
        String executionId,
        State.Type finalState,
        Map<String, Object> outputs,
        long occurredAt
    ) {
        Objects.requireNonNull(finalState, "finalState must not be null");
        return from(eventId, Type.EXECUTION_TERMINATED, tenantId, executionId, List.of(), finalState, outputs, occurredAt);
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
