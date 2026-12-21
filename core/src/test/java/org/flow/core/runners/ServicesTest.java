package org.flow.core.runners;

import org.junit.jupiter.api.Test;

import org.flow.core.repositories.FlowRepositoryInterface;

import io.micronaut.context.ApplicationContext;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;

import static org.assertj.core.api.Assertions.assertThat;

@MicronautTest
class ServicesTest {
    @Inject
    private ApplicationContext applicationContext;

    /**
     * 验证内嵌模式下 {@link Services} 可以正常解析核心服务及附加 Bean。
     */
    @Test
    void shouldReturnBeans() {
        var services = new Services(applicationContext);

        assertThat(services.observationRegistry()).isPresent();
        assertThat(services.taskLogLineMatcher()).isNotNull();
        assertThat(services.tracerFactory()).isNotNull();
        assertThat(services.uriProvider()).isNotNull();
        assertThat(services.jsonSchemaGenerator()).isNotNull();
        assertThat(services.additionalService(FlowRepositoryInterface.class)).isNotNull();
    }
}