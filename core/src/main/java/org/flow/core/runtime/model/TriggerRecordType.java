package org.flow.core.runtime.model;

/**
 * 触发器持久化记录类型，映射 {@code triggers.record_type} 多态合表列。
 */
public enum TriggerRecordType {
    /** 触发器配置同步记录（Cron、指定日期、单/多上游、Webhook 配置快照）。 */
    CONFIG,
    /** 多上游条件汇聚窗口记录。 */
    WINDOW;

    /**
     * 将持久化字符串解析为触发器记录类型。
     *
     * @param value 数据库列或协议中的类型字符串；不能为 {@code null} 或空白
     * @return 对应的 {@link TriggerRecordType} 枚举值
     * @throws IllegalArgumentException 当 {@code value} 为空、空白或无法匹配任何枚举常量时抛出
     */
    public static TriggerRecordType fromValue(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("recordType must not be blank");
        }
        return TriggerRecordType.valueOf(value.trim().toUpperCase());
    }
}
