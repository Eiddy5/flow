package org.flow.jdbc;

import java.util.Objects;

import io.micronaut.configuration.jdbc.hikari.DatasourceConfiguration;
import io.micronaut.context.env.Environment;
import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.NonNull;

/**
 * Raises HikariCP's default maximum pool size (10) to a value better suited to the JDBC queue,
 * which polls with one dedicated thread per queue type/routing key and can hold a connection for
 * the duration of message processing. Only applies when the user has not explicitly configured
 * {@code datasources.flow.maximum-pool-size} themselves. Other application datasources are
 * left unchanged, and this listener never creates a datasource.
 * <p>
 * Also, default the idle size to half that value as otherwise HikariCP will use the maximum-pool-size.
 * <p>
 * To balance performance with resource usage, we raise the default to {@link #DEFAULT_MAXIMUM_POOL_SIZE}.
 */
@Singleton
public class DatasourcePoolSizeDefaulter implements BeanCreatedEventListener<DatasourceConfiguration> {
    private static final int DEFAULT_MAXIMUM_POOL_SIZE = 20;

    private final Environment environment;

    /**
     * 保存应用环境配置引用，用于判断宿主是否显式配置了连接池上限。
     *
     * @param environment 应用配置环境；不能为 {@code null}
     */
    @Inject
    public DatasourcePoolSizeDefaulter(Environment environment) {
        this.environment = Objects.requireNonNull(environment);
    }

    /**
     * 仅为具名 {@code flow} 数据源补充默认连接池上限和最小空闲连接数，保留宿主显式配置并忽略其他数据源。
     *
     * @param event 数据源配置创建事件；不能为 {@code null}
     * @return 处理后的同一个数据源配置实例
     */
    @Override
    public @NonNull DatasourceConfiguration onCreated(BeanCreatedEvent<DatasourceConfiguration> event) {
        DatasourceConfiguration configuration = event.getBean();
        if (!"flow".equals(configuration.getName())) {
            return configuration;
        }

        if (!environment.containsProperty("datasources." + configuration.getName() + ".maximum-pool-size")) {
            configuration.setMaximumPoolSize(DEFAULT_MAXIMUM_POOL_SIZE);

            if (!environment.containsProperty("datasources." + configuration.getName() + ".minimum-idle")) {
                configuration.setMinimumIdle(DEFAULT_MAXIMUM_POOL_SIZE / 2);
            }
        }

        return configuration;
    }
}
