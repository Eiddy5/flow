package org.flow.scheduler.internals;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import org.flow.scheduler.TriggerSchedulingLoopCircuitConfiguration;
import org.flow.scheduler.internals.SchedulingLoopCircuitBreaker.CircuitState;
import org.flow.scheduler.internals.SchedulingLoopCircuitBreaker.FailureDecision;
import org.flow.scheduler.internals.SchedulingLoopCircuitBreaker.LogAction;
import org.flow.scheduler.internals.SchedulingLoopCircuitBreaker.RecoverySummary;

import io.micronaut.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchedulingLoopCircuitBreakerTest {

    /**
     * 验证默认配置在连续失败时按指数退避增长，达到熔断阈值后切换至打开态并降频至熔断探测间隔。
     */
    @Test
    void shouldApplyExponentialBackoffAndOpenCircuitAtThreshold() {
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.defaults();
        SchedulingLoopCircuitBreaker breaker = new SchedulingLoopCircuitBreaker(config);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        RuntimeException error = new IllegalStateException("db down");

        FailureDecision d1 = breaker.recordFailure(start, error);
        FailureDecision d2 = breaker.recordFailure(start.plusSeconds(1), error);
        FailureDecision d3 = breaker.recordFailure(start.plusSeconds(3), error);
        FailureDecision d4 = breaker.recordFailure(start.plusSeconds(7), error);
        FailureDecision d5 = breaker.recordFailure(start.plusSeconds(15), error);
        FailureDecision d6 = breaker.recordFailure(start.plusSeconds(75), error);

        assertThat(d1.state()).isEqualTo(CircuitState.BACKING_OFF);
        assertThat(d1.delayMillis()).isEqualTo(1_000L);
        assertThat(d1.logAction()).isEqualTo(LogAction.LOG_ERROR);
        assertThat(d1.suppressedErrors()).isEqualTo(0L);

        assertThat(d2.state()).isEqualTo(CircuitState.BACKING_OFF);
        assertThat(d2.delayMillis()).isEqualTo(2_000L);
        assertThat(d2.logAction()).isEqualTo(LogAction.SUPPRESS);
        assertThat(d2.suppressedErrors()).isEqualTo(1L);

        assertThat(d3.state()).isEqualTo(CircuitState.BACKING_OFF);
        assertThat(d3.delayMillis()).isEqualTo(4_000L);
        assertThat(d3.logAction()).isEqualTo(LogAction.SUPPRESS);
        assertThat(d3.suppressedErrors()).isEqualTo(2L);

        assertThat(d4.state()).isEqualTo(CircuitState.BACKING_OFF);
        assertThat(d4.delayMillis()).isEqualTo(8_000L);
        assertThat(d4.logAction()).isEqualTo(LogAction.SUPPRESS);
        assertThat(d4.suppressedErrors()).isEqualTo(3L);

        assertThat(d5.state()).isEqualTo(CircuitState.OPEN);
        assertThat(d5.isCircuitOpen()).isTrue();
        assertThat(d5.delayMillis()).isEqualTo(60_000L);
        assertThat(d5.logAction()).isEqualTo(LogAction.LOG_CIRCUIT_OPENED);
        assertThat(d5.suppressedErrors()).isEqualTo(3L);

        assertThat(d6.state()).isEqualTo(CircuitState.OPEN);
        assertThat(d6.delayMillis()).isEqualTo(60_000L);
        assertThat(d6.logAction()).isEqualTo(LogAction.LOG_ERROR);
        assertThat(d6.suppressedErrors()).isEqualTo(0L);
        assertThat(breaker.isOpen()).isTrue();
        assertThat(breaker.consecutiveFailures()).isEqualTo(6L);
    }

    /**
     * 验证指数退避在达到熔断阈值前不会超过配置的上限时长。
     */
    @Test
    void shouldCapExponentialBackoffAtMaxBackoff() {
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofSeconds(1),
            Duration.ofSeconds(5),
            2.0D,
            10,
            Duration.ofSeconds(60),
            Duration.ofSeconds(60)
        );
        SchedulingLoopCircuitBreaker breaker = new SchedulingLoopCircuitBreaker(config);
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        RuntimeException error = new RuntimeException("timeout");

        assertThat(breaker.recordFailure(now, error).delayMillis()).isEqualTo(1_000L);
        assertThat(breaker.recordFailure(now.plusSeconds(1), error).delayMillis()).isEqualTo(2_000L);
        assertThat(breaker.recordFailure(now.plusSeconds(3), error).delayMillis()).isEqualTo(4_000L);
        assertThat(breaker.recordFailure(now.plusSeconds(7), error).delayMillis()).isEqualTo(5_000L);
        assertThat(breaker.recordFailure(now.plusSeconds(12), error).delayMillis()).isEqualTo(5_000L);
    }

    /**
     * 验证日志降频在同类异常期间抑制刷屏、在异常类型变化或满降频间隔时放行并汇总抑制计数。
     */
    @Test
    void shouldThrottleRepeatedLogsAndEmitWhenErrorTypeChangesOrIntervalElapses() {
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofSeconds(1),
            Duration.ofSeconds(30),
            2.0D,
            10,
            Duration.ofSeconds(60),
            Duration.ofSeconds(10)
        );
        SchedulingLoopCircuitBreaker breaker = new SchedulingLoopCircuitBreaker(config);
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");

        FailureDecision first = breaker.recordFailure(t0, new IllegalStateException("first"));
        FailureDecision suppressed = breaker.recordFailure(t0.plusSeconds(2), new IllegalStateException("second"));
        FailureDecision typeChanged = breaker.recordFailure(t0.plusSeconds(4), new IllegalArgumentException("different"));
        FailureDecision suppressedAgain = breaker.recordFailure(t0.plusSeconds(6), new IllegalArgumentException("same-again"));
        FailureDecision intervalElapsed = breaker.recordFailure(t0.plusSeconds(14), new IllegalArgumentException("periodic"));

        assertThat(first.logAction()).isEqualTo(LogAction.LOG_ERROR);
        assertThat(suppressed.logAction()).isEqualTo(LogAction.SUPPRESS);
        assertThat(typeChanged.logAction()).isEqualTo(LogAction.LOG_ERROR);
        assertThat(typeChanged.suppressedErrors()).isEqualTo(1L);
        assertThat(suppressedAgain.logAction()).isEqualTo(LogAction.SUPPRESS);
        assertThat(intervalElapsed.logAction()).isEqualTo(LogAction.LOG_ERROR);
        assertThat(intervalElapsed.suppressedErrors()).isEqualTo(1L);
    }

    /**
     * 验证日志降频间隔配置为 0 时每次异常都输出全量错误日志，不进行抑制。
     */
    @Test
    void shouldEmitEveryErrorLogWhenErrorLogIntervalIsZero() {
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofSeconds(1),
            Duration.ofSeconds(10),
            2.0D,
            5,
            Duration.ofSeconds(30),
            Duration.ZERO
        );
        SchedulingLoopCircuitBreaker breaker = new SchedulingLoopCircuitBreaker(config);
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");

        assertThat(breaker.recordFailure(t0, new RuntimeException("e1")).logAction()).isEqualTo(LogAction.LOG_ERROR);
        assertThat(breaker.recordFailure(t0.plusMillis(100), new RuntimeException("e2")).logAction()).isEqualTo(LogAction.LOG_ERROR);
    }

    /**
     * 验证故障恢复时返回完整统计摘要并复位状态机，正常态成功记录不产生恢复摘要。
     */
    @Test
    void shouldReturnRecoverySummaryAndResetStateWhenRecovered() {
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofSeconds(1),
            Duration.ofSeconds(10),
            2.0D,
            3,
            Duration.ofSeconds(30),
            Duration.ofSeconds(60)
        );
        SchedulingLoopCircuitBreaker breaker = new SchedulingLoopCircuitBreaker(config);
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");

        assertThat(breaker.recordSuccess(t0)).isEmpty();

        breaker.recordFailure(t0, new IllegalStateException("err1"));
        breaker.recordFailure(t0.plusSeconds(1), new IllegalStateException("err2"));
        breaker.recordFailure(t0.plusSeconds(3), new IllegalStateException("err3"));
        assertThat(breaker.isOpen()).isTrue();

        Optional<RecoverySummary> recovery = breaker.recordSuccess(t0.plusSeconds(33));

        assertThat(recovery).isPresent();
        assertThat(recovery.get().previousState()).isEqualTo(CircuitState.OPEN);
        assertThat(recovery.get().totalFailures()).isEqualTo(3L);
        assertThat(recovery.get().suppressedErrors()).isEqualTo(1L);
        assertThat(recovery.get().outageDurationMillis()).isEqualTo(33_000L);
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.consecutiveFailures()).isEqualTo(0L);
        assertThat(breaker.recordSuccess(t0.plusSeconds(34))).isEmpty();
    }

    /**
     * 验证显式调用重置方法后，失败计数与熔断状态回到初始闭合态。
     */
    @Test
    void shouldClearAllFailureStateWhenReset() {
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofMillis(100),
            Duration.ofSeconds(1),
            2.0D,
            1,
            Duration.ofSeconds(5),
            Duration.ofSeconds(60)
        );
        SchedulingLoopCircuitBreaker breaker = new SchedulingLoopCircuitBreaker(config);
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");

        breaker.recordFailure(t0, new RuntimeException("boom"));
        assertThat(breaker.isOpen()).isTrue();

        breaker.reset();

        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.consecutiveFailures()).isEqualTo(0L);
    }

    /**
     * 验证配置对象在参数越界或为空时拒绝构造并抛出明确异常。
     */
    @Test
    void shouldRejectInvalidCircuitConfiguration() {
        assertThatThrownBy(() -> TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ZERO, Duration.ofSeconds(10), 2.0D, 5, Duration.ofSeconds(60), Duration.ofSeconds(60)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofSeconds(10), Duration.ofSeconds(5), 2.0D, 5, Duration.ofSeconds(60), Duration.ofSeconds(60)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofSeconds(1), Duration.ofSeconds(10), 0.5D, 5, Duration.ofSeconds(60), Duration.ofSeconds(60)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofSeconds(1), Duration.ofSeconds(10), Double.NaN, 5, Duration.ofSeconds(60), Duration.ofSeconds(60)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofSeconds(1), Duration.ofSeconds(10), 2.0D, 0, Duration.ofSeconds(60), Duration.ofSeconds(60)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofSeconds(1), Duration.ofSeconds(10), 2.0D, 5, Duration.ZERO, Duration.ofSeconds(60)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofSeconds(1), Duration.ofSeconds(10), 2.0D, 5, Duration.ofSeconds(60), Duration.ofSeconds(-1)
        )).isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * 验证 Micronaut 容器在零配置下自动绑定默认值，并支持通过 {@code flow.scheduler.loop.circuit.*} 覆盖配置项。
     */
    @Test
    void shouldBindDefaultAndCustomCircuitConfigurationInMicronautContext() {
        try (ApplicationContext defaultContext = ApplicationContext.builder().deduceEnvironment(false).start()) {
            TriggerSchedulingLoopCircuitConfiguration bound = defaultContext.getBean(TriggerSchedulingLoopCircuitConfiguration.class);
            assertThat(bound).isEqualTo(TriggerSchedulingLoopCircuitConfiguration.defaults());
        }

        Map<String, Object> overrides = Map.of(
            "flow.scheduler.loop.circuit.initial-backoff", "PT2S",
            "flow.scheduler.loop.circuit.max-backoff", "PT20S",
            "flow.scheduler.loop.circuit.backoff-multiplier", "1.5",
            "flow.scheduler.loop.circuit.failure-threshold", "3",
            "flow.scheduler.loop.circuit.open-interval", "PT45S",
            "flow.scheduler.loop.circuit.error-log-interval", "PT30S"
        );
        try (ApplicationContext customContext = ApplicationContext.builder()
            .deduceEnvironment(false)
            .properties(overrides)
            .start()) {
            TriggerSchedulingLoopCircuitConfiguration bound = customContext.getBean(TriggerSchedulingLoopCircuitConfiguration.class);
            assertThat(bound.initialBackoff()).isEqualTo(Duration.ofSeconds(2));
            assertThat(bound.maxBackoff()).isEqualTo(Duration.ofSeconds(20));
            assertThat(bound.backoffMultiplier()).isEqualTo(1.5D);
            assertThat(bound.failureThreshold()).isEqualTo(3);
            assertThat(bound.openInterval()).isEqualTo(Duration.ofSeconds(45));
            assertThat(bound.errorLogInterval()).isEqualTo(Duration.ofSeconds(30));
        }
    }
}
