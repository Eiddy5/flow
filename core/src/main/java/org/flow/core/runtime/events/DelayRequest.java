package org.flow.core.runtime.events;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 耐用延迟调度请求，用于通过 {@code FlowTimerPort} 在 Temporal 中登记单次延迟唤醒任务。
 *
 * @param workflowId Temporal 工作流唯一标识（如 {@code flow-delay:{tenantId}:{execId}:{taskRunId}:{delayId}}）；不能为 {@code null} 或空白
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param executionId 关联执行实例编号；独立日期触发尚未创建实例时允许为 {@code null}
 * @param taskRunId 关联步骤运行记录标识；流程级重试或日期触发时允许为 {@code null}
 * @param delayId 延迟实例唯一标识；不能为 {@code null} 或空白
 * @param fireAtMillis 预定触发的 UTC 毫秒时间戳
 * @param purpose 延迟用途标识（如 {@code SLEEP}、{@code PAUSE_TIMEOUT}、{@code RETRY_BACKOFF}、{@code DELAYED_SUBFLOW}、{@code SCHEDULE_ON_DATE}）；不能为 {@code null} 或空白
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DelayRequest(
    String workflowId,
    String tenantId,
    String executionId,
    String taskRunId,
    String delayId,
    long fireAtMillis,
    String purpose
) {
    /**
     * 紧凑构造方法，校验必填标识非空非空白。
     *
     * @param workflowId Temporal 工作流标识；不能为 {@code null} 或空白
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；允许为 {@code null}
     * @param taskRunId 步骤运行记录标识；允许为 {@code null}
     * @param delayId 延迟标识；不能为 {@code null} 或空白
     * @param fireAtMillis 预定触发的 UTC 毫秒时间戳
     * @param purpose 延迟用途标识；不能为 {@code null} 或空白
     * @throws IllegalArgumentException 当必填标识为空白时抛出
     */
    public DelayRequest {
        if (workflowId == null || workflowId.isBlank()) {
            throw new IllegalArgumentException("workflowId must not be blank");
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (delayId == null || delayId.isBlank()) {
            throw new IllegalArgumentException("delayId must not be blank");
        }
        if (purpose == null || purpose.isBlank()) {
            throw new IllegalArgumentException("purpose must not be blank");
        }
    }

    /**
     * 创建耐用延迟调度请求。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
     *
     * @param workflowId Temporal 工作流唯一标识；不能为 {@code null} 或空白
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 关联执行实例编号；允许为 {@code null}
     * @param taskRunId 关联步骤运行记录标识；允许为 {@code null}
     * @param delayId 延迟唯一标识；不能为 {@code null} 或空白
     * @param fireAtMillis 预定触发的 UTC 毫秒时间戳
     * @param purpose 延迟用途标识；不能为 {@code null} 或空白
     * @return 不可变的 {@link DelayRequest} 实例
     */
    public static DelayRequest from(
        String workflowId,
        String tenantId,
        String executionId,
        String taskRunId,
        String delayId,
        long fireAtMillis,
        String purpose
    ) {
        return new DelayRequest(workflowId, tenantId, executionId, taskRunId, delayId, fireAtMillis, purpose);
    }

    /**
     * 按规范格式构造执行实例延迟任务的 Temporal {@code workflowId}。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；流程级延迟传 {@code null} 时自动使用 {@code "_"} 占位
     * @param delayId 延迟唯一标识；不能为 {@code null} 或空白
     * @return 格式为 {@code flow-delay:{tenantId}:{executionId}:{taskRunId}:{delayId}} 的工作流标识
     */
    public static String delayWorkflowId(String tenantId, String executionId, String taskRunId, String delayId) {
        String normalizedTaskRunId = (taskRunId == null || taskRunId.isBlank()) ? "_" : taskRunId;
        return "flow-delay:" + tenantId + ":" + executionId + ":" + normalizedTaskRunId + ":" + delayId;
    }
}
