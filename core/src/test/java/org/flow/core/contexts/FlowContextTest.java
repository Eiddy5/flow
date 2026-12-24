package org.flow.core.contexts;

import java.util.Map;

import org.junit.jupiter.api.Test;

import io.micronaut.context.ApplicationContext;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;

import static org.assertj.core.api.Assertions.assertThat;

@MicronautTest
class FlowContextTest {

    @Inject
    FlowContext context;

    @Test
    void shouldGetAllocatedCpuCores() {
        assertThat(context.getAllocatedCpuCores()).isEqualTo(Runtime.getRuntime().availableProcessors());
    }

    /**
     * 验证未启动 {@code FlowEngine} 时调用 {@link FlowContext#shutdown()} 绝不关闭宿主 {@link ApplicationContext}。
     */
    @Test
    void shouldKeepHostApplicationContextRunningOnShutdown() {
        try (ApplicationContext hostContext = ApplicationContext.builder()
            .properties(Map.of("pulsar.consumer.enabled", false))
            .deduceEnvironment(false)
            .start()) {
            FlowContext embedded = hostContext.getBean(FlowContext.class);
            embedded.shutdown();
            assertThat(hostContext.isRunning()).isTrue();
        }
    }
}
