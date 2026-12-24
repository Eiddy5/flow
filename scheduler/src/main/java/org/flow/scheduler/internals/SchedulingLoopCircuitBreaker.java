package org.flow.scheduler.internals;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

import org.flow.scheduler.TriggerSchedulingLoopCircuitConfiguration;

/**
 * 单调度循环独享的异常退避与熔断降频状态机。
 * <p>
 * 负责统计连续异常次数、在指数退避态与熔断降频态之间切换、计算本次等待时长，并输出异常日志降频决策。
 * 本类不保证跨线程并发安全，仅由所属 {@code TriggerSchedulingLoop} 的单一运行线程访问。
 */
public class SchedulingLoopCircuitBreaker {

    private TriggerSchedulingLoopCircuitConfiguration configuration;
    private CircuitState state;
    private long consecutiveFailures;
    private long suppressedErrorsSinceLastLog;
    private long totalSuppressedErrors;
    private Instant firstFailureAt;
    private Instant lastErrorLogAt;
    private Class<? extends Throwable> lastErrorType;

    /**
     * 使用指定配置初始化处于正常闭合态的调度循环熔断状态机。
     *
     * @param configuration 退避与熔断配置；不能为 {@code null}
     * @throws NullPointerException 当 {@code configuration} 为 {@code null} 时抛出
     */
    public SchedulingLoopCircuitBreaker(TriggerSchedulingLoopCircuitConfiguration configuration) {
        this.configuration = Objects.requireNonNull(configuration, "configuration must not be null");
        reset();
    }

    /**
     * 记录一次调度循环异常并推进状态机，返回本轮退避时长与日志输出决策。
     *
     * @param now 本次异常发生的时间点；不能为 {@code null}
     * @param error 本次捕获到的异常实例；允许为 {@code null}，为 {@code null} 时异常类型按 {@code null} 处理
     * @return 包含当前状态、连续失败次数、建议等待毫秒数及日志动作的不可变决策对象
     * @throws NullPointerException 当 {@code now} 为 {@code null} 时抛出
     */
    public FailureDecision recordFailure(Instant now, Throwable error) {
        Objects.requireNonNull(now, "now must not be null");

        CircuitState previousState = state;
        consecutiveFailures++;
        if (firstFailureAt == null) {
            firstFailureAt = now;
        }

        Class<? extends Throwable> errorType = error == null ? null : error.getClass();
        boolean openReached = consecutiveFailures >= configuration.failureThreshold();
        state = openReached ? CircuitState.OPEN : CircuitState.BACKING_OFF;
        long delayMillis = computeDelayMillis(openReached);

        boolean justOpened = previousState != CircuitState.OPEN && state == CircuitState.OPEN;
        if (justOpened) {
            long suppressed = suppressedErrorsSinceLastLog;
            suppressedErrorsSinceLastLog = 0L;
            lastErrorLogAt = now;
            lastErrorType = errorType;
            return FailureDecision.from(state, consecutiveFailures, delayMillis, LogAction.LOG_CIRCUIT_OPENED, suppressed);
        }

        if (shouldEmitFullErrorLog(now, errorType)) {
            long suppressed = suppressedErrorsSinceLastLog;
            suppressedErrorsSinceLastLog = 0L;
            lastErrorLogAt = now;
            lastErrorType = errorType;
            return FailureDecision.from(state, consecutiveFailures, delayMillis, LogAction.LOG_ERROR, suppressed);
        }

        suppressedErrorsSinceLastLog++;
        totalSuppressedErrors++;
        return FailureDecision.from(state, consecutiveFailures, delayMillis, LogAction.SUPPRESS, suppressedErrorsSinceLastLog);
    }

    /**
     * 记录一次成功的调度评估；若此前处于退避或熔断态，则复位状态并返回恢复摘要。
     *
     * @param now 调度成功完成的时间点；不能为 {@code null}
     * @return 若本次成功使循环从退避或熔断态恢复，则返回恢复摘要；若原本即处于正常态，则返回 {@link Optional#empty()}
     * @throws NullPointerException 当 {@code now} 为 {@code null} 时抛出
     */
    public Optional<RecoverySummary> recordSuccess(Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        if (consecutiveFailures == 0L) {
            return Optional.empty();
        }

        long outageDurationMillis = firstFailureAt == null
            ? 0L
            : Math.max(0L, Duration.between(firstFailureAt, now).toMillis());
        RecoverySummary summary = RecoverySummary.from(
            state,
            consecutiveFailures,
            totalSuppressedErrors,
            outageDurationMillis
        );
        reset();
        return Optional.of(summary);
    }

    /**
     * 将状态机重置为初始正常闭合态，清空失败计数、日志抑制计数与故障时间记录。
     */
    public void reset() {
        this.state = CircuitState.CLOSED;
        this.consecutiveFailures = 0L;
        this.suppressedErrorsSinceLastLog = 0L;
        this.totalSuppressedErrors = 0L;
        this.firstFailureAt = null;
        this.lastErrorLogAt = null;
        this.lastErrorType = null;
    }

    /**
     * 获取当前熔断状态。
     *
     * @return 当前状态枚举值，不会为 {@code null}
     */
    public CircuitState state() {
        return state;
    }

    /**
     * 判断当前是否处于熔断降频打开状态。
     *
     * @return 当且仅当当前状态为 {@link CircuitState#OPEN} 时返回 {@code true}
     */
    public boolean isOpen() {
        return state == CircuitState.OPEN;
    }

    /**
     * 获取当前连续失败次数。
     *
     * @return 连续失败次数，正常态下为 0
     */
    public long consecutiveFailures() {
        return consecutiveFailures;
    }

    /**
     * 根据当前是否处于熔断态以及连续失败次数计算本次退避等待毫秒数，并防止指数放大溢出。
     *
     * @param openReached 是否已达到熔断降频阈值；{@code true} 返回熔断冷却间隔，{@code false} 返回指数退避时长
     * @return 本次建议等待的毫秒数，恒大于 0
     */
    private long computeDelayMillis(boolean openReached) {
        if (openReached) {
            return Math.max(1L, configuration.openInterval().toMillis());
        }

        long initialMillis = Math.max(1L, configuration.initialBackoff().toMillis());
        long maxMillis = Math.max(initialMillis, configuration.maxBackoff().toMillis());
        double scaled = initialMillis * Math.pow(configuration.backoffMultiplier(), consecutiveFailures - 1L);
        if (Double.isNaN(scaled) || Double.isInfinite(scaled) || scaled >= maxMillis) {
            return maxMillis;
        }
        return Math.max(initialMillis, Math.round(scaled));
    }

    /**
     * 判断本次异常是否需要打印全量错误日志。
     *
     * @param now 当前时间点；不能为 {@code null}
     * @param errorType 本次异常的具体类型；可为 {@code null}
     * @return 首次异常、异常类型变化或距离上次全量日志已满降频间隔时返回 {@code true}，否则返回 {@code false}
     */
    private boolean shouldEmitFullErrorLog(Instant now, Class<? extends Throwable> errorType) {
        if (lastErrorLogAt == null) {
            return true;
        }
        if (!Objects.equals(lastErrorType, errorType)) {
            return true;
        }
        Duration interval = configuration.errorLogInterval();
        if (interval.isZero()) {
            return true;
        }
        return !now.isBefore(lastErrorLogAt.plus(interval));
    }

    /**
     * 调度循环熔断状态枚举。
     */
    public enum CircuitState {
        CLOSED,
        BACKING_OFF,
        OPEN
    }

    /**
     * 异常日志输出动作枚举。
     */
    public enum LogAction {
        LOG_ERROR,
        LOG_CIRCUIT_OPENED,
        SUPPRESS
    }

    /**
     * 单次异常记录后的状态机决策结果。
     *
     * @param state 推进后的状态
     * @param consecutiveFailures 当前累计连续失败次数
     * @param delayMillis 建议的本次退避等待毫秒数
     * @param logAction 本次异常的日志输出动作
     * @param suppressedErrors 自上次全量错误日志以来被抑制的重复异常次数
     */
    public record FailureDecision(
        CircuitState state,
        long consecutiveFailures,
        long delayMillis,
        LogAction logAction,
        long suppressedErrors) {

        /**
         * 构造不可变的异常决策结果。
         *
         * @param state 推进后的状态；不能为 {@code null}
         * @param consecutiveFailures 连续失败次数；必须大于等于 1
         * @param delayMillis 退避等待毫秒数；必须大于 0
         * @param logAction 日志动作；不能为 {@code null}
         * @param suppressedErrors 被抑制的异常次数；必须大于等于 0
         * @return 异常决策结果实例
         */
        public static FailureDecision from(
            CircuitState state,
            long consecutiveFailures,
            long delayMillis,
            LogAction logAction,
            long suppressedErrors) {
            return new FailureDecision(state, consecutiveFailures, delayMillis, logAction, suppressedErrors);
        }

        /**
         * 判断决策后的状态是否为熔断打开态。
         *
         * @return 状态为 {@link CircuitState#OPEN} 时返回 {@code true}，否则返回 {@code false}
         */
        public boolean isCircuitOpen() {
            return state == CircuitState.OPEN;
        }
    }

    /**
     * 调度循环从退避或熔断状态恢复后的统计摘要。
     *
     * @param previousState 恢复前的状态（{@link CircuitState#BACKING_OFF} 或 {@link CircuitState#OPEN}）
     * @param totalFailures 本轮故障窗口内累计失败总次数
     * @param suppressedErrors 本轮故障窗口内累计被抑制的重复日志次数
     * @param outageDurationMillis 从首次失败到恢复的持续毫秒数
     */
    public record RecoverySummary(
        CircuitState previousState,
        long totalFailures,
        long suppressedErrors,
        long outageDurationMillis) {

        /**
         * 构造不可变的故障恢复摘要。
         *
         * @param previousState 恢复前状态；不能为 {@code null}
         * @param totalFailures 故障期间累计失败次数；必须大于等于 1
         * @param suppressedErrors 故障期间被抑制日志次数；必须大于等于 0
         * @param outageDurationMillis 故障持续毫秒数；必须大于等于 0
         * @return 故障恢复摘要实例
         */
        public static RecoverySummary from(
            CircuitState previousState,
            long totalFailures,
            long suppressedErrors,
            long outageDurationMillis) {
            return new RecoverySummary(previousState, totalFailures, suppressedErrors, outageDurationMillis);
        }
    }
}
