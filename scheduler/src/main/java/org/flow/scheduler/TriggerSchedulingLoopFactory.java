package org.flow.scheduler;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.flow.core.metrics.MetricRegistry;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * Factory class for constructing new {@link TriggerSchedulingLoop instances}.
 */
@Singleton
public class TriggerSchedulingLoopFactory {

    // Services
    private final TriggerScheduler triggerScheduler;
    private final TriggerEventHandler triggerEventHandler;
    private final MetricRegistry metricRegistry;
    private TriggerSchedulingLoopCircuitConfiguration circuitConfiguration;
    private Map<Integer, AtomicInteger> circuitOpenStatesByLoopId = new ConcurrentHashMap<>();

    /**
     * 创建调度循环工厂，注入调度服务、事件处理器、指标注册表及异常退避与熔断配置。
     *
     * @param triggerScheduler 触发器调度执行服务；不能为 {@code null}
     * @param triggerEventHandler 触发器事件处理器；不能为 {@code null}
     * @param metricRegistry 指标注册表；不能为 {@code null}
     * @param circuitConfiguration 异常退避与熔断降频配置；为 {@code null} 时使用默认配置
     */
    @Inject
    public TriggerSchedulingLoopFactory(TriggerScheduler triggerScheduler,
        TriggerEventHandler triggerEventHandler,
        MetricRegistry metricRegistry,
        @Nullable TriggerSchedulingLoopCircuitConfiguration circuitConfiguration) {
        this.triggerScheduler = triggerScheduler;
        this.triggerEventHandler = triggerEventHandler;
        this.metricRegistry = metricRegistry;
        this.circuitConfiguration = circuitConfiguration == null
            ? TriggerSchedulingLoopCircuitConfiguration.defaults()
            : circuitConfiguration;
    }

    /**
     * 按给定的循环编号与时钟创建新的 {@link TriggerSchedulingLoop}，并按编号复用熔断 Gauge 状态容器，
     * 避免虚拟节点重均衡重建循环后指标仍指向已销毁实例。
     *
     * @param schedulingLoopId 调度循环编号
     * @param clock 调度循环使用的时钟；不能为 {@code null}
     * @return 新创建的 {@link TriggerSchedulingLoop} 实例
     */
    public TriggerSchedulingLoop create(int schedulingLoopId, Clock clock) {
        AtomicInteger circuitOpenState = circuitOpenStatesByLoopId.computeIfAbsent(
            schedulingLoopId,
            ignored -> new AtomicInteger(0)
        );
        return new TriggerSchedulingLoop(
            schedulingLoopId,
            triggerScheduler,
            triggerEventHandler,
            metricRegistry,
            clock,
            circuitConfiguration,
            circuitOpenState
        );
    }
}
