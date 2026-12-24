package org.flow.runtime.pulsar;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.PulsarClient;
import org.apache.pulsar.client.api.PulsarClientException;
import org.apache.pulsar.client.api.SubscriptionType;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.ports.FlowTransportPort;
import org.flow.core.runtime.runner.FlowTaskRunner;
import org.flow.runtime.config.FlowRuntimeProperties;
import org.paas.pulsar.JacksonSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * {@code flow_task} 叶子任务派发强一致同步 ACK 消费者：使用 {@link SubscriptionType#Shared} 订阅，
 * 强制校验并设置 {@code ackTimeout >= maxAllowedTaskTimeoutMillis + 60_000ms}；
 * 当单企业活跃任务数超出并发槽位占比上限时，严禁 NACK 误踢 DLQ，而是先同步延后投递至
 * {@code now + tenantDeferDelayMillis}，随后同步 ACK 原消息。
 */
@Singleton
@Requires(beans = { PulsarClient.class, FlowTaskRunner.class, FlowTransportPort.class })
@Requires(property = "flow.runtime.pulsar-enabled", value = "true", defaultValue = "true")
public class FlowTaskPulsarConsumer extends FlowPulsarConsumerSupport<FlowTaskDispatchEvent> {
    private static final String LOGICAL_SUBSCRIPTION = "flow_task_sub";
    private static final Logger LOG = LoggerFactory.getLogger(FlowTaskPulsarConsumer.class);

    private PulsarClient pulsarClient;
    private PulsarTopicResolver topicResolver;
    private FlowRuntimeProperties properties;
    private FlowTaskRunner taskRunner;
    private FlowTransportPort transportPort;
    private FlowClock clock;
    private ConcurrentHashMap<String, Integer> activeCountByTenant;

    /**
     * 构造叶子任务消费者。
     *
     * @param pulsarClient 原生 Pulsar 客户端；不能为 {@code null}
     * @param topicResolver 物理 Topic 与订阅名解析器；不能为 {@code null}
     * @param properties 运行期配置属性；不能为 {@code null}
     * @param taskRunner 单任务隔离执行器；不能为 {@code null}
     * @param transportPort 同步消息传输端口（用于单企业超限延后投递）；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     */
    @Inject
    public FlowTaskPulsarConsumer(
        PulsarClient pulsarClient,
        PulsarTopicResolver topicResolver,
        FlowRuntimeProperties properties,
        FlowTaskRunner taskRunner,
        FlowTransportPort transportPort,
        FlowClock clock
    ) {
        this.pulsarClient = Objects.requireNonNull(pulsarClient, "pulsarClient must not be null");
        this.topicResolver = Objects.requireNonNull(topicResolver, "topicResolver must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.taskRunner = Objects.requireNonNull(taskRunner, "taskRunner must not be null");
        this.transportPort = Objects.requireNonNull(transportPort, "transportPort must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.activeCountByTenant = new ConcurrentHashMap<>();
    }

    /**
     * 返回指定企业当前在本节点占用的活跃任务槽位数（供观测与测试核验）。
     *
     * @param tenantId 企业标识
     * @return 当前活跃槽位数
     */
    public int activeTasksForTenant(String tenantId) {
        Integer count = activeCountByTenant.get(tenantId);
        return count == null ? 0 : Math.max(0, count);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected String consumerName() {
        return "flow-task-consumer";
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected Consumer<FlowTaskDispatchEvent> subscribeConsumer() throws PulsarClientException {
        properties.validate();
        String physicalTopic = topicResolver.resolvePhysicalTopic(properties.getTaskTopic(), FlowTaskDispatchEvent.class);
        String subscription = topicResolver.resolveSubscriptionName(LOGICAL_SUBSCRIPTION);
        return pulsarClient.newConsumer(new JacksonSchema<>(FlowTaskDispatchEvent.class))
            .topic(physicalTopic)
            .subscriptionName(subscription)
            .subscriptionType(SubscriptionType.Shared)
            .receiverQueueSize(properties.getTaskReceiverQueueSize())
            .ackTimeout(properties.getTaskAckTimeoutMillis(), TimeUnit.MILLISECONDS)
            .negativeAckRedeliveryDelay(properties.getNegativeAckRedeliveryDelayMillis(), TimeUnit.MILLISECONDS)
            .isAckReceiptEnabled(true)
            .subscribe();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected int workerCount() {
        return properties.getTaskWorkers();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected boolean orderedByKey() {
        return false;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected long shutdownDrainTimeoutMillis() {
        return properties.getShutdownDrainTimeoutMillis();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected void processPayload(
        Consumer<FlowTaskDispatchEvent> consumer,
        Message<FlowTaskDispatchEvent> message,
        FlowTaskDispatchEvent payload
    ) {
        String tenantId = payload.tenantId();
        int maxTenantSlots = properties.maxTenantTaskSlots();
        if (!tryAcquireTenantSlot(tenantId, maxTenantSlots)) {
            long deliverAtMillis = clock.nowMillis() + properties.getTenantDeferDelayMillis();
            LOG.debug(
                "Tenant '{}' reached task slot limit ({}/{}), deferring taskRunId={} attempt={} to {}",
                tenantId,
                activeTasksForTenant(tenantId),
                maxTenantSlots,
                payload.taskRunId(),
                payload.attempt(),
                deliverAtMillis
            );
            // 防吵闹邻居核心红线：先同步延后重投，再由底座同步 ACK 原消息，严禁 NACK 误踢 DLQ
            transportPort.publishTaskDelayedSync(payload, deliverAtMillis);
            return;
        }

        try {
            taskRunner.execute(payload);
        } finally {
            releaseTenantSlot(tenantId);
        }
    }

    /**
     * 在 {@link ConcurrentHashMap#compute} 桶锁内原子完成单企业并发槽位上限校验与加 1，
     * 彻底消除锁外 CAS 与归零移除并发导致的孤儿计数器竞态。
     *
     * @param tenantId 企业标识
     * @param maxTenantSlots 单企业最大并发槽位数
     * @return 申请成功返回 {@code true}；已达上限返回 {@code false}
     */
    private boolean tryAcquireTenantSlot(String tenantId, int maxTenantSlots) {
        AtomicBoolean acquired = new AtomicBoolean(false);
        activeCountByTenant.compute(tenantId, (key, current) -> {
            int active = current == null ? 0 : current;
            if (active >= maxTenantSlots) {
                return current;
            }
            acquired.set(true);
            return active + 1;
        });
        return acquired.get();
    }

    /**
     * 在同一桶锁内原子释放指定企业的 1 个并发执行槽位，归零时直接移除键防内存泄漏。
     *
     * @param tenantId 企业标识
     */
    private void releaseTenantSlot(String tenantId) {
        activeCountByTenant.computeIfPresent(tenantId, (key, current) -> {
            int remaining = current - 1;
            return remaining <= 0 ? null : remaining;
        });
    }
}
