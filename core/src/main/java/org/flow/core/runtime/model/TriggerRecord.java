package org.flow.core.runtime.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 触发器持久化记录，统一承接 {@code triggers} 表的配置同步记录（{@link TriggerRecordType#CONFIG}）
 * 与多上游汇聚窗口记录（{@link TriggerRecordType#WINDOW}）。
 *
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param flowId 所属流程标识；不能为 {@code null} 或空白
 * @param triggerId 触发器标识；不能为 {@code null} 或空白
 * @param recordType 记录类型（{@code CONFIG} 或 {@code WINDOW}）；不能为 {@code null}
 * @param windowKey 窗口分片标识；{@code CONFIG} 类型自动归一化为 {@value #CONFIG_WINDOW_KEY}
 * @param temporalScheduleId Temporal Schedule 或延迟标识；仅 {@code CONFIG} 类型适用，可为 {@code null}
 * @param disabled 是否禁用；{@code WINDOW} 类型通常为 {@code false}
 * @param lastTriggeredAt 最近一次触发的 UTC 毫秒时间戳；尚未触发时为 {@code null}
 * @param windowExpireAt 窗口过期的 UTC 毫秒时间戳；仅 {@code WINDOW} 类型适用，可为 {@code null}
 * @param statePayload 触发配置快照或已满足上游状态集合；防御性复制为不可变映射
 * @param updatedAt 最后更新的 UTC 毫秒时间戳
 */
public record TriggerRecord(
    String tenantId,
    String flowId,
    String triggerId,
    TriggerRecordType recordType,
    String windowKey,
    String temporalScheduleId,
    boolean disabled,
    Long lastTriggeredAt,
    Long windowExpireAt,
    Map<String, Object> statePayload,
    long updatedAt
) {
    /** {@link TriggerRecordType#CONFIG} 记录在 {@code triggers.window_key} 中使用的固定占位值。 */
    public static final String CONFIG_WINDOW_KEY = "_";

    /**
     * 紧凑构造方法，校验必填标识、归一化 {@code windowKey} 并防御性复制状态载荷映射。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param triggerId 触发器标识；不能为 {@code null} 或空白
     * @param recordType 记录类型；不能为 {@code null}
     * @param windowKey 窗口键；{@code CONFIG} 类型为 null 或空白时自动归一化为 {@value #CONFIG_WINDOW_KEY}，{@code WINDOW} 类型不能为空白
     * @param temporalScheduleId Temporal 调度标识；允许为 {@code null}
     * @param disabled 禁用标志
     * @param lastTriggeredAt 最近触发时间 UTC 毫秒值；允许为 {@code null}
     * @param windowExpireAt 窗口过期时间 UTC 毫秒值；允许为 {@code null}
     * @param statePayload 载荷映射；允许为 {@code null}，将被复制为不可变映射
     * @param updatedAt 更新时间 UTC 毫秒值
     * @throws IllegalArgumentException 当必填标识为空白时抛出
     * @throws NullPointerException 当 {@code recordType} 为 {@code null} 时抛出
     */
    public TriggerRecord {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (flowId == null || flowId.isBlank()) {
            throw new IllegalArgumentException("flowId must not be blank");
        }
        if (triggerId == null || triggerId.isBlank()) {
            throw new IllegalArgumentException("triggerId must not be blank");
        }
        Objects.requireNonNull(recordType, "recordType must not be null");
        if (recordType == TriggerRecordType.CONFIG) {
            windowKey = (windowKey == null || windowKey.isBlank()) ? CONFIG_WINDOW_KEY : windowKey;
        } else if (windowKey == null || windowKey.isBlank()) {
            throw new IllegalArgumentException("windowKey must not be blank for WINDOW record");
        }
        statePayload = copyNullableValueMap(statePayload);
    }

    /**
     * 创建触发器持久化记录实例。外部调用方必须通过本工厂方法或语义工厂构造，不得直接调用构造方法。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param triggerId 触发器标识；不能为 {@code null} 或空白
     * @param recordType 记录类型；不能为 {@code null}
     * @param windowKey 窗口键；{@code CONFIG} 类型可传 {@code null} 或 {@value #CONFIG_WINDOW_KEY}
     * @param temporalScheduleId Temporal 调度标识；允许为 {@code null}
     * @param disabled 禁用标志
     * @param lastTriggeredAt 最近触发 UTC 毫秒时间戳；允许为 {@code null}
     * @param windowExpireAt 窗口过期 UTC 毫秒时间戳；允许为 {@code null}
     * @param statePayload 状态载荷映射；允许为 {@code null}
     * @param updatedAt 更新 UTC 毫秒时间戳
     * @return 不可变的 {@link TriggerRecord} 实例
     */
    public static TriggerRecord from(
        String tenantId,
        String flowId,
        String triggerId,
        TriggerRecordType recordType,
        String windowKey,
        String temporalScheduleId,
        boolean disabled,
        Long lastTriggeredAt,
        Long windowExpireAt,
        Map<String, Object> statePayload,
        long updatedAt
    ) {
        return new TriggerRecord(
            tenantId,
            flowId,
            triggerId,
            recordType,
            windowKey,
            temporalScheduleId,
            disabled,
            lastTriggeredAt,
            windowExpireAt,
            statePayload,
            updatedAt
        );
    }

    /**
     * 创建触发器配置同步记录（{@link TriggerRecordType#CONFIG}）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param triggerId 触发器标识；不能为 {@code null} 或空白
     * @param temporalScheduleId Temporal 调度标识；允许为 {@code null}
     * @param disabled 是否禁用
     * @param lastTriggeredAt 最近触发 UTC 毫秒时间戳；允许为 {@code null}
     * @param configPayload 触发配置快照映射；允许为 {@code null}
     * @param updatedAt 更新 UTC 毫秒时间戳
     * @return 不可变的配置型 {@link TriggerRecord} 实例
     */
    public static TriggerRecord config(
        String tenantId,
        String flowId,
        String triggerId,
        String temporalScheduleId,
        boolean disabled,
        Long lastTriggeredAt,
        Map<String, Object> configPayload,
        long updatedAt
    ) {
        return from(
            tenantId,
            flowId,
            triggerId,
            TriggerRecordType.CONFIG,
            CONFIG_WINDOW_KEY,
            temporalScheduleId,
            disabled,
            lastTriggeredAt,
            null,
            configPayload,
            updatedAt
        );
    }

    /**
     * 创建多上游条件汇聚窗口记录（{@link TriggerRecordType#WINDOW}）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param triggerId 触发器标识；不能为 {@code null} 或空白
     * @param windowKey 窗口分片标识；不能为 {@code null} 或空白
     * @param windowExpireAt 窗口过期 UTC 毫秒时间戳；允许为 {@code null}
     * @param windowStatePayload 已满足上游状态映射；允许为 {@code null}
     * @param updatedAt 更新 UTC 毫秒时间戳
     * @return 不可变的窗口型 {@link TriggerRecord} 实例
     */
    public static TriggerRecord window(
        String tenantId,
        String flowId,
        String triggerId,
        String windowKey,
        Long windowExpireAt,
        Map<String, Object> windowStatePayload,
        long updatedAt
    ) {
        return from(
            tenantId,
            flowId,
            triggerId,
            TriggerRecordType.WINDOW,
            windowKey,
            null,
            false,
            null,
            windowExpireAt,
            windowStatePayload,
            updatedAt
        );
    }

    /**
     * 返回对应 {@code triggers.key} 列的复合主键。
     *
     * @return 格式为 {@code tenantId_flowId_triggerId_recordType_windowKey} 的主键字符串
     */
    public String primaryKey() {
        return buildKey(tenantId, flowId, triggerId, recordType, windowKey);
    }

    /**
     * 按统一格式拼接 {@code triggers.key} 复合主键。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param triggerId 触发器标识
     * @param recordType 记录类型
     * @param windowKey 窗口键
     * @return 拼接后的主键字符串
     */
    public static String buildKey(
        String tenantId,
        String flowId,
        String triggerId,
        TriggerRecordType recordType,
        String windowKey
    ) {
        String normalizedWindowKey = recordType == TriggerRecordType.CONFIG
            && (windowKey == null || windowKey.isBlank())
            ? CONFIG_WINDOW_KEY
            : windowKey;
        return tenantId + "_" + flowId + "_" + triggerId + "_" + recordType.name() + "_" + normalizedWindowKey;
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
