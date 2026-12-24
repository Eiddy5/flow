package org.flow.runtime.temporal;

import java.util.Map;

import org.flow.core.runtime.ports.FlowTimerPort;
import org.junit.jupiter.api.Test;

import io.micronaut.context.ApplicationContext;
import io.temporal.client.WorkflowClient;
import io.temporal.client.schedules.ScheduleClient;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.worker.WorkerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 真实 Micronaut {@link ApplicationContext} 装配测试：验证 {@link FlowTemporalClientFactory}
 * 在“复用宿主 Bean 零冲突”与“仅配置 {@code flow.runtime.temporal-uri} 兜底自建”双场景下的真实行为。
 */
class FlowTemporalContextWiringTest {

    /**
     * 场景 A：宿主已预注册 {@link WorkflowServiceStubs}/{@link WorkflowClient}/{@link ScheduleClient}
     * 与独立 {@link WorkerFactory} 时，即使同时配置了 {@code temporal.uri}，兜底工厂必须自动让位且零候选冲突，
     * 容器关闭时绝不关闭宿主连接或宿主工作工厂。
     */
    @Test
    void shouldReuseHostTemporalBeansWithoutConflictAndNeverShutdownHostConnections() {
        WorkflowServiceStubs hostStubs = mock(WorkflowServiceStubs.class);
        WorkflowClient hostWorkflowClient = mock(WorkflowClient.class);
        ScheduleClient hostScheduleClient = mock(ScheduleClient.class);
        WorkerFactory hostWorkerFactory = mock(WorkerFactory.class);

        ApplicationContext context = ApplicationContext.builder(
            Map.of(
                "temporal.uri", "127.0.0.1:7233",
                "flow.runtime.pulsar-enabled", false,
                "flow.runtime.consumers-enabled", false,
                "pulsar.consumer.enabled", false
            )
        ).build();
        context.registerSingleton(WorkflowServiceStubs.class, hostStubs);
        context.registerSingleton(WorkflowClient.class, hostWorkflowClient);
        context.registerSingleton(ScheduleClient.class, hostScheduleClient);
        context.registerSingleton(WorkerFactory.class, hostWorkerFactory);
        context.start();

        try {
            assertThat(context.getBean(WorkflowServiceStubs.class)).isSameAs(hostStubs);
            assertThat(context.getBean(WorkflowClient.class)).isSameAs(hostWorkflowClient);
            assertThat(context.getBean(ScheduleClient.class)).isSameAs(hostScheduleClient);
            assertThat(context.getBean(WorkerFactory.class)).isSameAs(hostWorkerFactory);
            assertThat(context.getBean(FlowTimerPort.class)).isInstanceOf(TemporalFlowTimerPort.class);
            FlowTemporalClientFactory clientFactory = context.getBean(FlowTemporalClientFactory.class);
            assertThat(clientFactory.hasOwnedServiceStubs()).isFalse();
        } finally {
            context.close();
        }

        verify(hostStubs, never()).shutdown();
        verify(hostStubs, never()).shutdownNow();
        verify(hostWorkerFactory, never()).shutdown();
        verify(hostWorkerFactory, never()).shutdownNow();
    }

    /**
     * 场景 B：无宿主 Bean 且仅配置 {@code flow.runtime.temporal-uri}（未配置 {@code temporal.uri}）时，
     * 兜底工厂应通过 {@code TemporalUriPresentCondition} 正常装配标准 Temporal 客户端与 {@link FlowTimerPort}，
     * 且不会向容器暴露多余的全局 {@link WorkerFactory} Bean。
     */
    @Test
    void shouldCreateFallbackBeansWhenOnlyFlowRuntimeTemporalUriConfigured() {
        ApplicationContext context = ApplicationContext.run(
            Map.of(
                "flow.runtime.temporal-uri", "127.0.0.1:7233",
                "flow.runtime.temporal-namespace", "flow-ns",
                "flow.runtime.pulsar-enabled", false,
                "flow.runtime.consumers-enabled", false,
                "pulsar.consumer.enabled", false
            )
        );
        try {
            WorkflowServiceStubs stubs = context.getBean(WorkflowServiceStubs.class);
            WorkflowClient workflowClient = context.getBean(WorkflowClient.class);
            ScheduleClient scheduleClient = context.getBean(ScheduleClient.class);
            FlowTimerPort timerPort = context.getBean(FlowTimerPort.class);
            FlowTemporalClientFactory clientFactory = context.getBean(FlowTemporalClientFactory.class);

            assertThat(stubs).isNotNull();
            assertThat(workflowClient.getOptions().getNamespace()).isEqualTo("flow-ns");
            assertThat(scheduleClient).isNotNull();
            assertThat(timerPort).isInstanceOf(TemporalFlowTimerPort.class);
            assertThat(clientFactory.hasOwnedServiceStubs()).isTrue();
            assertThat(context.containsBean(WorkerFactory.class)).isFalse();
        } finally {
            context.close();
        }
    }
}
