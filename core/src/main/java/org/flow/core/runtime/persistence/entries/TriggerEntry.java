package org.flow.core.runtime.persistence.entries;

import java.util.Objects;

import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.runtime.model.TriggerRecordType;
import org.flow.core.runtime.persistence.codec.JsonMapCodec;
import org.flow.gen.flow.pojos.TriggersObject;

/**
 * {@code triggers} 表的持久化映射 Entry，继承 jOOQ 生成对象 {@link TriggersObject}，
 * 并在不污染 {@code toMap()} 的前提下承接多上游窗口 CAS 所需的 PostgreSQL 隐藏列 {@code xmin::text}。
 */
public class TriggerEntry extends TriggersObject {
    private static final long serialVersionUID = 1L;

    /** PostgreSQL 行版本隐藏列 {@code xmin::text} 映射字段，不进入 {@code toMap()} 写集合。 */
    public String xmin;

    /**
     * 供 jOOQ {@code fetchOneInto} 与 {@code fetchInto} 反射实例化使用的无参构造方法。
     */
    public TriggerEntry() {
        super();
    }

    /**
     * 读取映射自 {@code xmin::text} 的并发版本文本。
     *
     * @return 行版本文本；未查询隐藏列时为 {@code null}
     */
    public String getXmin() {
        return xmin;
    }

    /**
     * 设置映射自 {@code xmin::text} 的并发版本文本（供 jOOQ 自动映射调用）。
     *
     * @param xmin 行版本文本；允许为 {@code null}
     */
    public void setXmin(String xmin) {
        this.xmin = xmin;
    }

    /**
     * 从领域触发器记录 {@link TriggerRecord} 构造持久化 {@link TriggerEntry}。
     *
     * @param record 触发器记录；不能为 {@code null}
     * @return 填充完毕的 {@link TriggerEntry} 实例
     * @throws NullPointerException 当 {@code record} 为 {@code null} 时抛出
     */
    public static TriggerEntry from(TriggerRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        TriggerEntry entry = new TriggerEntry();
        entry.key = record.primaryKey();
        entry.tenantId = record.tenantId();
        entry.flowId = record.flowId();
        entry.triggerId = record.triggerId();
        entry.recordType = record.recordType().name();
        entry.windowKey = record.windowKey();
        entry.temporalScheduleId = record.temporalScheduleId();
        entry.disabled = record.disabled();
        entry.lastTriggeredAt = record.lastTriggeredAt();
        entry.windowExpireAt = record.windowExpireAt();
        entry.value = JsonMapCodec.encodeNonNull(record.statePayload());
        entry.updatedAt = record.updatedAt();
        return entry;
    }

    /**
     * 将当前持久化 {@link TriggerEntry} 还原为领域记录 {@link TriggerRecord}。
     *
     * @return 还原后的 {@link TriggerRecord} 实例
     */
    public TriggerRecord to() {
        return TriggerRecord.from(
            this.tenantId,
            this.flowId,
            this.triggerId,
            TriggerRecordType.fromValue(this.recordType),
            this.windowKey,
            this.temporalScheduleId,
            Boolean.TRUE.equals(this.disabled),
            this.lastTriggeredAt,
            this.windowExpireAt,
            JsonMapCodec.decode(this.value),
            this.updatedAt == null ? 0L : this.updatedAt
        );
    }
}
