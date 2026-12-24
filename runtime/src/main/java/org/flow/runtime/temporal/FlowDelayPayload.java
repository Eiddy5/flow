package org.flow.runtime.temporal;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.flow.core.runtime.events.DelayRequest;
import org.flow.plugin.core.trigger.Schedule;
import org.flow.plugin.core.trigger.ScheduleOnDates;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import io.micronaut.core.annotation.Nullable;

/**
 * {@link FlowDelayWorkflow} 的不可变载荷信封，统一承接执行内耐用延迟唤醒、Cron 周期触发
 * 与指定日期触发所需的最小上下文字段。外部必须通过静态工厂方法构造。
 *
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param executionId 关联执行实例编号；Cron 或指定日期触发尚未创建实例时可为 {@code null}
 * @param taskRunId 关联步骤运行记录标识；流程级或触发器级唤醒时可为 {@code null}
 * @param delayId 延迟实例唯一标识；不能为 {@code null} 或空白
 * @param fireAtMillis 预定触发的 UTC 毫秒时间戳（Cron 立即唤醒时为 {@code 0L}）
 * @param purpose 唤醒用途标识（如 {@code SLEEP}、{@code PAUSE_TIMEOUT}、{@code CRON_TRIGGER}、{@code SCHEDULE_ON_DATE}）；不能为 {@code null} 或空白
 * @param flowId 触发器归属流程标识；仅 Cron 或指定日期触发时有值
 * @param triggerId 触发器标识；仅 Cron 或指定日期触发时有值
 * @param triggerType 触发器插件类型全限定名；仅 Cron 或指定日期触发时有值
 * @param inputs 触发器附加输入参数映射；防御性复制为不可变映射
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FlowDelayPayload(
    String tenantId,
    @Nullable String executionId,
    @Nullable String taskRunId,
    String delayId,
    long fireAtMillis,
    String purpose,
    @Nullable String flowId,
    @Nullable String triggerId,
    @Nullable String triggerType,
    Map<String, Object> inputs
) {
    /** Cron 定时触发器唤醒用途常量。 */
    public static final String PURPOSE_CRON_TRIGGER = "CRON_TRIGGER";
    /** 指定日期触发器唤醒用途常量。 */
    public static final String PURPOSE_SCHEDULE_ON_DATE = "SCHEDULE_ON_DATE";

    /**
     * 紧凑构造方法，校验核心必填标识并对输入映射执行防御性不可变复制。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号；允许为 {@code null}
     * @param taskRunId 步骤运行记录标识；允许为 {@code null}
     * @param delayId 延迟标识
     * @param fireAtMillis 预定触发 UTC 毫秒时间戳
     * @param purpose 唤醒用途标识
     * @param flowId 流程标识；允许为 {@code null}
     * @param triggerId 触发器标识；允许为 {@code null}
     * @param triggerType 触发器类型；允许为 {@code null}
     * @param inputs 触发器输入映射；允许为 {@code null}
     */
    public FlowDelayPayload {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (delayId == null || delayId.isBlank()) {
            throw new IllegalArgumentException("delayId must not be blank");
        }
        if (purpose == null || purpose.isBlank()) {
            throw new IllegalArgumentException("purpose must not be blank");
        }
        inputs = copyNullableValueMap(inputs);
    }

    /**
     * 构造完整的延迟唤醒载荷实例。外部调用方必须通过本工厂或语义工厂构造，禁止直接调用构造方法。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；允许为 {@code null}
     * @param taskRunId 步骤运行记录标识；允许为 {@code null}
     * @param delayId 延迟唯一标识；不能为 {@code null} 或空白
     * @param fireAtMillis 预定触发 UTC 毫秒时间戳
     * @param purpose 唤醒用途标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；允许为 {@code null}
     * @param triggerId 触发器标识；允许为 {@code null}
     * @param triggerType 触发器类型；允许为 {@code null}
     * @param inputs 附加输入映射；允许为 {@code null}
     * @return 不可变的 {@link FlowDelayPayload} 实例
     */
    public static FlowDelayPayload from(
        String tenantId,
        @Nullable String executionId,
        @Nullable String taskRunId,
        String delayId,
        long fireAtMillis,
        String purpose,
        @Nullable String flowId,
        @Nullable String triggerId,
        @Nullable String triggerType,
        @Nullable Map<String, Object> inputs
    ) {
        return new FlowDelayPayload(
            tenantId,
            executionId,
            taskRunId,
            delayId,
            fireAtMillis,
            purpose,
            flowId,
            triggerId,
            triggerType,
            inputs
        );
    }

    /**
     * 从领域层 {@link DelayRequest} 转换构造执行内延迟唤醒载荷。
     *
     * @param request 耐用延迟调度请求；不能为 {@code null}
     * @return 对应的 {@link FlowDelayPayload} 实例
     */
    public static FlowDelayPayload forDelay(DelayRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request must not be null");
        }
        return from(
            request.tenantId(),
            request.executionId(),
            request.taskRunId(),
            request.delayId(),
            request.fireAtMillis(),
            request.purpose(),
            null,
            null,
            null,
            null
        );
    }

    /**
     * 构造 Cron 定时触发器立即唤醒载荷（{@code fireAtMillis = 0L}，由 Temporal Schedule 精准按 Cron 时刻拉起）。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param triggerId 触发器标识
     * @param inputs 触发器配置输入映射；允许为 {@code null}
     * @return Cron 触发专用载荷
     */
    public static FlowDelayPayload forCron(
        String tenantId,
        String flowId,
        String triggerId,
        @Nullable Map<String, Object> inputs
    ) {
        return from(
            tenantId,
            null,
            null,
            "cron:" + flowId + ":" + triggerId,
            0L,
            PURPOSE_CRON_TRIGGER,
            flowId,
            triggerId,
            Schedule.class.getName(),
            inputs
        );
    }

    /**
     * 构造指定日期触发器（{@link ScheduleOnDates}）耐用延迟载荷。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param triggerId 触发器标识
     * @param fireAtMillis 预定触发的 UTC 毫秒时间戳
     * @param inputs 触发器配置输入映射；允许为 {@code null}
     * @return 指定日期触发专用载荷
     */
    public static FlowDelayPayload forDateTrigger(
        String tenantId,
        String flowId,
        String triggerId,
        long fireAtMillis,
        @Nullable Map<String, Object> inputs
    ) {
        return from(
            tenantId,
            null,
            null,
            "date:" + flowId + ":" + triggerId + ":" + fireAtMillis,
            fireAtMillis,
            PURPOSE_SCHEDULE_ON_DATE,
            flowId,
            triggerId,
            ScheduleOnDates.class.getName(),
            inputs
        );
    }

    /**
     * 判断当前载荷是否属于 Cron 或指定日期的流程触发唤醒（需投递 {@code CRON_TRIGGER} 事件）。
     *
     * @return 属于触发器启动类唤醒返回 {@code true}，执行内延迟唤醒返回 {@code false}
     */
    @JsonIgnore
    public boolean isCronOrDateTrigger() {
        return PURPOSE_CRON_TRIGGER.equals(purpose) || PURPOSE_SCHEDULE_ON_DATE.equals(purpose);
    }

    /**
     * 防御性复制允许包含 {@code null} 值的映射为不可变映射。
     *
     * @param source 源映射；允许为 {@code null}
     * @return 不可变映射
     */
    private static Map<String, Object> copyNullableValueMap(@Nullable Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
