package org.flow.runtime.pulsar;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.pulsar.client.api.MessageId;
import org.apache.pulsar.client.api.Producer;
import org.apache.pulsar.client.api.PulsarClientException;
import org.apache.pulsar.client.api.TypedMessageBuilder;
import org.flow.core.models.flows.State;
import org.flow.core.runtime.events.CronSyncEvent;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.runtime.config.FlowRuntimeProperties;
import org.junit.jupiter.api.Test;
import org.paas.pulsar.JacksonSchema;
import org.paas.pulsar.Pulsar;
import org.paas.pulsar.PulsarFactory;

import io.micronaut.context.ApplicationContext;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.ContextPropagators;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link PulsarFlowTransportPort} 同步发送路由、延后投递 OTel Trace 注入与真实 {@link JacksonSchema} 序列化往返测试。
 */
class PulsarFlowTransportPortTest {

    /**
     * 验证 5 个同步发送方法精准路由到对应逻辑 Topic、消息键与 {@code deliverAt} 时间戳，
     * 并在延迟发送时注入 W3C Trace Context 属性。
     */
    @Test
    @SuppressWarnings("unchecked")
    void shouldRouteAllPublishOperationsWithKeysDeliverAtAndTraceContext() throws PulsarClientException {
        PulsarFactory factory = mock(PulsarFactory.class);
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        OpenTelemetry openTelemetry = OpenTelemetry.propagating(
            ContextPropagators.create(W3CTraceContextPropagator.getInstance())
        );

        Pulsar<FlowAdvanceEvent> advancePulsar = mock(Pulsar.class);
        Pulsar<CronSyncEvent> cronPulsar = mock(Pulsar.class);
        Pulsar<FlowTaskDispatchEvent> taskPulsar = mock(Pulsar.class);
        Pulsar<FlowControlEvent> controlPulsar = mock(Pulsar.class);
        Producer<FlowTaskDispatchEvent> taskProducer = mock(Producer.class);
        TypedMessageBuilder<FlowTaskDispatchEvent> messageBuilder = mock(TypedMessageBuilder.class);
        Map<String, String> injectedProps = new LinkedHashMap<>();

        when(factory.get("flow_advance", FlowAdvanceEvent.class)).thenReturn(advancePulsar);
        when(factory.get("flow_cron_sync", CronSyncEvent.class)).thenReturn(cronPulsar);
        when(factory.get("flow_task", FlowTaskDispatchEvent.class)).thenReturn(taskPulsar);
        when(factory.get("flow_control", FlowControlEvent.class)).thenReturn(controlPulsar);
        when(taskPulsar.getProducer()).thenReturn(taskProducer);
        when(taskProducer.newMessage()).thenReturn(messageBuilder);
        when(messageBuilder.key("t1:tr-1:2")).thenReturn(messageBuilder);
        when(messageBuilder.deliverAt(1_700_000_500L)).thenReturn(messageBuilder);
        when(messageBuilder.value(any())).thenReturn(messageBuilder);
        when(messageBuilder.property(anyString(), anyString())).thenAnswer(invocation -> {
            injectedProps.put(invocation.getArgument(0), invocation.getArgument(1));
            return messageBuilder;
        });
        when(messageBuilder.send()).thenReturn(MessageId.earliest);

        PulsarFlowTransportPort transportPort = new PulsarFlowTransportPort(factory, properties, openTelemetry);

        FlowAdvanceEvent advanceEvent = FlowAdvanceEvent.start("e1", "t1", "exec-1", 1_000L);
        CronSyncEvent cronEvent = CronSyncEvent.from("e2", "t1", "flow-1", 3, false, false, 1_000L);
        FlowTaskDispatchEvent taskEvent = FlowTaskDispatchEvent.from(
            "e3", "t1", "exec-1", "flow-1", 1, "task-1", "tr-1", 2, "actor-1", 10_000L,
            Map.of(), Map.of(), null, Map.of(), 1_000L
        );
        FlowControlEvent controlEvent = FlowControlEvent.kill("e4", "t1", "exec-1", List.of(), 1_000L);

        transportPort.publishAdvanceSync(advanceEvent);
        transportPort.publishCronSync(cronEvent);
        transportPort.publishTaskSync(taskEvent);

        SpanContext spanContext = SpanContext.create(
            "0123456789abcdef0123456789abcdef",
            "0123456789abcdef",
            TraceFlags.getSampled(),
            TraceState.getDefault()
        );
        try (Scope ignored = Span.wrap(spanContext).makeCurrent()) {
            transportPort.publishTaskDelayedSync(taskEvent, 1_700_000_500L);
        }
        transportPort.broadcastControlSync(controlEvent);

        verify(advancePulsar).sendWithKey(advanceEvent, "t1:exec-1");
        verify(cronPulsar).sendWithKey(cronEvent, "t1:flow-1");
        verify(taskPulsar).sendWithKey(taskEvent, "t1:tr-1:2");
        verify(messageBuilder).key("t1:tr-1:2");
        verify(messageBuilder).deliverAt(1_700_000_500L);
        verify(messageBuilder).value(taskEvent);
        verify(messageBuilder).send();
        assertThat(injectedProps).containsEntry(
            "traceparent",
            "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01"
        );
        verify(controlPulsar).sendWithKey(controlEvent, "t1:exec-1");
    }

    /**
     * 验证底层 Pulsar 发送异常不会被吞掉，而是包装为 {@link IllegalStateException} 向上抛出。
     */
    @Test
    @SuppressWarnings("unchecked")
    void shouldPropagatePulsarSendFailures() throws PulsarClientException {
        PulsarFactory factory = mock(PulsarFactory.class);
        Pulsar<FlowAdvanceEvent> advancePulsar = mock(Pulsar.class);
        when(factory.get("flow_advance", FlowAdvanceEvent.class)).thenReturn(advancePulsar);

        FlowAdvanceEvent event = FlowAdvanceEvent.start("e-err", "t1", "exec-1", 1_000L);
        when(advancePulsar.sendWithKey(event, "t1:exec-1")).thenThrow(new PulsarClientException("send failed"));

        PulsarFlowTransportPort transportPort = new PulsarFlowTransportPort(factory, FlowRuntimeProperties.defaults());

        assertThatThrownBy(() -> transportPort.publishAdvanceSync(event))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("e-err")
            .hasCauseInstanceOf(PulsarClientException.class);
    }

    /**
     * 启动轻量 Micronaut 容器激活真实 {@code paas-json} 的 {@code Jackson} 配置，
     * 使用真实 {@code paas-pulsar} 的 {@link JacksonSchema} 验证全部 4 个核心事件 {@code record}
     * 编码与解码往返 100% 无损。
     */
    @Test
    void realPaasJacksonSchemaShouldRoundTripAllFourFlowEvents() {
        try (ApplicationContext context = ApplicationContext.run(
            Map.of(
                "flow.runtime.pulsar-enabled", false,
                "flow.runtime.temporal-enabled", false,
                "flow.runtime.consumers-enabled", false,
                "pulsar.consumer.enabled", false
            )
        )) {
            assertThat(context.getBean(org.paas.json.Jackson.class)).isNotNull();

            JacksonSchema<FlowAdvanceEvent> advanceSchema = new JacksonSchema<>(FlowAdvanceEvent.class);
            FlowAdvanceEvent advance = FlowAdvanceEvent.taskResult(
                "ev-adv-1", "t1", "exec-1", "tr-1", 2, State.Type.SUCCESS,
                Map.of("answer", 42), null, 1_700_000_000L
            );
            assertThat(advanceSchema.decode(advanceSchema.encode(advance))).isEqualTo(advance);

            JacksonSchema<FlowTaskDispatchEvent> taskSchema = new JacksonSchema<>(FlowTaskDispatchEvent.class);
            FlowTaskDispatchEvent task = FlowTaskDispatchEvent.from(
                "ev-task-1", "t1", "exec-1", "flow-1", 3, "step-a", "tr-1", 1, "u-1", 30_000L,
                Map.of("k", "v"), Map.of("x", 1), null, Map.of("forceExecution", true), 1_700_000_001L
            );
            assertThat(taskSchema.decode(taskSchema.encode(task))).isEqualTo(task);

            JacksonSchema<FlowControlEvent> controlSchema = new JacksonSchema<>(FlowControlEvent.class);
            FlowControlEvent control = FlowControlEvent.executionTerminated(
                "ev-ctrl-1", "t1", "exec-1", State.Type.SUCCESS, Map.of("out", "ok"), 1_700_000_002L
            );
            assertThat(controlSchema.decode(controlSchema.encode(control))).isEqualTo(control);

            JacksonSchema<CronSyncEvent> cronSchema = new JacksonSchema<>(CronSyncEvent.class);
            CronSyncEvent cron = CronSyncEvent.from("ev-cron-1", "t1", "flow-1", 4, false, false, 1_700_000_003L);
            assertThat(cronSchema.decode(cronSchema.encode(cron))).isEqualTo(cron);
        }
    }
}
