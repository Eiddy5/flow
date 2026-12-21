package org.flow.core.runners;

import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.Level;

import org.flow.core.models.executions.LogEntry;

import jakarta.inject.Singleton;

/**
 * 将运行日志写入宿主 slf4j 的 {@link LogEntryEmitter} 实现。
 * <p>
 * 日志器名称与 {@link RunContextLogger} 一致，为 {@code flow.<tenantId>.<flowId>[.<taskId|triggerId>]}；
 * 写入期间把 {@link LogEntry#toMap()} 放入 MDC，输出后恢复调用线程原有的 MDC。
 */
@Singleton
public class Slf4jLogEntryEmitter implements LogEntryEmitter {

    /**
     * 按日志级别将单条运行日志写入 slf4j；级别为空时按 INFO 输出。
     *
     * @param entry 待输出的日志；不能为 {@code null}
     */
    @Override
    public void emits(LogEntry entry) {
        Logger logger = LoggerFactory.getLogger(loggerName(entry));
        Level level = entry.getLevel() == null ? Level.INFO : entry.getLevel();
        if (!logger.isEnabledForLevel(level)) {
            return;
        }

        Map<String, String> previous = MDC.getCopyOfContextMap();
        try {
            entry.toMap().forEach((key, value) -> {
                if (value != null) {
                    MDC.put(key, value);
                }
            });
            logger.atLevel(level).log(entry.getMessage());
        } finally {
            if (previous == null) {
                MDC.clear();
            } else {
                MDC.setContextMap(previous);
            }
        }
    }

    /**
     * 按列表顺序逐条输出运行日志。
     *
     * @param entries 待输出的日志列表；不能为 {@code null}，方法不修改该列表
     */
    @Override
    public void emits(List<LogEntry> entries) {
        entries.forEach(this::emits);
    }

    /**
     * 根据日志上下文计算日志器名称。
     *
     * @param entry 日志上下文；不能为 {@code null}
     * @return {@code flow.<tenantId>.<flowId>}，存在任务或触发器标识时追加该标识
     */
    static String loggerName(LogEntry entry) {
        String base = "flow." + entry.getTenantId() + "." + entry.getFlowId();
        if (entry.getTaskId() != null) {
            return base + "." + entry.getTaskId();
        }
        if (entry.getTriggerId() != null) {
            return base + "." + entry.getTriggerId();
        }
        return base;
    }
}
