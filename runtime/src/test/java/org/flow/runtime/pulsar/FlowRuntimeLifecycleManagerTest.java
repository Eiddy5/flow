package org.flow.runtime.pulsar;

import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.persistence.OutboundDispatchCoordinator;
import org.flow.core.runtime.persistence.TriggerRepository;
import org.flow.runtime.config.FlowRuntimeProperties;
import org.flow.runtime.temporal.FlowTemporalClientFactory;
import org.flow.runtime.temporal.FlowTemporalWorkerRegistrar;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link FlowRuntimeLifecycleManager} 启动/统一优雅停机编排与 C2 滞留恢复/过期窗口清理调度单元测试。
 */
class FlowRuntimeLifecycleManagerTest {

    /**
     * 验证启停顺序：启动先启控制再启业务消费；停机严格遵循
     * 「Pulsar 消费者排空 → Temporal 私有 Worker 停机 → 自建 WorkflowServiceStubs 关闭」。
     */
    @Test
    void shouldStartAndShutdownInDeterministicDrainOrder() {
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        FlowAdvancePulsarConsumer advanceConsumer = mock(FlowAdvancePulsarConsumer.class);
        FlowTaskPulsarConsumer taskConsumer = mock(FlowTaskPulsarConsumer.class);
        FlowControlPulsarConsumer controlConsumer = mock(FlowControlPulsarConsumer.class);
        FlowCronSyncPulsarConsumer cronSyncConsumer = mock(FlowCronSyncPulsarConsumer.class);
        OutboundDispatchCoordinator coordinator = mock(OutboundDispatchCoordinator.class);
        TriggerRepository triggerRepository = mock(TriggerRepository.class);
        FlowTemporalWorkerRegistrar workerRegistrar = mock(FlowTemporalWorkerRegistrar.class);
        FlowTemporalClientFactory clientFactory = mock(FlowTemporalClientFactory.class);

        FlowRuntimeLifecycleManager manager = new FlowRuntimeLifecycleManager(
            properties,
            advanceConsumer,
            taskConsumer,
            controlConsumer,
            cronSyncConsumer,
            coordinator,
            triggerRepository,
            workerRegistrar,
            clientFactory,
            FlowClock.fixed(50_000L)
        );

        manager.start();
        manager.start();
        assertThat(manager.isStarted()).isTrue();

        InOrder startOrder = inOrder(controlConsumer, advanceConsumer, taskConsumer, cronSyncConsumer);
        startOrder.verify(controlConsumer).start();
        startOrder.verify(advanceConsumer).start();
        startOrder.verify(taskConsumer).start();
        startOrder.verify(cronSyncConsumer).start();

        manager.stop();
        assertThat(manager.isStarted()).isFalse();

        InOrder stopOrder = inOrder(
            taskConsumer,
            advanceConsumer,
            cronSyncConsumer,
            controlConsumer,
            workerRegistrar,
            clientFactory
        );
        stopOrder.verify(taskConsumer).stop();
        stopOrder.verify(advanceConsumer).stop();
        stopOrder.verify(cronSyncConsumer).stop();
        stopOrder.verify(controlConsumer).stop();
        stopOrder.verify(workerRegistrar).stop();
        stopOrder.verify(clientFactory).shutdownOwnedResources();
    }

    /**
     * 验证 {@code consumersEnabled=false} 时不会拉起任何消费者。
     */
    @Test
    void shouldSkipStartWhenConsumersDisabled() {
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        properties.setConsumersEnabled(false);

        FlowAdvancePulsarConsumer advanceConsumer = mock(FlowAdvancePulsarConsumer.class);
        FlowRuntimeLifecycleManager manager = new FlowRuntimeLifecycleManager(
            properties, advanceConsumer, null, null, null, null, FlowClock.fixed(50_000L)
        );

        manager.start();
        assertThat(manager.isStarted()).isFalse();
        verify(advanceConsumer, never()).start();
    }

    /**
     * 验证低频维护巡检同时执行 C2 滞留恢复与过期多条件窗口清理，且两者异常彼此隔离不中断调度。
     */
    @Test
    void maintenanceSweepShouldRecoverPendingActionsAndPurgeExpiredWindowsWithIsolation() {
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        properties.setPendingActionStaleThresholdMillis(10_000L);
        OutboundDispatchCoordinator coordinator = mock(OutboundDispatchCoordinator.class);
        TriggerRepository triggerRepository = mock(TriggerRepository.class);
        when(coordinator.recoverStalePendingActions(40_000L, OutboundDispatchCoordinator.DEFAULT_RECOVERY_BATCH_SIZE))
            .thenReturn(2);
        when(triggerRepository.deleteExpiredWindows(50_000L)).thenReturn(3);

        FlowRuntimeLifecycleManager manager = new FlowRuntimeLifecycleManager(
            properties, null, null, null, null, coordinator, triggerRepository, null, null, FlowClock.fixed(50_000L)
        );

        manager.runPendingActionRecoveryOnce();
        verify(coordinator).recoverStalePendingActions(40_000L, OutboundDispatchCoordinator.DEFAULT_RECOVERY_BATCH_SIZE);
        verify(triggerRepository).deleteExpiredWindows(50_000L);

        doThrow(new RuntimeException("db timeout"))
            .when(coordinator)
            .recoverStalePendingActions(40_000L, OutboundDispatchCoordinator.DEFAULT_RECOVERY_BATCH_SIZE);
        assertThatCode(manager::runPendingActionRecoveryOnce).doesNotThrowAnyException();
        verify(triggerRepository, org.mockito.Mockito.times(2)).deleteExpiredWindows(50_000L);
    }
}
