package org.flow.core.runtime.events;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 定时与日期触发配置同步事件，由流程定义变更后发出，驱动外部调度器幂等回查 {@code triggers} 表完成同步。
 *
 * @param eventId 事件唯一标识；不能为 {@code null} 或空白
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param flowId 流程标识；不能为 {@code null} 或空白
 * @param revision 变更后的流程版本号；必须大于等于 1
 * @param disabled 流程是否处于禁用态
 * @param deleted 流程是否已删除
 * @param occurredAt 事件产生的 UTC 毫秒时间戳
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CronSyncEvent(
    String eventId,
    String tenantId,
    String flowId,
    int revision,
    boolean disabled,
    boolean deleted,
    long occurredAt
) {
    /**
     * 紧凑构造方法，校验必填标识与版本号合法性。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param revision 流程版本号；必须大于等于 1
     * @param disabled 是否禁用
     * @param deleted 是否删除
     * @param occurredAt UTC 毫秒时间戳
     * @throws IllegalArgumentException 当必填标识为空白或 {@code revision < 1} 时抛出
     */
    public CronSyncEvent {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (flowId == null || flowId.isBlank()) {
            throw new IllegalArgumentException("flowId must not be blank");
        }
        if (revision < 1) {
            throw new IllegalArgumentException("revision must be >= 1");
        }
    }

    /**
     * 创建定时触发配置同步事件。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
     *
     * @param eventId 事件唯一标识；不能为 {@code null} 或空白
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param revision 流程版本号；必须大于等于 1
     * @param disabled 是否禁用
     * @param deleted 是否删除
     * @param occurredAt UTC 毫秒时间戳
     * @return 不可变的 {@link CronSyncEvent} 实例
     */
    public static CronSyncEvent from(
        String eventId,
        String tenantId,
        String flowId,
        int revision,
        boolean disabled,
        boolean deleted,
        long occurredAt
    ) {
        return new CronSyncEvent(eventId, tenantId, flowId, revision, disabled, deleted, occurredAt);
    }
}
