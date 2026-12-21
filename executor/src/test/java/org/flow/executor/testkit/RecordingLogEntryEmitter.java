package org.flow.executor.testkit;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.flow.core.models.executions.LogEntry;
import org.flow.core.runners.LogEntryEmitter;

/**
 * In-memory {@link LogEntryEmitter} that records every emitted log entry for assertions.
 */
public class RecordingLogEntryEmitter implements LogEntryEmitter {
    private final List<LogEntry> emitted = new CopyOnWriteArrayList<>();

    /**
     * 记录单条运行日志。
     *
     * @param entry 待记录的日志；不能为 {@code null}
     */
    @Override
    public void emits(LogEntry entry) {
        emitted.add(entry);
    }

    /**
     * 按顺序记录多条运行日志。
     *
     * @param entries 待记录的日志列表；不能为 {@code null}，方法不修改该列表
     */
    @Override
    public void emits(List<LogEntry> entries) {
        emitted.addAll(entries);
    }

    /**
     * 返回按输出顺序记录的全部日志。
     *
     * @return 已记录日志的不可变副本；未输出时为空列表
     */
    public List<LogEntry> emitted() {
        return List.copyOf(emitted);
    }
}
