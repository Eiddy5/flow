package org.flow.core.runtime.events;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.flow.core.runtime.model.LoopRunMeta;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 叶子任务派发事件，经由 {@code flow_task} 通道投递至任意工作节点并由 {@code FlowTaskRunner} 执行。
 *
 * @param eventId 事件唯一标识；不能为 {@code null} 或空白
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param executionId 执行实例编号；不能为 {@code null} 或空白
 * @param flowId 流程标识；不能为 {@code null} 或空白
 * @param flowRevision 流程版本号
 * @param taskId 步骤定义标识；不能为 {@code null} 或空白
 * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
 * @param attempt 本次尝试序号（从 1 开始）；必须大于等于 1
 * @param actorId 触发或恢复操作者标识；后台自动触发时可为 {@code null}
 * @param timeoutMillis 单节点业务执行超时时长（毫秒）；未配置时可为 {@code null}
 * @param inputs 流程执行输入参数映射；防御性复制为不可变映射
 * @param variables 当前可见变量映射；防御性复制为不可变映射
 * @param loopRun 循环子执行祖先栈元数据；非循环执行时为 {@code null}
 * @param taskPayload 任务执行附加参数载荷；防御性复制为不可变映射
 * @param dispatchedAt 任务派发时的 UTC 毫秒时间戳
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FlowTaskDispatchEvent(
    String eventId,
    String tenantId,
    String executionId,
    String flowId,
    int flowRevision,
    String taskId,
    String taskRunId,
    int attempt,
    String actorId,
    Long timeoutMillis,
    Map<String, Object> inputs,
    Map<String, Object> variables,
    LoopRunMeta loopRun,
    Map<String, Object> taskPayload,
    long dispatchedAt
) {
    /**
     * 紧凑构造方法，校验必填标识与尝试序号并对全部映射执行防御性不可变复制。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param flowRevision 流程版本号
     * @param taskId 步骤标识；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param attempt 尝试序号；必须大于等于 1
     * @param actorId 操作者标识；允许为 {@code null}
     * @param timeoutMillis 业务超时毫秒数；允许为 {@code null}，非空时必须大于 0
     * @param inputs 执行输入映射；允许为 {@code null}
     * @param variables 变量映射；允许为 {@code null}
     * @param loopRun 循环祖先元数据；允许为 {@code null}
     * @param taskPayload 任务载荷映射；允许为 {@code null}
     * @param dispatchedAt 派发 UTC 毫秒时间戳
     * @throws IllegalArgumentException 当必填标识为空白、{@code attempt < 1} 或 {@code timeoutMillis <= 0} 时抛出
     */
    public FlowTaskDispatchEvent {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("executionId must not be blank");
        }
        if (flowId == null || flowId.isBlank()) {
            throw new IllegalArgumentException("flowId must not be blank");
        }
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        if (taskRunId == null || taskRunId.isBlank()) {
            throw new IllegalArgumentException("taskRunId must not be blank");
        }
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt must be >= 1");
        }
        if (timeoutMillis != null && timeoutMillis <= 0L) {
            throw new IllegalArgumentException("timeoutMillis must be > 0");
        }
        inputs = copyNullableValueMap(inputs);
        variables = copyNullableValueMap(variables);
        taskPayload = copyNullableValueMap(taskPayload);
    }

    /**
     * 创建叶子任务派发事件。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param flowRevision 流程版本号
     * @param taskId 步骤标识；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param attempt 尝试序号；必须大于等于 1
     * @param actorId 操作者标识；允许为 {@code null}
     * @param timeoutMillis 业务超时毫秒数；允许为 {@code null}
     * @param inputs 执行输入映射；允许为 {@code null}
     * @param variables 变量映射；允许为 {@code null}
     * @param loopRun 循环祖先元数据；允许为 {@code null}
     * @param taskPayload 任务载荷映射；允许为 {@code null}
     * @param dispatchedAt 派发 UTC 毫秒时间戳
     * @return 不可变的 {@link FlowTaskDispatchEvent} 实例
     */
    public static FlowTaskDispatchEvent from(
        String eventId,
        String tenantId,
        String executionId,
        String flowId,
        int flowRevision,
        String taskId,
        String taskRunId,
        int attempt,
        String actorId,
        Long timeoutMillis,
        Map<String, Object> inputs,
        Map<String, Object> variables,
        LoopRunMeta loopRun,
        Map<String, Object> taskPayload,
        long dispatchedAt
    ) {
        return new FlowTaskDispatchEvent(
            eventId,
            tenantId,
            executionId,
            flowId,
            flowRevision,
            taskId,
            taskRunId,
            attempt,
            actorId,
            timeoutMillis,
            inputs,
            variables,
            loopRun,
            taskPayload,
            dispatchedAt
        );
    }

    /**
     * 返回 {@code flow_task} 通道的投递键（{@code tenantId:taskRunId:attempt}）。
     *
     * @return 任务尝试级唯一消息键
     */
    public String messageKey() {
        return tenantId + ":" + taskRunId + ":" + attempt;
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
