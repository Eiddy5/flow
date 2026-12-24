package org.flow.runtime.pulsar;

import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.PulsarClient;
import org.apache.pulsar.client.api.PulsarClientException;
import org.apache.pulsar.client.api.SubscriptionType;
import org.flow.core.runtime.engine.FlowAdvanceProcessor;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.runtime.config.FlowRuntimeProperties;
import org.paas.pulsar.JacksonSchema;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * {@code flow_advance} 实例推进强一致同步 ACK 消费者：使用 {@link SubscriptionType#Key_Shared} 订阅，
 * 按 {@code tenantId:executionId} 路由键分桶串行调用 {@link FlowAdvanceProcessor#process(FlowAdvanceEvent)}，
 * 成功后同步 ACK；永久毒丸错同步 ACK 防队头阻塞；瞬时异常 NACK 退避重投。
 */
@Singleton
@Requires(beans = { PulsarClient.class, FlowAdvanceProcessor.class })
@Requires(property = "flow.runtime.pulsar-enabled", value = "true", defaultValue = "true")
public class FlowAdvancePulsarConsumer extends FlowPulsarConsumerSupport<FlowAdvanceEvent> {
    private static final String LOGICAL_SUBSCRIPTION = "flow_advance_sub";

    private PulsarClient pulsarClient;
    private PulsarTopicResolver topicResolver;
    private FlowRuntimeProperties properties;
    private FlowAdvanceProcessor advanceProcessor;

    /**
     * 构造实例推进消费者。
     *
     * @param pulsarClient 原生 Pulsar 客户端；不能为 {@code null}
     * @param topicResolver 物理 Topic 与订阅名解析器；不能为 {@code null}
     * @param properties 运行期配置属性；不能为 {@code null}
     * @param advanceProcessor 实例无锁推进处理器；不能为 {@code null}
     */
    @Inject
    public FlowAdvancePulsarConsumer(
        PulsarClient pulsarClient,
        PulsarTopicResolver topicResolver,
        FlowRuntimeProperties properties,
        FlowAdvanceProcessor advanceProcessor
    ) {
        this.pulsarClient = Objects.requireNonNull(pulsarClient, "pulsarClient must not be null");
        this.topicResolver = Objects.requireNonNull(topicResolver, "topicResolver must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.advanceProcessor = Objects.requireNonNull(advanceProcessor, "advanceProcessor must not be null");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected String consumerName() {
        return "flow-advance-consumer";
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected Consumer<FlowAdvanceEvent> subscribeConsumer() throws PulsarClientException {
        String physicalTopic = topicResolver.resolvePhysicalTopic(properties.getAdvanceTopic(), FlowAdvanceEvent.class);
        String subscription = topicResolver.resolveSubscriptionName(LOGICAL_SUBSCRIPTION);
        return pulsarClient.newConsumer(new JacksonSchema<>(FlowAdvanceEvent.class))
            .topic(physicalTopic)
            .subscriptionName(subscription)
            .subscriptionType(SubscriptionType.Key_Shared)
            .receiverQueueSize(properties.getAdvanceReceiverQueueSize())
            .ackTimeout(properties.getAdvanceAckTimeoutMillis(), TimeUnit.MILLISECONDS)
            .negativeAckRedeliveryDelay(properties.getNegativeAckRedeliveryDelayMillis(), TimeUnit.MILLISECONDS)
            .isAckReceiptEnabled(true)
            .subscribe();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected int workerCount() {
        return properties.getAdvanceWorkers();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected boolean orderedByKey() {
        return true;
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
        Consumer<FlowAdvanceEvent> consumer,
        Message<FlowAdvanceEvent> message,
        FlowAdvanceEvent payload
    ) {
        advanceProcessor.process(payload);
    }
}
