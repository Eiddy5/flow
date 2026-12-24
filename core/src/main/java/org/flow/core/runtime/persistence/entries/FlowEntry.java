package org.flow.core.runtime.persistence.entries;

import java.util.Objects;

import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.runtime.persistence.codec.FlowPayloadCodec;
import org.flow.gen.flow.pojos.FlowsObject;

/**
 * {@code flows} 表的持久化映射 Entry，继承 jOOQ 生成对象 {@link FlowsObject}，仅承担领域对象与表行的双向转换。
 */
public class FlowEntry extends FlowsObject {
    private static final long serialVersionUID = 1L;

    /**
     * 供 jOOQ {@code fetchOneInto} 与 {@code fetchInto} 反射实例化使用的无参构造方法。
     */
    public FlowEntry() {
        super();
    }

    /**
     * 从领域流程定义与更新时间戳构造持久化 {@link FlowEntry}。
     *
     * @param flow 流程定义领域对象；不能为 {@code null}，且 {@code tenantId}、{@code id}、{@code revision} 不能为空
     * @param updatedAt 更新时间 UTC 毫秒值
     * @return 填充完毕的 {@link FlowEntry} 实例
     * @throws NullPointerException 当 {@code flow} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当必填标识缺失或版本号非法时抛出
     */
    public static FlowEntry from(FlowWithSource flow, long updatedAt) {
        Objects.requireNonNull(flow, "flow must not be null");
        if (flow.getTenantId() == null || flow.getTenantId().isBlank()) {
            throw new IllegalArgumentException("flow.tenantId must not be blank");
        }
        if (flow.getId() == null || flow.getId().isBlank()) {
            throw new IllegalArgumentException("flow.id must not be blank");
        }
        if (flow.getRevision() == null || flow.getRevision() < 1) {
            throw new IllegalArgumentException("flow.revision must be >= 1");
        }
        FlowEntry entry = new FlowEntry();
        entry.key = flow.getTenantId() + "_" + flow.getId() + "_" + flow.getRevision();
        entry.tenantId = flow.getTenantId();
        entry.id = flow.getId();
        entry.revision = flow.getRevision();
        entry.value = FlowPayloadCodec.encode(flow);
        entry.sourceCode = flow.sourceOrGenerateIfNull();
        entry.draft = flow.isDraft();
        entry.disabled = flow.isDisabled();
        entry.deleted = flow.isDeleted();
        entry.updatedAt = updatedAt;
        return entry;
    }

    /**
     * 将当前持久化 {@link FlowEntry} 还原为领域对象 {@link FlowWithSource}。
     *
     * @return 还原后的 {@link FlowWithSource} 领域对象
     */
    public FlowWithSource to() {
        return FlowPayloadCodec.decode(
            this.value,
            this.sourceCode,
            this.tenantId,
            this.id,
            this.revision == null ? 1 : this.revision,
            Boolean.TRUE.equals(this.draft),
            Boolean.TRUE.equals(this.disabled),
            Boolean.TRUE.equals(this.deleted),
            this.updatedAt
        );
    }
}
