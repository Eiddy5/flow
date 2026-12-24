package org.flow.core.runtime.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.flow.core.models.flows.State;

/**
 * 节点执行只读轨迹投影，服务于 {@code ExecutionService.findNodeTraces} 对外轨迹查询。
 *
 * @param taskId 步骤定义标识；不能为 {@code null} 或空白
 * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
 * @param parentTaskRunId 父步骤运行记录标识；顶层步骤时为 {@code null}
 * @param attempt 对应尝试序号；未执行尝试时可为 0，已执行时从 1 开始
 * @param state 节点当前或终态状态；不能为 {@code null}
 * @param startedAt 节点开始时间 UTC 毫秒值；尚未开始时为 {@code null}
 * @param endedAt 节点结束时间 UTC 毫秒值；尚未结束时为 {@code null}
 * @param durationMillis 节点执行耗时（毫秒）；尚未结束时为 {@code null}
 * @param outputs 节点输出键值对；防御性复制为不可变映射
 * @param errorMessage 失败原因摘要；无失败时为 {@code null}
 */
public record NodeTrace(
    String taskId,
    String taskRunId,
    String parentTaskRunId,
    int attempt,
    State.Type state,
    Long startedAt,
    Long endedAt,
    Long durationMillis,
    Map<String, Object> outputs,
    String errorMessage
) {
    /**
     * 紧凑构造方法，校验必填字段并对输出映射执行防御性不可变复制。
     *
     * @param taskId 步骤标识；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param parentTaskRunId 父步骤运行记录标识；允许为 {@code null}
     * @param attempt 尝试序号；必须大于等于 0
     * @param state 节点状态；不能为 {@code null}
     * @param startedAt 开始时间 UTC 毫秒值；允许为 {@code null}
     * @param endedAt 结束时间 UTC 毫秒值；允许为 {@code null}
     * @param durationMillis 耗时毫秒值；允许为 {@code null}
     * @param outputs 输出映射；允许为 {@code null}，将被复制为不可变映射
     * @param errorMessage 错误摘要；允许为 {@code null}
     * @throws IllegalArgumentException 当必填标识为空白或 {@code attempt < 0} 时抛出
     * @throws NullPointerException 当 {@code state} 为 {@code null} 时抛出
     */
    public NodeTrace {
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        if (taskRunId == null || taskRunId.isBlank()) {
            throw new IllegalArgumentException("taskRunId must not be blank");
        }
        if (attempt < 0) {
            throw new IllegalArgumentException("attempt must be >= 0");
        }
        Objects.requireNonNull(state, "state must not be null");
        outputs = copyNullableValueMap(outputs);
    }

    /**
     * 创建节点只读轨迹投影实例。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
     *
     * @param taskId 步骤标识；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param parentTaskRunId 父步骤运行记录标识；允许为 {@code null}
     * @param attempt 尝试序号；必须大于等于 0
     * @param state 节点状态；不能为 {@code null}
     * @param startedAt 开始时间 UTC 毫秒值；允许为 {@code null}
     * @param endedAt 结束时间 UTC 毫秒值；允许为 {@code null}
     * @param durationMillis 耗时毫秒值；允许为 {@code null}
     * @param outputs 输出映射；允许为 {@code null}
     * @param errorMessage 错误摘要；允许为 {@code null}
     * @return 不可变的 {@link NodeTrace} 实例
     */
    public static NodeTrace from(
        String taskId,
        String taskRunId,
        String parentTaskRunId,
        int attempt,
        State.Type state,
        Long startedAt,
        Long endedAt,
        Long durationMillis,
        Map<String, Object> outputs,
        String errorMessage
    ) {
        return new NodeTrace(
            taskId,
            taskRunId,
            parentTaskRunId,
            attempt,
            state,
            startedAt,
            endedAt,
            durationMillis,
            outputs,
            errorMessage
        );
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
