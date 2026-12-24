package org.flow.runtime.pulsar;

import java.util.Objects;

import org.apache.pulsar.client.api.Producer;
import org.apache.pulsar.client.api.PulsarClientException;
import org.apache.pulsar.client.api.TypedMessageBuilder;
import org.flow.core.runtime.events.CronSyncEvent;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.ports.FlowTransportPort;
import org.flow.runtime.config.FlowRuntimeProperties;
import org.paas.pulsar.Pulsar;
import org.paas.pulsar.PulsarFactory;

import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.context.Context;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 基于 {@code paas-pulsar} 的 {@link FlowTransportPort} 同步强确认传输实现。
 * 发送端全部复用 {@link PulsarFactory#get(String, Class)}，保持应用前缀、{@code JacksonSchema}
 * 与 OpenTelemetry Trace 透传与宿主完全一致。
 */
@Singleton
@Requires(beans = PulsarFactory.class)
@Requires(property = "flow.runtime.pulsar-enabled", value = "true", defaultValue = "true")
public class PulsarFlowTransportPort implements FlowTransportPort {
    private PulsarFactory pulsarFactory;
    private FlowRuntimeProperties properties;
    private OpenTelemetry openTelemetry;

    /**
     * 使用 {@code paas-pulsar} 工厂、运行期配置与可选 OpenTelemetry 构造传输端口实现。
     *
     * @param pulsarFactory {@code paas-pulsar} 工厂；不能为 {@code null}
     * @param properties 运行期配置属性；不能为 {@code null}
     * @param openTelemetry 可选 OpenTelemetry 实例，用于延迟发送时透传分布式 Trace 上下文
     */
    @Inject
    public PulsarFlowTransportPort(
        PulsarFactory pulsarFactory,
        FlowRuntimeProperties properties,
        @Nullable OpenTelemetry openTelemetry
    ) {
        this.pulsarFactory = Objects.requireNonNull(pulsarFactory, "pulsarFactory must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.openTelemetry = openTelemetry;
    }

    /**
     * 便捷构造器（未启用 OpenTelemetry 时使用）。
     *
     * @param pulsarFactory {@code paas-pulsar} 工厂；不能为 {@code null}
     * @param properties 运行期配置属性；不能为 {@code null}
     */
    public PulsarFlowTransportPort(PulsarFactory pulsarFactory, FlowRuntimeProperties properties) {
        this(pulsarFactory, properties, null);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void publishAdvanceSync(FlowAdvanceEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        String topic = properties.getAdvanceTopic();
        try {
            pulsar(topic, FlowAdvanceEvent.class).sendWithKey(event, event.routingKey());
        } catch (PulsarClientException e) {
            throw new IllegalStateException(
                "Failed to publish advance event " + event.eventId() + " to topic " + topic,
                e
            );
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void publishCronSync(CronSyncEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        String topic = properties.getCronSyncTopic();
        String routingKey = event.tenantId() + ":" + event.flowId();
        try {
            pulsar(topic, CronSyncEvent.class).sendWithKey(event, routingKey);
        } catch (PulsarClientException e) {
            throw new IllegalStateException(
                "Failed to publish cron sync event " + event.eventId() + " to topic " + topic,
                e
            );
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void publishTaskSync(FlowTaskDispatchEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        String topic = properties.getTaskTopic();
        try {
            pulsar(topic, FlowTaskDispatchEvent.class).sendWithKey(event, event.messageKey());
        } catch (PulsarClientException e) {
            throw new IllegalStateException(
                "Failed to publish task event " + event.eventId() + " to topic " + topic,
                e
            );
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void publishTaskDelayedSync(FlowTaskDispatchEvent event, long deliverAtMillis) {
        Objects.requireNonNull(event, "event must not be null");
        String topic = properties.getTaskTopic();
        try {
            Producer<FlowTaskDispatchEvent> producer = pulsar(topic, FlowTaskDispatchEvent.class).getProducer();
            TypedMessageBuilder<FlowTaskDispatchEvent> builder = producer.newMessage()
                .key(event.messageKey())
                .deliverAt(deliverAtMillis)
                .value(event);
            injectTraceContext(builder);
            builder.send();
        } catch (PulsarClientException e) {
            throw new IllegalStateException(
                "Failed to publish delayed task event " + event.eventId()
                    + " (deliverAtMillis=" + deliverAtMillis + ") to topic " + topic,
                e
            );
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void broadcastControlSync(FlowControlEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        String topic = properties.getControlTopic();
        String routingKey = event.tenantId() + ":" + event.executionId();
        try {
            pulsar(topic, FlowControlEvent.class).sendWithKey(event, routingKey);
        } catch (PulsarClientException e) {
            throw new IllegalStateException(
                "Failed to broadcast control event " + event.eventId() + " to topic " + topic,
                e
            );
        }
    }

    /**
     * 将当前 OpenTelemetry Trace 上下文注入 Pulsar 消息属性（对齐 {@code paas-pulsar} 透传机制）。
     *
     * @param messageBuilder Pulsar 消息构造器
     */
    private void injectTraceContext(TypedMessageBuilder<?> messageBuilder) {
        if (openTelemetry == null || openTelemetry.getPropagators() == null) {
            return;
        }
        openTelemetry.getPropagators().getTextMapPropagator().inject(
            Context.current(),
            messageBuilder,
            (carrier, key, value) -> {
                if (carrier != null && key != null && value != null) {
                    carrier.property(key, value);
                }
            }
        );
    }

    /**
     * 从 {@link PulsarFactory} 获取指定逻辑 Topic 与消息类型的发送句柄。
     *
     * @param logicalTopic 逻辑 Topic 名
     * @param messageType 消息载体类型
     * @param <T> 消息载体泛型
     * @return 非空的 {@link Pulsar} 实例
     */
    private <T> Pulsar<T> pulsar(String logicalTopic, Class<T> messageType) {
        Pulsar<T> instance = pulsarFactory.get(logicalTopic, messageType);
        if (instance == null) {
            throw new IllegalStateException("PulsarFactory returned null for topic " + logicalTopic);
        }
        return instance;
    }
}
