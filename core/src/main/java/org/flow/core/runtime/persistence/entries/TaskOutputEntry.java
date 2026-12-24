package org.flow.core.runtime.persistence.entries;

import java.util.Objects;

import org.flow.core.models.flows.State;
import org.flow.core.runtime.model.TaskOutputReceipt;
import org.flow.core.runtime.persistence.codec.JsonMapCodec;
import org.flow.gen.flow.pojos.TaskOutputsObject;

/**
 * {@code task_outputs} 表的持久化映射 Entry，继承 jOOQ 生成对象 {@link TaskOutputsObject}，
 * 仅承担 {@link TaskOutputReceipt} 与数据库行的双向转换。
 */
public class TaskOutputEntry extends TaskOutputsObject {
    private static final long serialVersionUID = 1L;

    /**
     * 供 jOOQ {@code fetchOneInto} 与 {@code fetchInto} 反射实例化使用的无参构造方法。
     */
    public TaskOutputEntry() {
        super();
    }

    /**
     * 从节点产出回执 {@link TaskOutputReceipt} 构造持久化 {@link TaskOutputEntry}。
     *
     * @param receipt 节点单次尝试产出回执；不能为 {@code null}
     * @return 填充完毕的 {@link TaskOutputEntry} 实例
     * @throws NullPointerException 当 {@code receipt} 为 {@code null} 时抛出
     */
    public static TaskOutputEntry from(TaskOutputReceipt receipt) {
        Objects.requireNonNull(receipt, "receipt must not be null");
        TaskOutputEntry entry = new TaskOutputEntry();
        entry.key = receipt.primaryKey();
        entry.tenantId = receipt.tenantId();
        entry.executionId = receipt.executionId();
        entry.taskId = receipt.taskId();
        entry.taskRunId = receipt.taskRunId();
        entry.attempt = receipt.attempt();
        entry.outcomeState = receipt.outcomeState().name();
        entry.value = receipt.values().isEmpty() ? null : JsonMapCodec.encodeNullable(receipt.values());
        entry.errorMessage = receipt.errorMessage();
        entry.createdAt = receipt.createdAt();
        return entry;
    }

    /**
     * 将当前持久化 {@link TaskOutputEntry} 还原为 {@link TaskOutputReceipt}。
     *
     * @return 还原后的 {@link TaskOutputReceipt} 实例
     */
    public TaskOutputReceipt to() {
        return TaskOutputReceipt.from(
            this.tenantId,
            this.executionId,
            this.taskId,
            this.taskRunId,
            this.attempt == null ? 1 : this.attempt,
            State.Type.valueOf(this.outcomeState),
            JsonMapCodec.decode(this.value),
            this.errorMessage,
            this.createdAt == null ? 0L : this.createdAt
        );
    }
}
