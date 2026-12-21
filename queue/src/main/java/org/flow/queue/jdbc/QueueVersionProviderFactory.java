package org.flow.queue.jdbc;

import org.flow.core.jdbc.JdbcBackendVersionProvider;
import org.flow.core.services.BackendVersionProvider;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JooqDSLContextWrapper;
import io.micronaut.context.annotation.Factory;
import jakarta.inject.Named;
import jakarta.inject.Singleton;

/**
 * 创建 PostgreSQL 队列后端的版本提供者。
 */
@Factory
public class QueueVersionProviderFactory {
    /**
     * 创建按需读取并缓存 PostgreSQL 版本的队列版本提供者。
     *
     * @param dslContextWrapper 提供数据库事务上下文的包装器；不能为 {@code null}
     * @return 队列后端版本提供者
     */
    @Singleton
    @Named("jdbcQueueVersionProvider")
    @FlowDatasourceEnabled
    public BackendVersionProvider jdbcQueueVersionProvider(JooqDSLContextWrapper dslContextWrapper) {
        return new JdbcBackendVersionProvider(dslContextWrapper, "postgres", BackendVersionProvider.Category.QUEUE);
    }
}
