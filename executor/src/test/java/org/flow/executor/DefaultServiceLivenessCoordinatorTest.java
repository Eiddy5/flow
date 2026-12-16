package org.flow.executor;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.flow.core.executor.WorkerJobRunningStateStore;
import org.flow.core.killswitch.KillSwitchService;
import org.flow.core.metrics.MetricRegistry;
import org.flow.core.queues.KeyedDispatchQueueInterface;
import org.flow.core.repositories.ServiceInstanceRepositoryInterface;
import org.flow.core.runners.WorkerJobEvent;
import org.flow.core.scheduler.queue.TriggerEventQueue;
import org.flow.core.scheduler.vnodes.VNodeController;
import org.flow.core.server.ServerConfig;
import org.flow.core.server.ServiceLivenessStore;
import org.flow.core.server.ServiceLivenessUpdater;
import org.flow.core.server.ServiceRegistry;
import org.flow.core.server.WorkerTaskRestartStrategy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.scheduling.annotation.Scheduled;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultServiceLivenessCoordinatorTest {

    /**
     * 验证当 {@link ServerConfig} 仅配置清理调度间隔而省略 {@code retention} 时，
     * 调用 {@link DefaultServiceLivenessCoordinator#purgeEmptyInstances()} 不会抛出空指针异常，
     * 并使用默认的 30 天保留时长计算清理截止时间。
     */
    @Test
    void shouldPurgeWithDefaultRetentionWhenRetentionPropertyIsOmitted() {
        try (
            ApplicationContext context = ApplicationContext.builder()
                .deduceEnvironment(false)
                .properties(
                    Map.of(
                        "flow.server.service.purge.initial-delay", "PT1H",
                        "flow.server.service.purge.fixed-delay", "P1D"
                    )
                )
                .start()
        ) {
            ServerConfig serverConfig = context.getBean(ServerConfig.class);
            ServiceInstanceRepositoryInterface repository = mock(ServiceInstanceRepositoryInterface.class);
            when(repository.purgeEmptyInstances(any())).thenReturn(3);

            DefaultServiceLivenessCoordinator coordinator = createCoordinator(repository, serverConfig);

            Instant before = Instant.now();
            coordinator.purgeEmptyInstances();
            Instant after = Instant.now();

            ArgumentCaptor<Instant> untilCaptor = ArgumentCaptor.forClass(Instant.class);
            verify(repository).purgeEmptyInstances(untilCaptor.capture());
            assertThat(untilCaptor.getValue())
                .isBetween(before.minus(Duration.ofDays(30)), after.minus(Duration.ofDays(30)));
        }
    }

    /**
     * 验证当 {@link ServerConfig#service()} 为 {@code null} 时，
     * {@link DefaultServiceLivenessCoordinator#purgeEmptyInstances()} 仍回退到默认 30 天保留时长。
     */
    @Test
    void shouldPurgeWithDefaultRetentionWhenServiceSectionIsNull() {
        ServerConfig serverConfig = new ServerConfig(
            Duration.ofMinutes(5),
            WorkerTaskRestartStrategy.AFTER_TERMINATION_GRACE_PERIOD,
            new ServerConfig.Liveness(true, Duration.ofSeconds(5), Duration.ofSeconds(45), Duration.ofSeconds(45), Duration.ofSeconds(3)),
            null,
            null,
            null
        );
        ServiceInstanceRepositoryInterface repository = mock(ServiceInstanceRepositoryInterface.class);
        DefaultServiceLivenessCoordinator coordinator = createCoordinator(repository, serverConfig);

        Instant before = Instant.now();
        coordinator.purgeEmptyInstances();
        Instant after = Instant.now();

        ArgumentCaptor<Instant> untilCaptor = ArgumentCaptor.forClass(Instant.class);
        verify(repository).purgeEmptyInstances(untilCaptor.capture());
        assertThat(untilCaptor.getValue())
            .isBetween(before.minus(Duration.ofDays(30)), after.minus(Duration.ofDays(30)));
    }

    /**
     * 验证显式配置 {@code flow.server.service.purge.retention} 后，
     * {@link DefaultServiceLivenessCoordinator#purgeEmptyInstances()} 按配置值计算清理截止时间。
     */
    @Test
    void shouldPurgeWithConfiguredRetention() {
        try (
            ApplicationContext context = ApplicationContext.builder()
                .deduceEnvironment(false)
                .properties(Map.of("flow.server.service.purge.retention", "PT12H"))
                .start()
        ) {
            ServerConfig serverConfig = context.getBean(ServerConfig.class);
            ServiceInstanceRepositoryInterface repository = mock(ServiceInstanceRepositoryInterface.class);
            DefaultServiceLivenessCoordinator coordinator = createCoordinator(repository, serverConfig);

            Instant before = Instant.now();
            coordinator.purgeEmptyInstances();
            Instant after = Instant.now();

            ArgumentCaptor<Instant> untilCaptor = ArgumentCaptor.forClass(Instant.class);
            verify(repository).purgeEmptyInstances(untilCaptor.capture());
            assertThat(untilCaptor.getValue())
                .isBetween(before.minus(Duration.ofHours(12)), after.minus(Duration.ofHours(12)));
        }
    }

    /**
     * 验证 {@link DefaultServiceLivenessCoordinator#purgeEmptyInstances()} 的 {@link Scheduled} 注解
     * 为 {@code initial-delay} 和 {@code fixed-delay} 提供默认值，且仍可通过配置属性覆盖。
     *
     * @throws NoSuchMethodException 当目标定时方法不存在时抛出
     */
    @Test
    void shouldDeclareDefaultScheduleDelaysOnPurgeMethod() throws NoSuchMethodException {
        Method method = DefaultServiceLivenessCoordinator.class.getMethod("purgeEmptyInstances");
        Scheduled scheduled = method.getAnnotation(Scheduled.class);
        assertThat(scheduled).isNotNull();
        assertThat(scheduled.initialDelay()).isEqualTo("${flow.server.service.purge.initial-delay:PT1H}");
        assertThat(scheduled.fixedDelay()).isEqualTo("${flow.server.service.purge.fixed-delay:P1D}");
    }

    /**
     * 构造用于单元测试的 {@link DefaultServiceLivenessCoordinator} 实例，其余协作者使用 Mock 对象替代。
     *
     * @param repository 被验证的服务实例仓储 Mock，不能为 {@code null}
     * @param serverConfig 传入协调器的服务端配置，不能为 {@code null}
     * @return 新创建的 {@link DefaultServiceLivenessCoordinator} 实例
     */
    @SuppressWarnings("unchecked")
    private DefaultServiceLivenessCoordinator createCoordinator(
        ServiceInstanceRepositoryInterface repository,
        ServerConfig serverConfig
    ) {
        return new DefaultServiceLivenessCoordinator(
            mock(ServiceLivenessStore.class),
            mock(ServiceRegistry.class),
            mock(ServiceLivenessUpdater.class),
            repository,
            mock(KillSwitchService.class),
            mock(KeyedDispatchQueueInterface.class),
            mock(WorkerJobRunningStateStore.class),
            mock(ExecutionStateStore.class),
            mock(TriggerEventQueue.class),
            serverConfig,
            mock(MetricRegistry.class),
            mock(VNodeController.class),
            List.of()
        );
    }
}
