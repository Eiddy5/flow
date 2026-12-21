package org.flow.core.runners;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import org.flow.core.models.executions.LogEntry;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 {@link Slf4jLogEntryEmitter} 按执行上下文写入宿主 slf4j，并在输出后恢复调用线程的 MDC。
 */
class Slf4jLogEntryEmitterTest {
    private static final String TASK_LOGGER = "flow.tenant-1.flow-1.task-1";

    private Logger logger = (Logger) LoggerFactory.getLogger(TASK_LOGGER);
    private ListAppender<ILoggingEvent> appender = new ListAppender<>();

    /**
     * 卸载测试追加器并清理 MDC，避免影响其他测试。
     */
    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        MDC.clear();
    }

    /**
     * 验证日志写入任务级日志器，保留级别、消息和执行上下文 MDC，并恢复调用线程原有 MDC。
     */
    @Test
    void writesEntriesToTheTaskLoggerWithExecutionContext() {
        attach(Level.TRACE);
        MDC.put("caller", "kept");
        LogEntry entry = entry("task-1", org.slf4j.event.Level.WARN, "slow task");

        new Slf4jLogEntryEmitter().emits(List.of(entry));

        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.getFirst();
        assertThat(event.getLoggerName()).isEqualTo(TASK_LOGGER);
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getFormattedMessage()).isEqualTo("slow task");
        assertThat(event.getMDCPropertyMap())
            .containsEntry("tenantId", "tenant-1")
            .containsEntry("flowId", "flow-1")
            .containsEntry("executionId", "execution-1");
        assertThat(MDC.getCopyOfContextMap()).isEqualTo(Map.of("caller", "kept"));
    }

    /**
     * 验证低于日志器级别的日志不输出；未设置级别的日志按 INFO 输出。
     */
    @Test
    void respectsTheLoggerLevelAndDefaultsToInfo() {
        attach(Level.INFO);
        Slf4jLogEntryEmitter emitter = new Slf4jLogEntryEmitter();

        emitter.emits(entry("task-1", org.slf4j.event.Level.DEBUG, "hidden"));
        emitter.emits(entry("task-1", null, "shown"));

        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly("shown");
        assertThat(appender.list.getFirst().getLevel()).isEqualTo(Level.INFO);
    }

    /**
     * 验证日志器名称按任务、触发器或流程级别计算。
     */
    @Test
    void namesLoggersAfterTaskTriggerOrFlow() {
        assertThat(Slf4jLogEntryEmitter.loggerName(entry("task-1", null, "m"))).isEqualTo(TASK_LOGGER);
        assertThat(Slf4jLogEntryEmitter.loggerName(entry(null, null, "m").toBuilder().triggerId("schedule").build()))
            .isEqualTo("flow.tenant-1.flow-1.schedule");
        assertThat(Slf4jLogEntryEmitter.loggerName(entry(null, null, "m"))).isEqualTo("flow.tenant-1.flow-1");
    }

    /**
     * 在任务级日志器上挂载内存追加器。
     *
     * @param level 日志器级别；不能为 {@code null}
     */
    private void attach(Level level) {
        logger.setLevel(level);
        appender.start();
        logger.addAppender(appender);
    }

    /**
     * 构造测试用运行日志。
     *
     * @param taskId 任务标识；为 {@code null} 时表示流程级日志
     * @param level 日志级别；允许为 {@code null}
     * @param message 日志消息
     * @return 绑定固定租户、流程和执行标识的日志
     */
    private static LogEntry entry(String taskId, org.slf4j.event.Level level, String message) {
        return LogEntry.builder()
            .tenantId("tenant-1")
            .flowId("flow-1")
            .executionId("execution-1")
            .taskId(taskId)
            .level(level)
            .message(message)
            .build();
    }
}
