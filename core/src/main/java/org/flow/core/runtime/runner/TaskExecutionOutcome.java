package org.flow.core.runtime.runner;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.flow.core.models.flows.State;
import org.flow.core.runtime.model.TaskOutputReceipt;

/**
 * {@link FlowTaskRunner} 执行单个叶子任务尝试后的结构化结果记录，
 * 完整承载收敛状态、产出映射、错误语义（可重试性与错误码）、超时标记、回执重放标记与完成时间。
 *
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param executionId 执行实例编号；不能为 {@code null} 或空白
 * @param taskId 步骤定义标识；不能为 {@code null} 或空白
 * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
 * @param attempt 本次尝试序号；必须大于等于 1
 * @param outcomeState 本次尝试的收敛状态；不能为 {@code null}
 * @param outputs 节点产出键值映射；防御性复制为不可变映射
 * @param errorMessage 失败原因摘要；成功时为 {@code null}
 * @param errorCode 可选错误码；无错误码时为 {@code null}
 * @param retryable 失败是否允许按状态机重试策略重试；成功、永久错或被终止时为 {@code false}
 * @param timedOut 是否因单任务超时中断而失败
 * @param replayedFromReceipt 是否命中既有 {@code (tenantId, taskRunId, attempt)} 回执并跳过业务执行
 * @param dropped 是否因执行实例不存在或已处于不可变终态而直接丢弃（未落回执、未发推进事件）
 * @param completedAt 完成时的 UTC 毫秒时间戳
 */
public record TaskExecutionOutcome(
    String tenantId,
    String executionId,
    String taskId,
    String taskRunId,
    int attempt,
    State.Type outcomeState,
    Map<String, Object> outputs,
    String errorMessage,
    String errorCode,
    boolean retryable,
    boolean timedOut,
    boolean replayedFromReceipt,
    boolean dropped,
    long completedAt
) {
    /**
     * 紧凑构造方法，校验必填标识、尝试序号与收敛状态并对输出映射做防御性不可变复制。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskId 步骤定义标识；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param attempt 尝试序号；必须大于等于 1
     * @param outcomeState 收敛状态；不能为 {@code null}
     * @param outputs 输出映射；允许为 {@code null}
     * @param errorMessage 错误摘要；允许为 {@code null}
     * @param errorCode 错误码；允许为 {@code null}
     * @param retryable 是否可重试
     * @param timedOut 是否超时
     * @param replayedFromReceipt 是否从既有回执重放
     * @param dropped 是否直接丢弃
     * @param completedAt 完成时间 UTC 毫秒值
     * @throws IllegalArgumentException 当必填标识为空白或 {@code attempt < 1} 时抛出
     * @throws NullPointerException 当 {@code outcomeState} 为 {@code null} 时抛出
     */
    public TaskExecutionOutcome {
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
        outputs = copyNullableValueMap(outputs);
    }

    /**
     * 创建完整的任务执行结果实例。外部调用方必须通过本工厂或语义工厂构造，不得直接调用构造方法。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskId 步骤标识；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param attempt 尝试序号；必须大于等于 1
     * @param outcomeState 收敛状态；不能为 {@code null}
     * @param outputs 输出映射；允许为 {@code null}
     * @param errorMessage 错误摘要；允许为 {@code null}
     * @param errorCode 错误码；允许为 {@code null}
     * @param retryable 是否可重试
     * @param timedOut 是否超时
     * @param replayedFromReceipt 是否从回执重放
     * @param dropped 是否直接丢弃
     * @param completedAt 完成时间 UTC 毫秒值
     * @return 不可变的 {@link TaskExecutionOutcome} 实例
     */
    public static TaskExecutionOutcome from(
        String tenantId,
        String executionId,
        String taskId,
        String taskRunId,
        int attempt,
        State.Type outcomeState,
        Map<String, Object> outputs,
        String errorMessage,
        String errorCode,
        boolean retryable,
        boolean timedOut,
        boolean replayedFromReceipt,
        boolean dropped,
        long completedAt
    ) {
        return new TaskExecutionOutcome(
            tenantId,
            executionId,
            taskId,
            taskRunId,
            attempt,
            outcomeState,
            outputs,
            errorMessage,
            errorCode,
            retryable,
            timedOut,
            replayedFromReceipt,
            dropped,
            completedAt
        );
    }

    /**
     * 构造正常完成（含自定义 {@code SUCCESS}/{@code WARNING} 等状态）的执行结果。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param taskId 步骤标识
     * @param taskRunId 步骤运行记录标识
     * @param attempt 尝试序号
     * @param outcomeState 收敛状态
     * @param outputs 输出映射；允许为 {@code null}
     * @param completedAt 完成时间 UTC 毫秒值
     * @return 不可变的 {@link TaskExecutionOutcome} 实例
     */
    public static TaskExecutionOutcome completed(
        String tenantId,
        String executionId,
        String taskId,
        String taskRunId,
        int attempt,
        State.Type outcomeState,
        Map<String, Object> outputs,
        long completedAt
    ) {
        return from(
            tenantId,
            executionId,
            taskId,
            taskRunId,
            attempt,
            outcomeState,
            outputs,
            null,
            null,
            false,
            false,
            false,
            false,
            completedAt
        );
    }

    /**
     * 构造失败结果，显式保留是否可重试、可选错误码与超时标记。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param taskId 步骤标识
     * @param taskRunId 步骤运行记录标识
     * @param attempt 尝试序号
     * @param errorMessage 错误摘要；允许为 {@code null}
     * @param errorCode 错误码；允许为 {@code null}
     * @param retryable 是否允许状态机重试
     * @param timedOut 是否因超时中断失败
     * @param completedAt 完成时间 UTC 毫秒值
     * @return 不可变的失败 {@link TaskExecutionOutcome} 实例
     */
    public static TaskExecutionOutcome failed(
        String tenantId,
        String executionId,
        String taskId,
        String taskRunId,
        int attempt,
        String errorMessage,
        String errorCode,
        boolean retryable,
        boolean timedOut,
        long completedAt
    ) {
        return from(
            tenantId,
            executionId,
            taskId,
            taskRunId,
            attempt,
            State.Type.FAILED,
            Collections.emptyMap(),
            errorMessage,
            errorCode,
            retryable,
            timedOut,
            false,
            false,
            completedAt
        );
    }

    /**
     * 构造被终止（{@link State.Type#KILLED}）的执行结果。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param taskId 步骤标识
     * @param taskRunId 步骤运行记录标识
     * @param attempt 尝试序号
     * @param reason 终止原因说明；允许为 {@code null}
     * @param completedAt 完成时间 UTC 毫秒值
     * @return 不可变的终止 {@link TaskExecutionOutcome} 实例
     */
    public static TaskExecutionOutcome killed(
        String tenantId,
        String executionId,
        String taskId,
        String taskRunId,
        int attempt,
        String reason,
        long completedAt
    ) {
        return from(
            tenantId,
            executionId,
            taskId,
            taskRunId,
            attempt,
            State.Type.KILLED,
            Collections.emptyMap(),
            reason,
            "TASK_KILLED",
            false,
            false,
            false,
            false,
            completedAt
        );
    }

    /**
     * 基于已有持久化回执构造 C8 幂等重放结果（不含扩展失败元数据时使用）。
     *
     * @param receipt 已落盘的尝试级回执；不能为 {@code null}
     * @param replayedAt 重放补发时的 UTC 毫秒时间戳
     * @return {@code replayedFromReceipt} 为 {@code true} 的 {@link TaskExecutionOutcome} 实例
     * @throws NullPointerException 当 {@code receipt} 为 {@code null} 时抛出
     */
    public static TaskExecutionOutcome replayed(TaskOutputReceipt receipt, long replayedAt) {
        Objects.requireNonNull(receipt, "receipt must not be null");
        return replayed(receipt, receipt.values(), null, false, false, replayedAt);
    }

    /**
     * 基于已有持久化回执与还原后的业务产出、错误元数据构造 C8 幂等重放结果。
     *
     * @param receipt 已落盘的尝试级回执；不能为 {@code null}
     * @param businessOutputs 剥离内置元数据后的业务输出映射；允许为 {@code null}
     * @param errorCode 还原后的错误码；允许为 {@code null}
     * @param retryable 还原后的可重试标记
     * @param timedOut 还原后的超时标记
     * @param replayedAt 重放补发时的 UTC 毫秒时间戳
     * @return {@code replayedFromReceipt} 为 {@code true} 的 {@link TaskExecutionOutcome} 实例
     * @throws NullPointerException 当 {@code receipt} 为 {@code null} 时抛出
     */
    public static TaskExecutionOutcome replayed(
        TaskOutputReceipt receipt,
        Map<String, Object> businessOutputs,
        String errorCode,
        boolean retryable,
        boolean timedOut,
        long replayedAt
    ) {
        Objects.requireNonNull(receipt, "receipt must not be null");
        return from(
            receipt.tenantId(),
            receipt.executionId(),
            receipt.taskId(),
            receipt.taskRunId(),
            receipt.attempt(),
            receipt.outcomeState(),
            businessOutputs,
            receipt.errorMessage(),
            errorCode,
            retryable,
            timedOut,
            true,
            false,
            replayedAt
        );
    }

    /**
     * 构造直接丢弃（实例不存在或已处于不可变终态）的结果。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @param taskId 步骤标识
     * @param taskRunId 步骤运行记录标识
     * @param attempt 尝试序号
     * @param observedState 观测到的实例终态（实例不存在时可用 {@link State.Type#KILLED}）
     * @param reason 丢弃原因说明；允许为 {@code null}
     * @param completedAt 丢弃时的 UTC 毫秒时间戳
     * @return {@code dropped} 为 {@code true} 的 {@link TaskExecutionOutcome} 实例
     */
    public static TaskExecutionOutcome dropped(
        String tenantId,
        String executionId,
        String taskId,
        String taskRunId,
        int attempt,
        State.Type observedState,
        String reason,
        long completedAt
    ) {
        return from(
            tenantId,
            executionId,
            taskId,
            taskRunId,
            attempt,
            observedState,
            Collections.emptyMap(),
            reason,
            null,
            false,
            false,
            false,
            true,
            completedAt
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
