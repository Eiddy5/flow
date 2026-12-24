package org.flow.jdbc;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.ApplicationContextBuilder;
import io.micronaut.context.env.Environment;
import io.micronaut.context.env.EnvironmentPropertySource;
import io.micronaut.context.env.MapPropertySource;
import io.micronaut.context.env.PropertySource;
import io.micronaut.context.env.SystemPropertiesPropertySource;
import io.micronaut.context.env.yaml.YamlPropertySourceLoader;
import org.junit.jupiter.api.Test;
import org.junitpioneer.jupiter.SetSystemProperty;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlowDatabaseContextConfigurerTest {
    private static final String SEND_EVENT = "jooq.send-event";
    private static final String DATABASE_LISTENER = "table.db-change.listeners.pulsar.enabled";
    private static final String DB_CHANGE_EXCLUDE = "table.db-change.event.exclude";
    private static final String CONSUMERS = "pulsar.consumer.enabled";
    private static final String DEFAULT_SOURCE = "flow-jdbc-runtime-defaults";
    private static final List<String> EXPECTED_FLOW_TABLES = List.of("flows", "executions", "task_outputs", "triggers");

    /**
     * 验证 SPI 自动加载的默认配置关闭 DBChange 事件并排除 Flow 4 张核心表，且不再强制关闭 Pulsar 消费者。
     */
    @Test
    void loadsDefaultsAutomaticallyThroughTheContextConfigurerSpi() {
        try (ApplicationContext context = isolatedBuilder().build()) {
            Environment environment = context.getEnvironment().start();
            assertFalse(context.isRunning(), "Loading configuration must not start database or messaging beans.");
            assertFlags(environment, false);
            assertEquals(EXPECTED_FLOW_TABLES, environment.getRequiredProperty(DB_CHANGE_EXCLUDE, List.class));
            assertFalse(environment.containsProperty(CONSUMERS),
                "FlowDatabaseContextConfigurer must not override pulsar.consumer.enabled.");
            List<PropertySource> defaults = environment.getPropertySources().stream()
                .filter(source -> DEFAULT_SOURCE.equals(source.getName())).toList();
            assertEquals(1, defaults.size());
            assertEquals(Integer.MIN_VALUE, defaults.getFirst().getOrder());
        }
    }

    /**
     * 验证宿主 YAML 配置可以覆盖默认 DBChange 开关和排除表列表。
     */
    @Test
    void hostYamlOverridesTheRuntimeDefaultsAtTheYamlLoaderOrder() throws Exception {
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        String yaml = """
            jooq:
              send-event: true
            table:
              db-change:
                listeners:
                  pulsar:
                    enabled: true
                event:
                  exclude:
                    - custom_audit
            """;
        try (ByteArrayInputStream input = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))) {
            PropertySource source = PropertySource.of("host-yaml", loader.read("host-yaml", input), loader.getOrder());
            assertOverridesWithoutStartingBeans(source);
            try (ApplicationContext context = isolatedBuilder().propertySources(source).build()) {
                Environment environment = context.getEnvironment().start();
                assertEquals(List.of("custom_audit"), environment.getRequiredProperty(DB_CHANGE_EXCLUDE, List.class));
            }
        }
    }

    /**
     * 验证系统属性优先级高于 SPI 默认配置。
     */
    @Test
    @SetSystemProperty(key = SEND_EVENT, value = "true")
    @SetSystemProperty(key = DATABASE_LISTENER, value = "true")
    void actualSystemPropertiesOverrideTheRuntimeDefaults() {
        assertOverridesWithoutStartingBeans(new SystemPropertiesPropertySource());
    }

    /**
     * 验证环境变量优先级高于 SPI 默认配置。
     */
    @Test
    void environmentVariableNamesOverrideAtTheNativeEnvironmentOrder() {
        MapPropertySource source = new MapPropertySource("host-env", Map.of(
            "JOOQ_SEND_EVENT", "true",
            "TABLE_DB_CHANGE_LISTENERS_PULSAR_ENABLED", "true"
        )) {
            @Override
            public int getOrder() {
                return EnvironmentPropertySource.POSITION;
            }

            @Override
            public PropertyConvention getConvention() {
                return PropertyConvention.ENVIRONMENT_VARIABLE;
            }
        };
        assertOverridesWithoutStartingBeans(source);
    }

    /**
     * 验证通过构建器显式传入的属性可以覆盖默认配置。
     */
    @Test
    void explicitBuilderPropertiesOverrideTheRuntimeDefaults() {
        try (ApplicationContext context = isolatedBuilder().properties(flags(true)).build()) {
            Environment environment = context.getEnvironment().start();
            assertFlags(environment, true);
            assertEquals(EXPECTED_FLOW_TABLES, environment.getRequiredProperty(DB_CHANGE_EXCLUDE, List.class));
            assertFalse(context.isRunning());
        }
    }

    /**
     * 构造隔离外部环境与测试资源的 {@link ApplicationContextBuilder}。
     *
     * @return 关闭默认外部属性源的上下文构造器
     */
    private ApplicationContextBuilder isolatedBuilder() {
        return ApplicationContext.builder()
            .deduceEnvironment(false)
            .environmentPropertySource(false)
            .enableDefaultPropertySources(false);
    }

    /**
     * 校验给定属性源能够覆盖默认 DBChange 开关且不会启动容器内 Bean。
     *
     * @param source 待验证的高优先级属性源；不能为 {@code null}
     */
    private void assertOverridesWithoutStartingBeans(PropertySource source) {
        try (ApplicationContext context = isolatedBuilder().propertySources(source).build()) {
            assertFlags(context.getEnvironment().start(), true);
            assertFalse(context.isRunning());
            assertTrue(context.getEnvironment().getPropertySources().stream()
                .anyMatch(propertySource -> DEFAULT_SOURCE.equals(propertySource.getName())),
                "The host overrides must coexist with the SPI-provided defaults.");
        }
    }

    /**
     * 断言指定环境中的 DBChange 布尔开关与预期一致。
     *
     * @param environment 已启动的 Micronaut 环境；不能为 {@code null}
     * @param expected 预期布尔值
     */
    private void assertFlags(Environment environment, boolean expected) {
        flags(expected).forEach((key, value) ->
            assertEquals(value, environment.getRequiredProperty(key, Boolean.class), key));
    }

    /**
     * 构造 DBChange 开关的键值对映射。
     *
     * @param enabled 开关目标布尔值
     * @return 包含 {@code jooq.send-event} 与 {@code table.db-change.listeners.pulsar.enabled} 的不可变映射
     */
    private Map<String, Object> flags(boolean enabled) {
        return Map.of(SEND_EVENT, enabled, DATABASE_LISTENER, enabled);
    }
}
