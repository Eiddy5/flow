package org.flow.runtime.pulsar;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.PulsarClient;
import org.apache.pulsar.client.api.PulsarClientException;
import org.apache.pulsar.client.api.SubscriptionInitialPosition;
import org.apache.pulsar.client.api.SubscriptionType;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.ports.ExecutionTerminalWaiter;
import org.flow.core.runtime.runner.FlowTaskRunner;
import org.flow.runtime.config.FlowRuntimeProperties;
import org.paas.common.util.StringUtil;
import org.paas.pulsar.JacksonSchema;

import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * {@code flow_control} 集群控制广播消费者：每个 Pod 拥有带实例唯一 ID 的独立
 * {@link SubscriptionType#Exclusive} 订阅，并在优雅停机时主动 {@code unsubscribe()} + {@code close()}；
 * 负责将 {@code KILL} 帧路由至 {@link FlowTaskRunner} 双保险终止链路，将 {@code EXECUTION_TERMINATED}
 * 帧路由至 {@link ExecutionTerminalWaiter} 唤醒跨 Pod 同步回调调用方。
 */
@Singleton
@Requires(beans = PulsarClient.class)
@Requires(property = "flow.runtime.pulsar-enabled", value = "true", defaultValue = "true")
public class FlowControlPulsarConsumer extends FlowPulsarConsumerSupport<FlowControlEvent> {
    private static final String LOGICAL_SUBSCRIPTION_PREFIX = "flow_control_";

    private PulsarClient pulsarClient;
    private PulsarTopicResolver topicResolver;
    private FlowRuntimeProperties properties;
    private FlowTaskRunner taskRunner;
    private ExecutionTerminalWaiter terminalWaiter;
    private String podInstanceId;

    /**
     * Micronaut 容器注入构造器，为当前 Pod 生成唯一订阅实例标识。
     *
     * @param pulsarClient 原生 Pulsar 客户端；不能为 {@code null}
     * @param topicResolver 物理 Topic 与订阅名解析器；不能为 {@code null}
     * @param properties 运行期配置属性；不能为 {@code null}
     * @param taskRunner 可选单任务执行器；用于响应 {@code KILL} 广播
     * @param terminalWaiter 可选同步终态等待器；用于响应 {@code EXECUTION_TERMINATED} 广播
     */
    @Inject
    public FlowControlPulsarConsumer(
        PulsarClient pulsarClient,
        PulsarTopicResolver topicResolver,
        FlowRuntimeProperties properties,
        @Nullable FlowTaskRunner taskRunner,
        @Nullable ExecutionTerminalWaiter terminalWaiter
    ) {
        this(pulsarClient, topicResolver, properties, taskRunner, terminalWaiter, StringUtil.newId());
    }

    /**
     * 完整构造器，允许单元测试指定确定性的 Pod 实例标识。
     *
     * @param pulsarClient 原生 Pulsar 客户端；不能为 {@code null}
     * @param topicResolver 物理 Topic 与订阅名解析器；不能为 {@code null}
     * @param properties 运行期配置属性；不能为 {@code null}
     * @param taskRunner 可选单任务执行器
     * @param terminalWaiter 可选同步终态等待器
     * @param podInstanceId 当前 Pod 唯一实例标识；不能为 {@code null} 或空白
     */
    public FlowControlPulsarConsumer(
        PulsarClient pulsarClient,
        PulsarTopicResolver topicResolver,
        FlowRuntimeProperties properties,
        @Nullable FlowTaskRunner taskRunner,
        @Nullable ExecutionTerminalWaiter terminalWaiter,
        String podInstanceId
    ) {
        this.pulsarClient = Objects.requireNonNull(pulsarClient, "pulsarClient must not be null");
        this.topicResolver = Objects.requireNonNull(topicResolver, "topicResolver must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.taskRunner = taskRunner;
        this.terminalWaiter = terminalWaiter;
        if (podInstanceId == null || podInstanceId.isBlank()) {
            throw new IllegalArgumentException("podInstanceId must not be blank");
        }
        this.podInstanceId = podInstanceId;
    }

    /**
     * 返回当前 Pod 控制消费者使用的物理订阅名称。
     *
     * @return 带实例唯一标识的订阅名称
     */
    public String subscriptionName() {
        return topicResolver.resolveSubscriptionName(LOGICAL_SUBSCRIPTION_PREFIX + podInstanceId);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected String consumerName() {
        return "flow-control-consumer-" + podInstanceId;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected Consumer<FlowControlEvent> subscribeConsumer() throws PulsarClientException {
        String physicalTopic = topicResolver.resolvePhysicalTopic(properties.getControlTopic(), FlowControlEvent.class);
        return pulsarClient.newConsumer(new JacksonSchema<>(FlowControlEvent.class))
            .topic(physicalTopic)
            .subscriptionName(subscriptionName())
            .subscriptionType(SubscriptionType.Exclusive)
            .subscriptionInitialPosition(SubscriptionInitialPosition.Latest)
            .receiverQueueSize(properties.getControlReceiverQueueSize())
            .ackTimeout(properties.getControlAckTimeoutMillis(), TimeUnit.MILLISECONDS)
            .negativeAckRedeliveryDelay(properties.getNegativeAckRedeliveryDelayMillis(), TimeUnit.MILLISECONDS)
            .isAckReceiptEnabled(true)
            .subscribe();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected int workerCount() {
        return 1;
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
    protected boolean unsubscribeOnStop() {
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
        Consumer<FlowControlEvent> consumer,
        Message<FlowControlEvent> message,
        FlowControlEvent payload
    ) {
        if (payload.type() == FlowControlEvent.Type.KILL) {
            if (taskRunner != null) {
                Set<String> targetTaskRunIds = payload.taskRunIds().isEmpty()
                    ? Set.of()
                    : Set.copyOf(payload.taskRunIds());
                if (targetTaskRunIds.isEmpty()) {
                    taskRunner.markExecutionKilled(payload.tenantId(), payload.executionId());
                }
                taskRunner.interruptLocal(payload.tenantId(), payload.executionId(), targetTaskRunIds);
            }
            return;
        }
        if (payload.type() == FlowControlEvent.Type.EXECUTION_TERMINATED) {
            if (terminalWaiter != null) {
                terminalWaiter.complete(payload);
            }
        }
    }
}
