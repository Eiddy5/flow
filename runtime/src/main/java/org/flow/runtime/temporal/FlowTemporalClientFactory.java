package org.flow.runtime.temporal;

import java.util.concurrent.TimeUnit;

import org.flow.runtime.config.FlowRuntimeProperties;
import org.flow.runtime.config.TemporalUriPresentCondition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Order;
import io.micronaut.core.order.Ordered;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.client.schedules.ScheduleClient;
import io.temporal.client.schedules.ScheduleClientOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Singleton;

/**
 * 纯净 Temporal 客户端兜底装配工厂（零 Redisson / 零 {@code paas-temporal} 依赖）。
 * <ul>
 *   <li>以 {@link Ordered#LOWEST_PRECEDENCE} 最低优先级参与容器评估：当宿主已装配
 *       {@link WorkflowServiceStubs} / {@link WorkflowClient} / {@link ScheduleClient} 时，
 *       所有兜底工厂方法自动让位，100% 无缝复用宿主 Bean；</li>
 *   <li>无宿主 Bean 且配置了 {@code flow.runtime.temporal-uri} 或 {@code temporal.uri} 任一地址时，
 *       创建标准 Temporal SDK 连接并记录“自建”归属；</li>
 *   <li>不暴露全局 {@code WorkerFactory} Bean（Flow 延迟队列由 {@link FlowTemporalWorkerRegistrar}
 *       基于复用到的 {@link WorkflowClient} 内部托管私有 {@code WorkerFactory}，彻底避免与宿主共享工厂启动顺序竞态）；</li>
 *   <li>仅在 {@link PreDestroy}（或优雅停机排空全部 Pulsar 消费者与私有 Worker 后）关闭本工厂自建的
 *       {@link WorkflowServiceStubs}，绝不误关宿主连接。</li>
 * </ul>
 */
@Factory
@Order(Ordered.LOWEST_PRECEDENCE)
@Requires(property = "flow.runtime.temporal-enabled", value = "true", defaultValue = "true")
public class FlowTemporalClientFactory implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(FlowTemporalClientFactory.class);
    private static final long SHUTDOWN_AWAIT_SECONDS = 5L;

    private volatile WorkflowServiceStubs ownedServiceStubs;

    /**
     * 构造兜底工厂实例。
     */
    public FlowTemporalClientFactory() {
    }

    /**
     * 宿主未提供 {@link WorkflowServiceStubs} 且配置了 {@code flow.runtime.temporal-uri} 或
     * {@code temporal.uri} 时，创建标准 gRPC 服务存根。
     *
     * @param properties 运行期配置属性；不能为 {@code null}
     * @return 新建的 {@link WorkflowServiceStubs} 实例
     */
    @Singleton
    @Requires(missingBeans = WorkflowServiceStubs.class)
    @Requires(condition = TemporalUriPresentCondition.class)
    public WorkflowServiceStubs flowWorkflowServiceStubs(FlowRuntimeProperties properties) {
        String target = properties.getTemporalUri();
        if (target == null || target.isBlank()) {
            throw new IllegalStateException(
                "flow.runtime.temporal-uri or temporal.uri must not be blank when creating fallback WorkflowServiceStubs"
            );
        }
        WorkflowServiceStubsOptions options = WorkflowServiceStubsOptions.newBuilder()
            .setTarget(target)
            .build();
        WorkflowServiceStubs stubs = WorkflowServiceStubs.newServiceStubs(options);
        this.ownedServiceStubs = stubs;
        LOG.info("Created fallback Temporal WorkflowServiceStubs targeting {}", target);
        return stubs;
    }

    /**
     * 宿主未提供 {@link WorkflowClient} 时，基于可用的 {@link WorkflowServiceStubs} 创建兜底客户端。
     *
     * @param serviceStubs Temporal 服务存根；不能为 {@code null}
     * @param properties 运行期配置属性；不能为 {@code null}
     * @return 新建的 {@link WorkflowClient} 实例
     */
    @Singleton
    @Requires(missingBeans = WorkflowClient.class)
    @Requires(beans = WorkflowServiceStubs.class)
    public WorkflowClient flowWorkflowClient(
        WorkflowServiceStubs serviceStubs,
        FlowRuntimeProperties properties
    ) {
        WorkflowClientOptions options = WorkflowClientOptions.newBuilder()
            .setNamespace(properties.getTemporalNamespace())
            .build();
        LOG.info("Created fallback Temporal WorkflowClient (namespace={})", properties.getTemporalNamespace());
        return WorkflowClient.newInstance(serviceStubs, options);
    }

    /**
     * 宿主未提供 {@link ScheduleClient} 时，基于可用的 {@link WorkflowServiceStubs} 创建兜底调度客户端。
     *
     * @param serviceStubs Temporal 服务存根；不能为 {@code null}
     * @param properties 运行期配置属性；不能为 {@code null}
     * @return 新建的 {@link ScheduleClient} 实例
     */
    @Singleton
    @Requires(missingBeans = ScheduleClient.class)
    @Requires(beans = WorkflowServiceStubs.class)
    public ScheduleClient flowScheduleClient(
        WorkflowServiceStubs serviceStubs,
        FlowRuntimeProperties properties
    ) {
        ScheduleClientOptions options = ScheduleClientOptions.newBuilder()
            .setNamespace(properties.getTemporalNamespace())
            .build();
        LOG.info("Created fallback Temporal ScheduleClient (namespace={})", properties.getTemporalNamespace());
        return ScheduleClient.newInstance(serviceStubs, options);
    }

    /**
     * 判断当前工厂是否自建了底层 {@link WorkflowServiceStubs} 连接。
     *
     * @return 自建连接存在时返回 {@code true}
     */
    public boolean hasOwnedServiceStubs() {
        return this.ownedServiceStubs != null;
    }

    /**
     * 仅关闭由本兜底工厂自建的 {@link WorkflowServiceStubs}；宿主提供的任何连接一律原样保留。
     * 标注 {@link PreDestroy} 以确保晚于 {@code ShutdownEvent}（即在 Pulsar 消费者排空与私有 Worker 停机之后）释放底层连接。
     */
    @PreDestroy
    public synchronized void shutdownOwnedResources() {
        WorkflowServiceStubs stubs = this.ownedServiceStubs;
        this.ownedServiceStubs = null;
        if (stubs != null && !stubs.isShutdown()) {
            try {
                stubs.shutdown();
                stubs.awaitTermination(SHUTDOWN_AWAIT_SECONDS, TimeUnit.SECONDS);
            } catch (RuntimeException e) {
                LOG.warn("Error shutting down owned Temporal WorkflowServiceStubs: {}", e.getMessage());
            }
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void close() {
        shutdownOwnedResources();
    }
}
