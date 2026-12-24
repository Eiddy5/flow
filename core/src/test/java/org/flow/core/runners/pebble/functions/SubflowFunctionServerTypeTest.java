package org.flow.core.runners.pebble.functions;

import java.util.Map;

import org.junit.jupiter.api.Test;

import org.flow.core.runners.pebble.Extension;

import io.micronaut.context.ApplicationContext;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 验证 {@code subflow()} 函数按 {@code datasources.flow.url} 条件装配：
 * 配置数据源时自动注册，未配置数据源时跳过且 {@link Extension#getFunctions()} 不抛异常。
 */
@MicronautTest
class SubflowFunctionServerTypeTest {
    @Inject
    private ApplicationContext applicationContext;

    /**
     * 验证测试容器配置了 {@code datasources.flow.url} 时自动注册 {@link SubflowFunction}。
     */
    @Test
    void shouldRegisterSubflowFunctionWhenFlowDatasourceConfigured() {
        assertThat(applicationContext.containsBean(SubflowFunction.class)).isTrue();
        assertThat(applicationContext.getBean(Extension.class).getFunctions()).containsKey(SubflowFunction.NAME);
    }

    /**
     * 验证未配置 {@code datasources.flow.url} 的容器跳过 {@link SubflowFunction} 且不影响 Pebble 扩展加载。
     */
    @Test
    void shouldSkipSubflowFunctionWhenFlowDatasourceMissing() {
        try (ApplicationContext withoutDatasource = ApplicationContext.builder()
            .properties(Map.of("pulsar.consumer.enabled", false))
            .deduceEnvironment(false)
            .start()) {
            assertThat(withoutDatasource.containsBean(SubflowFunction.class)).isFalse();
            assertThatCode(() -> assertThat(withoutDatasource.getBean(Extension.class).getFunctions())
                .doesNotContainKey(SubflowFunction.NAME))
                .doesNotThrowAnyException();
        }
    }
}
