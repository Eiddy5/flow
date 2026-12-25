package org.flow.core.runtime.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.flow.core.models.flows.State;

/**
 * 单次节点尝试（{@code attempt}）的持久化产出回执，映射 {@code task_outputs} 表。
 *
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param executionId 所属执行实例编号；不能为 {@code null} 或空白
 * @param taskId 步骤定义标识；不能为 {@code null} 或空白
 * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
 * @param attempt 本次执行尝试序号（从 1 开始）；必须大于等于 1
 * @param outcomeState 本次尝试的收敛结果状态；不能为 {@code null}
 * @param values 本次尝试产出的键值对；防御性复制为不可变映射，允许为空映射
 * @param errorMessage 失败原因摘要；成功时可为 {@code null}
 * @param createdAt 回执写入的 UTC 毫秒时间戳
 */
public record TaskOutputReceipt(
    String tenantId,
    String executionId,
    String taskId,
    String taskRunId,
    int attempt,
    State.Type outcomeState,
    Map<String, Object> values,
    String errorMessage,
    long createdAt
) {
    /** 失败或终止回执在 {@code task_outputs.value} 中持久化错误元数据的受控内置保留键（绝不暴露给业务输出）。 */
    public static final String INTERNAL_FAILURE_META_KEY = "__flow_failure_meta";

    /**
     * 紧凑构造方法，校验必填字段与尝试序号并对输出映射做防御性不可变复制。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskId 步骤标识；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param attempt 尝试序号；必须大于等于 1
     * @param outcomeState 收敛状态；不能为 {@code null}
     * @param values 输出映射；允许为 {@code null} 或包含 {@code null} 值，将被复制为不可变映射
     * @param errorMessage 失败原因摘要；允许为 {@code null}
     * @param createdAt 创建时间 UTC 毫秒值
     * @throws IllegalArgumentException 当必填标识为空白或 {@code attempt < 1} 时抛出
     * @throws NullPointerException 当 {@code outcomeState} 为 {@code null} 时抛出
     */
    public TaskOutputReceipt {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("executionId must not be blank");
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
        Objects.requireNonNull(outcomeState, "outcomeState must not be null");
        values = copyNullableValueMap(values);
    }

    /**
     * 创建节点尝试产出回执实例。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskId 步骤标识；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param attempt 尝试序号（从 1 开始）；必须大于等于 1
     * @param outcomeState 本次尝试的结果状态；不能为 {@code null}
     * @param values 输出键值对；允许为 {@code null}
     * @param errorMessage 错误摘要；允许为 {@code null}
     * @param createdAt UTC 毫秒时间戳
     * @return 不可变的 {@link TaskOutputReceipt} 实例
     */
    public static TaskOutputReceipt from(
        String tenantId,
        String executionId,
        String taskId,
        String taskRunId,
        int attempt,
        State.Type outcomeState,
        Map<String, Object> values,
        String errorMessage,
        long createdAt
    ) {
        return new TaskOutputReceipt(
            tenantId,
            executionId,
            taskId,
            taskRunId,
            attempt,
            outcomeState,
            values,
            errorMessage,
            createdAt
        );
    }

    /**
     * 生成与 {@code task_outputs.key} 一致的复合主键字符串。
     *
     * @return 格式为 {@code tenantId_taskRunId_attempt} 的主键字符串
     */
    public String primaryKey() {
        return buildKey(tenantId, taskRunId, attempt);
    }

    /**
     * 返回剥离内部保留键 {@value #INTERNAL_FAILURE_META_KEY} 后的不可变业务输出映射，
     * 供状态机表达式求值、任务上游输出加载、C8 幂等重放与节点轨迹查询统一消费。
     *
     * @return 不含内部失败元数据键的不可变业务输出映射；无业务字段时返回空映射
     */
    public Map<String, Object> businessValues() {
        if (values.isEmpty()) {
            return Collections.emptyMap();
        }
        if (!values.containsKey(INTERNAL_FAILURE_META_KEY)) {
            return values;
        }
        if (values.size() == 1) {
            return Collections.emptyMap();
        }
        Map<String, Object> cleaned = new LinkedHashMap<>(values.size());
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            if (!INTERNAL_FAILURE_META_KEY.equals(entry.getKey())) {
                cleaned.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(cleaned);
    }

    /**
     * 按统一格式拼接 {@code task_outputs.key} 复合主键。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param attempt 尝试序号；必须大于等于 1
     * @return 拼接后的主键字符串
     */
    public static String buildKey(String tenantId, String taskRunId, int attempt) {
        return tenantId + "_" + taskRunId + "_" + attempt;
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
