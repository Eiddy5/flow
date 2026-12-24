package org.flow.core.runtime.persistence.entries;

import java.util.Objects;

import org.flow.core.models.executions.Execution;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.Snapshot;
import org.flow.core.runtime.persistence.codec.ExecutionPayloadCodec;
import org.flow.core.runtime.persistence.codec.JsonMapCodec;
import org.flow.core.runtime.persistence.codec.PendingActionsCodec;
import org.flow.core.runtime.persistence.codec.RecentEventIdsCodec;
import org.flow.gen.flow.pojos.ExecutionsObject;

/**
 * {@code executions} 表的持久化映射 Entry，继承 jOOQ 生成对象 {@link ExecutionsObject}，
 * 并在不污染 {@code toMap()} 的前提下承接 PostgreSQL 隐藏列 {@code xmin::text} 映射。
 */
public class ExecutionEntry extends ExecutionsObject {
    private static final long serialVersionUID = 1L;

    /** PostgreSQL 行版本隐藏列 {@code xmin::text} 映射字段，不进入 {@code toMap()} 写集合。 */
    public String xmin;

    /**
     * 供 jOOQ {@code fetchOneInto} 与 {@code fetchInto} 反射实例化使用的无参构造方法。
     */
    public ExecutionEntry() {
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
     * 从运行期持久化信封 {@link ExecutionEnvelope} 构造 {@link ExecutionEntry}。
     *
     * @param envelope 执行实例持久化信封；不能为 {@code null}
     * @return 填充完毕的 {@link ExecutionEntry} 实例
     * @throws NullPointerException 当 {@code envelope} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当必填标识或状态缺失时抛出
     */
    public static ExecutionEntry from(ExecutionEnvelope envelope) {
        Objects.requireNonNull(envelope, "envelope must not be null");
        Execution execution = envelope.execution();
        if (execution.getTenantId() == null || execution.getTenantId().isBlank()) {
            throw new IllegalArgumentException("execution.tenantId must not be blank");
        }
        if (execution.getId() == null || execution.getId().isBlank()) {
            throw new IllegalArgumentException("execution.id must not be blank");
        }
        if (execution.getFlowId() == null || execution.getFlowId().isBlank()) {
            throw new IllegalArgumentException("execution.flowId must not be blank");
        }
        if (execution.getState() == null || execution.getState().getCurrent() == null) {
            throw new IllegalArgumentException("execution.state.current must not be null");
        }
        ExecutionEntry entry = new ExecutionEntry();
        entry.key = envelope.primaryKey();
        entry.tenantId = execution.getTenantId();
        entry.id = execution.getId();
        entry.flowId = execution.getFlowId();
        entry.flowRevision = execution.getFlowRevision() == null ? 1 : execution.getFlowRevision();
        entry.kind = envelope.kind().name();
        entry.stateCurrent = execution.getState().getCurrent().name();
        entry.parentExecutionId = envelope.parentExecutionId();
        entry.originalExecutionId = envelope.originalExecutionId();
        entry.parentTaskRunId = envelope.parentTaskRunId();
        entry.queuedSeq = envelope.queuedSeq();
        entry.awaitingCaller = envelope.awaitingCaller();
        entry.pendingActions = PendingActionsCodec.encode(envelope.pendingActions());
        entry.recentEventIds = RecentEventIdsCodec.encode(envelope.recentEventIds());
        entry.value = ExecutionPayloadCodec.encode(execution, envelope.loopRun());
        entry.outputs = JsonMapCodec.encodeNullable(envelope.outputs());
        entry.startDate = envelope.startDate();
        entry.endDate = envelope.endDate();
        entry.updatedAt = envelope.updatedAt();
        entry.deleted = execution.isDeleted();
        entry.xmin = envelope.snapshot() == null ? null : envelope.snapshot().xmin();
        return entry;
    }

    /**
     * 将当前持久化 {@link ExecutionEntry} 还原为包含并发快照凭据的 {@link ExecutionEnvelope}。
     *
     * @return 还原后的 {@link ExecutionEnvelope} 实例
     */
    public ExecutionEnvelope to() {
        ExecutionPayloadCodec.DecodedPayload payload = ExecutionPayloadCodec.decode(this.value);
        Snapshot resolvedSnapshot = (this.xmin == null || this.xmin.isBlank()) ? null : Snapshot.from(this.xmin);
        return ExecutionEnvelope.from(
            payload.execution(),
            ExecutionKind.fromValue(this.kind),
            this.parentExecutionId,
            this.originalExecutionId,
            this.parentTaskRunId,
            payload.loopRun(),
            this.queuedSeq,
            Boolean.TRUE.equals(this.awaitingCaller),
            JsonMapCodec.decodeNullable(this.outputs),
            this.startDate == null ? 0L : this.startDate,
            this.endDate,
            this.updatedAt == null ? 0L : this.updatedAt,
            resolvedSnapshot,
            PendingActionsCodec.decode(this.pendingActions),
            RecentEventIdsCodec.decode(this.recentEventIds)
        );
    }
}
