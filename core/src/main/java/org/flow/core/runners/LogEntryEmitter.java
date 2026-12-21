package org.flow.core.runners;

import java.util.List;

import org.flow.core.models.executions.LogEntry;

/**
 * 运行日志的输出端口：接收已组装好执行上下文的 {@link LogEntry}，并写入宿主日志系统。
 */
public interface LogEntryEmitter {

    /**
     * 同步输出单条运行日志。
     *
     * @param entry 待输出的日志；不能为 {@code null}
     */
    void emits(LogEntry entry);

    /**
     * 按顺序同步输出多条运行日志。
     *
     * @param entries 待输出的日志列表；不能为 {@code null}，方法不修改该列表
     */
    void emits(List<LogEntry> entries);
}
