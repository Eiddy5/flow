package org.flow.runtime.pulsar;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.persistence.OutboundDispatchCoordinator;
import org.flow.core.runtime.persistence.TriggerRepository;
import org.flow.runtime.config.FlowRuntimeProperties;
import org.flow.runtime.temporal.FlowTemporalClientFactory;
import org.flow.runtime.temporal.FlowTemporalWorkerRegistrar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micronaut.context.event.ShutdownEvent;
import io.micronaut.context.event.StartupEvent;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.runtime.event.annotation.EventListener;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * Flow 运行期生命周期管理器：
 * <ul>
 *   <li>监听 {@link StartupEvent} 启动 4 个 Pulsar 强一致同步 ACK 消费者与 C2 空部分索引滞留恢复 + 过期多条件窗口清理低频调度
 *       （首次延迟缩短至 {@code staleThresholdMillis} 加速 Pod 重启恢复）；</li>
 *   <li>监听 {@link ShutdownEvent} 严格按安全顺序优雅停机：先停低频调度 → 排空并关闭 4 个 Pulsar 消费者 →
 *       停止 Flow 私有 Temporal {@code WorkerFactory} → 最后释放 Flow 自建 {@code WorkflowServiceStubs}
 *       （绝不提前切断排空期 Temporal 调用，绝不误关宿主连接）。</li>
 * </ul>
 */
@Singleton
public class FlowRuntimeLifecycleManager implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(FlowRuntimeLifecycleManager.class);

    private FlowRuntimeProperties properties;
    private FlowAdvancePulsarConsumer advanceConsumer;
    private FlowTaskPulsarConsumer taskConsumer;
    private FlowControlPulsarConsumer controlConsumer;
    private FlowCronSyncPulsarConsumer cronSyncConsumer;
    private OutboundDispatchCoordinator outboundDispatchCoordinator;
    private TriggerRepository triggerRepository;
    private FlowTemporalWorkerRegistrar temporalWorkerRegistrar;
    private FlowTemporalClientFactory temporalClientFactory;
    private FlowClock clock;

    private AtomicBoolean started = new AtomicBoolean(false);
    private volatile ScheduledExecutorService recoveryScheduler;

    /**
     * Micronaut 容器注入构造器（允许按宿主裁剪场景可选注入各消费者、恢复协调器与 Temporal 管理组件）。
     *
     * @param properties 运行期配置属性；不能为 {@code null}
     * @param advanceConsumer 可选实例推进消费者
     * @param taskConsumer 可选叶子任务消费者
     * @param controlConsumer 可选控制广播消费者
     * @param cronSyncConsumer 可选定时配置同步消费者
     * @param outboundDispatchCoordinator 可选外部动作同步投递与 C2 恢复协调器
     * @param triggerRepository 可选触发器仓储，用于低频清理过期的多上游窗口记录
     * @param temporalWorkerRegistrar 可选 Temporal 延迟队列工作器注册器
     * @param temporalClientFactory 可选 Temporal 兜底客户端工厂，用于排空后释放自建连接
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     */
    @Inject
    public FlowRuntimeLifecycleManager(
        FlowRuntimeProperties properties,
        @Nullable FlowAdvancePulsarConsumer advanceConsumer,
        @Nullable FlowTaskPulsarConsumer taskConsumer,
        @Nullable FlowControlPulsarConsumer controlConsumer,
        @Nullable FlowCronSyncPulsarConsumer cronSyncConsumer,
        @Nullable OutboundDispatchCoordinator outboundDispatchCoordinator,
        @Nullable TriggerRepository triggerRepository,
        @Nullable FlowTemporalWorkerRegistrar temporalWorkerRegistrar,
        @Nullable FlowTemporalClientFactory temporalClientFactory,
        FlowClock clock
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.advanceConsumer = advanceConsumer;
        this.taskConsumer = taskConsumer;
        this.controlConsumer = controlConsumer;
        this.cronSyncConsumer = cronSyncConsumer;
        this.outboundDispatchCoordinator = outboundDispatchCoordinator;
        this.triggerRepository = triggerRepository;
        this.temporalWorkerRegistrar = temporalWorkerRegistrar;
        this.temporalClientFactory = temporalClientFactory;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * 精简构造器，适用于仅管理 Pulsar 消费者与 C2 恢复调度的轻量测试场景。
     *
     * @param properties 运行期配置属性；不能为 {@code null}
     * @param advanceConsumer 可选实例推进消费者
     * @param taskConsumer 可选叶子任务消费者
     * @param controlConsumer 可选控制广播消费者
     * @param cronSyncConsumer 可选定时配置同步消费者
     * @param outboundDispatchCoordinator 可选外部动作恢复协调器
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     */
    public FlowRuntimeLifecycleManager(
        FlowRuntimeProperties properties,
        @Nullable FlowAdvancePulsarConsumer advanceConsumer,
        @Nullable FlowTaskPulsarConsumer taskConsumer,
        @Nullable FlowControlPulsarConsumer controlConsumer,
        @Nullable FlowCronSyncPulsarConsumer cronSyncConsumer,
        @Nullable OutboundDispatchCoordinator outboundDispatchCoordinator,
        FlowClock clock
    ) {
        this(
            properties,
            advanceConsumer,
            taskConsumer,
            controlConsumer,
            cronSyncConsumer,
            outboundDispatchCoordinator,
            null,
            null,
            null,
            clock
        );
    }

    /**
     * Micronaut 容器启动完成钩子：按配置启动 Pulsar 消费者与 C2 滞留恢复/过期窗口清理调度器。
     *
     * @param event 启动事件
     */
    @EventListener
    public void onStartup(StartupEvent event) {
        start();
    }

    /**
     * Micronaut 容器优雅停机钩子：按“低频调度 → Pulsar 消费者排空 → Temporal 私有 Worker → 自建连接”顺序停机。
     *
     * @param event 停机事件
     */
    @EventListener
    public void onShutdown(ShutdownEvent event) {
        stop();
    }

    /**
     * 启动所有已启用的 Pulsar 消费者与低频维护调度任务；重复调用幂等忽略。
     */
    public synchronized void start() {
        if (!properties.isConsumersEnabled()) {
            LOG.info("Flow runtime consumers disabled by configuration (flow.runtime.consumers-enabled=false)");
            return;
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        try {
            properties.validate();
            if (properties.isPulsarEnabled()) {
                startIfPresent(controlConsumer);
                startIfPresent(advanceConsumer);
                startIfPresent(taskConsumer);
                startIfPresent(cronSyncConsumer);
            }
            startMaintenanceScheduler();
        } catch (RuntimeException e) {
            started.set(false);
            stop();
            throw e;
        }
    }

    /**
     * 按确定性安全顺序优雅停机：
     * <ol>
     *   <li>停止低频 C2 恢复与过期窗口清理调度器；</li>
     *   <li>依次停止并排空 {@code task} → {@code advance} → {@code cronSync} → {@code control} 4 个 Pulsar 消费者；</li>
     *   <li>停止 Flow 私有 Temporal {@code WorkerFactory}；</li>
     *   <li>最后关闭本模块自建的 Temporal {@code WorkflowServiceStubs}（宿主连接保持不受影响）。</li>
     * </ol>
     */
    public synchronized void stop() {
        started.set(false);
        stopMaintenanceScheduler();
        stopIfPresent(taskConsumer);
        stopIfPresent(advanceConsumer);
        stopIfPresent(cronSyncConsumer);
        stopIfPresent(controlConsumer);
        if (temporalWorkerRegistrar != null) {
            try {
                temporalWorkerRegistrar.stop();
            } catch (RuntimeException e) {
                LOG.warn("Error stopping Flow Temporal worker registrar: {}", e.getMessage(), e);
            }
        }
        if (temporalClientFactory != null) {
            try {
                temporalClientFactory.shutdownOwnedResources();
            } catch (RuntimeException e) {
                LOG.warn("Error shutting down owned Temporal resources: {}", e.getMessage(), e);
            }
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void close() {
        stop();
    }

    /**
     * 返回当前生命周期管理器是否已处于启动态。
     *
     * @return 已启动返回 {@code true}
     */
    public boolean isStarted() {
        return started.get();
    }

    /**
     * 执行单次低频维护巡检：扫描并补发 C2 空部分索引滞留 {@code pending_actions}，
     * 同时清理已过期的多上游窗口记录；两者异常相互隔离且绝不中断周期调度。
     */
    void runPendingActionRecoveryOnce() {
        long nowMillis = clock.nowMillis();
        if (outboundDispatchCoordinator != null) {
            try {
                long staleBeforeMillis = nowMillis - properties.getPendingActionStaleThresholdMillis();
                int recovered = outboundDispatchCoordinator.recoverStalePendingActions(
                    staleBeforeMillis,
                    OutboundDispatchCoordinator.DEFAULT_RECOVERY_BATCH_SIZE
                );
                if (recovered > 0) {
                    LOG.info("Recovered {} stale pending outbound event(s) via empty partial index scan", recovered);
                }
            } catch (RuntimeException e) {
                LOG.warn("Pending action recovery scan failed: {}", e.getMessage(), e);
            }
        }
        if (triggerRepository != null) {
            try {
                int purged = triggerRepository.deleteExpiredWindows(nowMillis);
                if (purged > 0) {
                    LOG.info("Purged {} expired multi-condition trigger window(s)", purged);
                }
            } catch (RuntimeException e) {
                LOG.warn("Expired trigger window cleanup failed: {}", e.getMessage(), e);
            }
        }
    }

    /**
     * 启动单线程守护调度器：以 {@code staleThresholdMillis}（默认 10s）作为首次延迟加速重启恢复，
     * 随后以 {@code pendingActionRecoveryIntervalMillis}（默认 30s）周期执行 C2 滞留补发与过期窗口清理。
     */
    private void startMaintenanceScheduler() {
        if (outboundDispatchCoordinator == null && triggerRepository == null) {
            return;
        }
        long initialDelayMillis = Math.min(
            properties.getPendingActionStaleThresholdMillis(),
            properties.getPendingActionRecoveryIntervalMillis()
        );
        long intervalMillis = properties.getPendingActionRecoveryIntervalMillis();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "flow-pending-recovery");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(
            this::runPendingActionRecoveryOnce,
            initialDelayMillis,
            intervalMillis,
            TimeUnit.MILLISECONDS
        );
        this.recoveryScheduler = scheduler;
        LOG.info(
            "Started C2 pending_actions & expired window maintenance scheduler (initialDelay={}ms, interval={}ms, staleThreshold={}ms)",
            initialDelayMillis,
            intervalMillis,
            properties.getPendingActionStaleThresholdMillis()
        );
    }

    /**
     * 优雅停止低频维护调度器。
     */
    private void stopMaintenanceScheduler() {
        ScheduledExecutorService scheduler = this.recoveryScheduler;
        this.recoveryScheduler = null;
        if (scheduler == null) {
            return;
        }
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5L, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 启动非空的消费者实例。
     *
     * @param consumer 目标消费者；允许为 {@code null}
     */
    private static void startIfPresent(@Nullable FlowPulsarConsumerSupport<?> consumer) {
        if (consumer != null) {
            consumer.start();
        }
    }

    /**
     * 停止非空的消费者实例，隔离单个消费者的关闭异常以保证其余消费者全部释放。
     *
     * @param consumer 目标消费者；允许为 {@code null}
     */
    private static void stopIfPresent(@Nullable FlowPulsarConsumerSupport<?> consumer) {
        if (consumer == null) {
            return;
        }
        try {
            consumer.stop();
        } catch (RuntimeException e) {
            LOG.warn("Error stopping consumer '{}': {}", consumer.consumerName(), e.getMessage(), e);
        }
    }
}
