package org.flow.jdbc;

import io.micronaut.context.ApplicationContextBuilder;
import io.micronaut.context.ApplicationContextConfigurer;
import io.micronaut.context.annotation.ContextConfigurer;
import io.micronaut.context.env.PropertySource;

import java.util.List;
import java.util.Map;

/**
 * 为 Flow 的 jOOQ/DBChange 集成注册最低优先级默认配置，避免未开启 DBChange 的场景强制依赖事件发送，
 * 并在宿主开启 DBChange 时默认排除 Flow 4 张核心表。不再覆盖 {@code pulsar.consumer.enabled}。
 */
@ContextConfigurer
public class FlowDatabaseContextConfigurer implements ApplicationContextConfigurer {
    private static final String DEFAULT_SOURCE_NAME = "flow-jdbc-runtime-defaults";
    private static final List<String> FLOW_TABLES = List.of("flows", "executions", "task_outputs", "triggers");

    /**
     * 向 {@link ApplicationContextBuilder} 追加最低优先级的 Flow 数据库事件默认配置；
     * 宿主 YAML、环境变量、系统属性和显式构造属性均可覆盖这些默认值。
     *
     * @param builder 待配置的应用上下文构造器；不能为 {@code null}
     */
    @Override
    public void configure(ApplicationContextBuilder builder) {
        builder.propertySources(PropertySource.of(DEFAULT_SOURCE_NAME, Map.of(
            "jooq.send-event", false,
            "table.db-change.listeners.pulsar.enabled", false,
            "table.db-change.event.exclude", FLOW_TABLES
        ), Integer.MIN_VALUE));
    }
}
