package org.flow.runtime.temporal;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.flow.runtime.config.FlowRuntimeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.event.StartupEvent;
import io.micronaut.runtime.event.annotation.EventListener;
import io.temporal.client.WorkflowClient;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * Temporal 延迟队列工作器注册器：基于自动复用的宿主（或兜底）{@link WorkflowClient}
 * 在内部独立创建并托管 Flow 专用的轻量私有 {@link WorkerFactory}，彻底消除与宿主共享
 * {@link WorkerFactory} 时因 {@code newWorker()} 必须在 {@code start()} 之前调用而引发的启动期必现竞态崩溃。
 * 停机时仅优雅关闭 Flow 自管私有 {@link WorkerFactory}，绝不触碰宿主工厂及底层 {@code WorkflowServiceStubs}。
 */
@Singleton
@Requires(beans = { WorkflowClient.class, FlowWakeupActivity.class })
@Requires(property = "flow.runtime.temporal-enabled", value = "true", defaultValue = "true")
public class FlowTemporalWorkerRegistrar implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(FlowTemporalWorkerRegistrar.class);
    private static final long SHUTDOWN_AWAIT_SECONDS = 5L;

    private WorkflowClient workflowClient;
    private FlowWakeupActivity wakeupActivity;
    private FlowRuntimeProperties properties;
    private Function<WorkflowClient, WorkerFactory> workerFactoryCreator;

    private AtomicBoolean registered = new AtomicBoolean(false);
    private volatile WorkerFactory privateWorkerFactory;
    private volatile Worker flowDelayWorker;

    /**
     * Micronaut 容器注入构造器，默认使用 {@link WorkerFactory#newInstance(WorkflowClient)} 创建私有工作工厂。
     *
     * @param workflowClient 宿主复用或兜底创建的 {@link WorkflowClient}；不能为 {@code null}
     * @param wakeupActivity 到期唤醒活动实现；不能为 {@code null}
     * @param properties 运行期配置属性；不能为 {@code null}
     */
    @Inject
    public FlowTemporalWorkerRegistrar(
        WorkflowClient workflowClient,
        FlowWakeupActivity wakeupActivity,
        FlowRuntimeProperties properties
    ) {
        this(workflowClient, wakeupActivity, properties, WorkerFactory::newInstance);
    }

    /**
     * 完整构造器，允许单元测试注入受控的私有 {@link WorkerFactory} 创建策略。
     *
     * @param workflowClient Temporal 工作流客户端；不能为 {@code null}
     * @param wakeupActivity 到期唤醒活动实现；不能为 {@code null}
     * @param properties 运行期配置属性；不能为 {@code null}
     * @param workerFactoryCreator 私有工作工厂创建函数；不能为 {@code null}
     */
    public FlowTemporalWorkerRegistrar(
        WorkflowClient workflowClient,
        FlowWakeupActivity wakeupActivity,
        FlowRuntimeProperties properties,
        Function<WorkflowClient, WorkerFactory> workerFactoryCreator
    ) {
        this.workflowClient = Objects.requireNonNull(workflowClient, "workflowClient must not be null");
        this.wakeupActivity = Objects.requireNonNull(wakeupActivity, "wakeupActivity must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.workerFactoryCreator = Objects.requireNonNull(workerFactoryCreator, "workerFactoryCreator must not be null");
    }

    /**
     * Micronaut 启动事件监听：初始化 Flow 私有 {@link WorkerFactory}、注册 {@code flow-delay} 队列并启动。
     *
     * @param event 启动事件
     */
    @EventListener
    public void onStartup(StartupEvent event) {
        registerAndStart();
    }

    /**
     * 幂等创建 Flow 私有 {@link WorkerFactory}、注册 {@link FlowDelayWorkflowImpl} 与
     * {@link FlowWakeupActivity} 到目标任务队列并启动轮询。
     */
    public synchronized void registerAndStart() {
        if (!properties.isTemporalEnabled() || !properties.isConsumersEnabled()) {
            return;
        }
        if (!registered.compareAndSet(false, true)) {
            return;
        }
        WorkerFactory factory = null;
        try {
            String taskQueue = properties.getTemporalTaskQueue();
            factory = workerFactoryCreator.apply(workflowClient);
            if (factory == null) {
                throw new IllegalStateException("workerFactoryCreator returned null WorkerFactory");
            }
            Worker worker = factory.newWorker(taskQueue);
            worker.registerWorkflowImplementationTypes(FlowDelayWorkflowImpl.class);
            worker.registerActivitiesImplementations(wakeupActivity);
            factory.start();
            this.privateWorkerFactory = factory;
            this.flowDelayWorker = worker;
            LOG.info("Started dedicated Flow Temporal WorkerFactory on taskQueue '{}'", taskQueue);
        } catch (RuntimeException e) {
            registered.set(false);
            shutdownFactoryQuietly(factory);
            throw e;
        }
    }

    /**
     * 优雅停止 Flow 自身注册的延迟队列拉取与私有 {@link WorkerFactory}；
     * 不关闭 {@code WorkflowServiceStubs}，避免中断正在排空的 Pulsar 消费者对 Temporal 的最后一次调用。
     */
    @PreDestroy
    public synchronized void stop() {
        Worker worker = this.flowDelayWorker;
        this.flowDelayWorker = null;
        if (worker != null) {
            try {
                worker.suspendPolling();
            } catch (RuntimeException e) {
                LOG.warn("Error suspending polling on Flow Temporal worker: {}", e.getMessage());
            }
        }
        WorkerFactory factory = this.privateWorkerFactory;
        this.privateWorkerFactory = null;
        shutdownFactoryQuietly(factory);
        registered.set(false);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void close() {
        stop();
    }

    /**
     * 返回当前是否已完成队列注册与启动。
     *
     * @return 已启动返回 {@code true}
     */
    public boolean isRegistered() {
        return registered.get();
    }

    /**
     * 安全关闭私有 {@link WorkerFactory} 并等待在途唤醒活动排空。
     *
     * @param factory 待关闭私有工厂；允许为 {@code null}
     */
    private static void shutdownFactoryQuietly(WorkerFactory factory) {
        if (factory == null) {
            return;
        }
        try {
            if (!factory.isShutdown()) {
                factory.shutdown();
                factory.awaitTermination(SHUTDOWN_AWAIT_SECONDS, TimeUnit.SECONDS);
            }
        } catch (RuntimeException e) {
            LOG.warn("Error shutting down dedicated Flow Temporal WorkerFactory: {}", e.getMessage());
        }
    }
}
