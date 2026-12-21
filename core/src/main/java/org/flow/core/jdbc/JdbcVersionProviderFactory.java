package org.flow.core.jdbc;

import org.flow.core.services.BackendVersionProvider;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JooqDSLContextWrapper;
import io.micronaut.context.annotation.Factory;
import jakarta.inject.Named;
import jakarta.inject.Singleton;

/**
 * 创建 PostgreSQL 仓储后端的版本提供者。
 */
@Factory
public class JdbcVersionProviderFactory {

    /**
     * 创建按需读取并缓存 PostgreSQL 版本的仓储版本提供者。
     *
     * @param dslContextWrapper 提供数据库事务上下文的包装器；不能为 {@code null}
     * @return 仓储后端版本提供者
     */
    @Singleton
    @Named("jdbcRepositoryVersionProvider")
    @FlowDatasourceEnabled
    public BackendVersionProvider jdbcRepositoryVersionProvider(JooqDSLContextWrapper dslContextWrapper) {
        return new JdbcBackendVersionProvider(dslContextWrapper, "postgres", BackendVersionProvider.Category.REPOSITORY);
    }
}
