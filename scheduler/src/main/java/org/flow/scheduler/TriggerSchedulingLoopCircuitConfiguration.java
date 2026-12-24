package org.flow.scheduler;

import java.time.Duration;

import io.micronaut.context.annotation.ConfigurationProperties;
import io.micronaut.core.bind.annotation.Bindable;

/**
 * 调度循环异常退避与熔断降频配置。
 *
 * @param initialBackoff 首次异常后的初始退避时长，必须大于 0（默认 {@code PT1S}）
 * @param maxBackoff 指数退避阶段的单次等待上限，必须大于等于 {@code initialBackoff}（默认 {@code PT30S}）
 * @param backoffMultiplier 指数退避倍率，必须为大于等于 1.0 的有限数值（默认 {@code 2.0}）
 * @param failureThreshold 触发熔断降频的连续失败次数阈值，必须大于等于 1（默认 {@code 5}）
 * @param openInterval 熔断降频态下的探活冷却间隔，必须大于 0（默认 {@code PT60S}）
 * @param errorLogInterval 持续失败期间全量异常日志的降频输出间隔，不能为负数，0 表示不抑制（默认 {@code PT60S}）
 */
@ConfigurationProperties("flow.scheduler.loop.circuit")
public record TriggerSchedulingLoopCircuitConfiguration(
    @Bindable(defaultValue = "PT1S") Duration initialBackoff,
    @Bindable(defaultValue = "PT30S") Duration maxBackoff,
    @Bindable(defaultValue = "2.0") Double backoffMultiplier,
    @Bindable(defaultValue = "5") Integer failureThreshold,
    @Bindable(defaultValue = "PT60S") Duration openInterval,
    @Bindable(defaultValue = "PT60S") Duration errorLogInterval) {

    public static final Duration DEFAULT_INITIAL_BACKOFF = Duration.ofSeconds(1);
    public static final Duration DEFAULT_MAX_BACKOFF = Duration.ofSeconds(30);
    public static final double DEFAULT_BACKOFF_MULTIPLIER = 2.0D;
    public static final int DEFAULT_FAILURE_THRESHOLD = 5;
    public static final Duration DEFAULT_OPEN_INTERVAL = Duration.ofSeconds(60);
    public static final Duration DEFAULT_ERROR_LOG_INTERVAL = Duration.ofSeconds(60);

    /**
     * 校验调度循环异常退避与熔断降频配置边界；任一字段缺失或超出合法范围时拒绝构造。
     *
     * @param initialBackoff 首次异常后的初始退避时长，不能为 {@code null} 且必须大于 0
     * @param maxBackoff 指数退避上限时长，不能为 {@code null} 且必须大于等于 {@code initialBackoff}
     * @param backoffMultiplier 指数退避倍率，不能为 {@code null} 且必须为大于等于 1.0 的有限数
     * @param failureThreshold 进入熔断态所需的连续失败次数，不能为 {@code null} 且必须大于等于 1
     * @param openInterval 熔断降频探测间隔，不能为 {@code null} 且必须大于 0
     * @param errorLogInterval 异常日志降频间隔，不能为 {@code null} 且不能小于 0
     * @throws IllegalArgumentException 当任一配置项为空或违反范围约束时抛出
     */
    public TriggerSchedulingLoopCircuitConfiguration {
        if (initialBackoff == null || initialBackoff.isZero() || initialBackoff.isNegative()) {
            throw new IllegalArgumentException("initialBackoff must be positive");
        }
        if (maxBackoff == null || maxBackoff.compareTo(initialBackoff) < 0) {
            throw new IllegalArgumentException("maxBackoff must be greater than or equal to initialBackoff");
        }
        if (backoffMultiplier == null || Double.isNaN(backoffMultiplier) || Double.isInfinite(backoffMultiplier) || backoffMultiplier < 1.0D) {
            throw new IllegalArgumentException("backoffMultiplier must be a finite number >= 1.0");
        }
        if (failureThreshold == null || failureThreshold < 1) {
            throw new IllegalArgumentException("failureThreshold must be >= 1");
        }
        if (openInterval == null || openInterval.isZero() || openInterval.isNegative()) {
            throw new IllegalArgumentException("openInterval must be positive");
        }
        if (errorLogInterval == null || errorLogInterval.isNegative()) {
            throw new IllegalArgumentException("errorLogInterval must not be negative");
        }
    }

    /**
     * 根据显式参数创建调度循环异常退避与熔断降频配置实例。
     *
     * @param initialBackoff 首次异常后的初始退避时长，不能为 {@code null} 且必须大于 0
     * @param maxBackoff 指数退避上限时长，不能为 {@code null} 且必须大于等于 {@code initialBackoff}
     * @param backoffMultiplier 指数退避倍率，必须为大于等于 1.0 的有限数
     * @param failureThreshold 触发熔断降频的连续失败次数阈值，必须大于等于 1
     * @param openInterval 熔断降频探测间隔，不能为 {@code null} 且必须大于 0
     * @param errorLogInterval 异常日志降频间隔，不能为 {@code null} 且不能小于 0
     * @return 校验通过的配置对象
     * @throws IllegalArgumentException 当任一参数为空或超出合法范围时抛出
     */
    public static TriggerSchedulingLoopCircuitConfiguration from(
        Duration initialBackoff,
        Duration maxBackoff,
        double backoffMultiplier,
        int failureThreshold,
        Duration openInterval,
        Duration errorLogInterval) {
        return new TriggerSchedulingLoopCircuitConfiguration(
            initialBackoff,
            maxBackoff,
            backoffMultiplier,
            failureThreshold,
            openInterval,
            errorLogInterval
        );
    }

    /**
     * 创建采用默认阈值的调度循环异常退避与熔断降频配置实例。
     *
     * @return 默认配置对象（初始退避 1s、上限 30s、倍率 2.0、连续失败 5 次熔断、降频间隔 60s、日志间隔 60s）
     */
    public static TriggerSchedulingLoopCircuitConfiguration defaults() {
        return from(
            DEFAULT_INITIAL_BACKOFF,
            DEFAULT_MAX_BACKOFF,
            DEFAULT_BACKOFF_MULTIPLIER,
            DEFAULT_FAILURE_THRESHOLD,
            DEFAULT_OPEN_INTERVAL,
            DEFAULT_ERROR_LOG_INTERVAL
        );
    }
}
