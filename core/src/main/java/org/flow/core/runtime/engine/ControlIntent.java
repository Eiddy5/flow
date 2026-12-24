package org.flow.core.runtime.engine;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.flow.core.models.flows.FlowWithSource;

/**
 * 执行实例同步控制意图，用于驱动 {@link FlowAdvanceEngine#applyControl} 执行
 * 暂停、定向恢复、强行终止、失败原位重启与指定步骤重放。
 *
 * @param type 控制指令类型；不能为 {@code null}
 * @param eventId 本次控制操作对应的全局唯一事件标识；不能为 {@code null} 或空白
 * @param actorId 发起控制的操作者标识；系统内部触发时允许为 {@code null}
 * @param taskRunId 定向恢复或指定重放的目标步骤运行记录标识；其他控制类型允许为 {@code null}
 * @param onResumeInputs 恢复暂停节点时提交的输入键值映射；防御性复制为不可变映射
 * @param targetFlow 失败原位重启或重放时指定的目标流程版本；未指定换版本时为 {@code null}
 * @param replayExecutionId 重放操作为新实例预分配的实例编号；非重放操作为 {@code null}
 * @param occurredAt 控制指令发起时的 UTC 毫秒时间戳
 */
public record ControlIntent(
    Type type,
    String eventId,
    String actorId,
    String taskRunId,
    Map<String, Object> onResumeInputs,
    FlowWithSource targetFlow,
    String replayExecutionId,
    long occurredAt
) {
    /**
     * 运行时控制指令类型枚举。
     */
    public enum Type {
        /** 主动挂起运行中的执行实例。 */
        PAUSE,
        /** 恢复主动暂停或定向恢复指定暂停节点。 */
        RESUME,
        /** 强行终止执行实例并级联停止在途任务与子执行。 */
        KILL,
        /** 对失败实例执行原位重启（支持原版本或结构兼容的新版本）。 */
        RESTART,
        /** 基于源实例快照从指定步骤派生全新运行实例重放。 */
        REPLAY
    }

    /**
     * 紧凑构造方法，校验必填类型与事件标识并对恢复输入映射做防御性不可变复制。
     *
     * @param type 控制指令类型；不能为 {@code null}
     * @param eventId 控制事件标识；不能为 {@code null} 或空白
     * @param actorId 操作者标识；允许为 {@code null}
     * @param taskRunId 目标步骤运行记录标识；允许为 {@code null}
     * @param onResumeInputs 恢复输入映射；允许为 {@code null}
     * @param targetFlow 目标流程定义；允许为 {@code null}
     * @param replayExecutionId 重放新实例编号；允许为 {@code null}
     * @param occurredAt UTC 毫秒时间戳
     * @throws NullPointerException 当 {@code type} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当 {@code eventId} 为空白时抛出
     */
    public ControlIntent {
        Objects.requireNonNull(type, "type must not be null");
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        onResumeInputs = copyNullableValueMap(onResumeInputs);
    }

    /**
     * 创建完整的控制意图对象。外部调用方必须通过本工厂或语义工厂构造，不得直接调用构造方法。
     *
     * @param type 控制指令类型；不能为 {@code null}
     * @param eventId 控制事件标识；不能为 {@code null} 或空白
     * @param actorId 操作者标识；允许为 {@code null}
     * @param taskRunId 目标步骤运行记录标识；允许为 {@code null}
     * @param onResumeInputs 恢复输入映射；允许为 {@code null}
     * @param targetFlow 目标流程定义；允许为 {@code null}
     * @param replayExecutionId 重放新实例编号；允许为 {@code null}
     * @param occurredAt UTC 毫秒时间戳
     * @return 不可变的 {@link ControlIntent} 实例
     */
    public static ControlIntent from(
        Type type,
        String eventId,
        String actorId,
        String taskRunId,
        Map<String, Object> onResumeInputs,
        FlowWithSource targetFlow,
        String replayExecutionId,
        long occurredAt
    ) {
        return new ControlIntent(type, eventId, actorId, taskRunId, onResumeInputs, targetFlow, replayExecutionId, occurredAt);
    }

    /**
     * 创建主动暂停控制意图（{@link Type#PAUSE}）。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param actorId 操作者标识；允许为 {@code null}
     * @param occurredAt UTC 毫秒时间戳
     * @return 主动暂停控制意图
     */
    public static ControlIntent pause(String eventId, String actorId, long occurredAt) {
        return from(Type.PAUSE, eventId, actorId, null, null, null, null, occurredAt);
    }

    /**
     * 创建定向恢复或整实例恢复控制意图（{@link Type#RESUME}）。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param actorId 恢复操作者标识；允许为 {@code null}
     * @param taskRunId 目标暂停步骤运行记录标识；恢复主动暂停或单暂停时允许为 {@code null}
     * @param onResumeInputs 恢复输入键值对；允许为 {@code null}
     * @param occurredAt UTC 毫秒时间戳
     * @return 恢复控制意图
     */
    public static ControlIntent resume(
        String eventId,
        String actorId,
        String taskRunId,
        Map<String, Object> onResumeInputs,
        long occurredAt
    ) {
        return from(Type.RESUME, eventId, actorId, taskRunId, onResumeInputs, null, null, occurredAt);
    }

    /**
     * 创建强行终止控制意图（{@link Type#KILL}）。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param actorId 操作者标识；允许为 {@code null}
     * @param occurredAt UTC 毫秒时间戳
     * @return 终止控制意图
     */
    public static ControlIntent kill(String eventId, String actorId, long occurredAt) {
        return from(Type.KILL, eventId, actorId, null, null, null, null, occurredAt);
    }

    /**
     * 创建失败实例原位重启控制意图（{@link Type#RESTART}）。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param actorId 操作者标识；允许为 {@code null}
     * @param targetFlow 指定重启采用的新版本流程定义；沿用原版本时传 {@code null}
     * @param occurredAt UTC 毫秒时间戳
     * @return 原位重启控制意图
     */
    public static ControlIntent restart(
        String eventId,
        String actorId,
        FlowWithSource targetFlow,
        long occurredAt
    ) {
        return from(Type.RESTART, eventId, actorId, null, null, targetFlow, null, occurredAt);
    }

    /**
     * 创建指定步骤重放控制意图（{@link Type#REPLAY}）。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param actorId 操作者标识；允许为 {@code null}
     * @param taskRunId 源实例中重放起始步骤的运行记录标识；允许为 {@code null} 表示从头重放
     * @param targetFlow 指定重放采用的目标流程版本；沿用源版本时传 {@code null}
     * @param replayExecutionId 派生新实例的编号；允许为 {@code null}（由状态机自动生成）
     * @param occurredAt UTC 毫秒时间戳
     * @return 指定步骤重放控制意图
     */
    public static ControlIntent replay(
        String eventId,
        String actorId,
        String taskRunId,
        FlowWithSource targetFlow,
        String replayExecutionId,
        long occurredAt
    ) {
        return from(Type.REPLAY, eventId, actorId, taskRunId, null, targetFlow, replayExecutionId, occurredAt);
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
