package org.flow.core.jdbc.postgres;

import java.io.IOException;
import java.sql.SQLException;

import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Order;
import io.micronaut.core.order.Ordered;
import org.flow.jdbc.FlowDatasourceEnabled;

@Context
@Order(Ordered.HIGHEST_PRECEDENCE)
@Requires(property = "flow.test.initialize-schema", value = "true")
@FlowDatasourceEnabled
class PostgresTestSchema {
    /**
     * 在测试容器启动初期初始化临时 PostgreSQL schema 表结构。
     *
     * @param schema 绑定到测试数据源的 schema 初始化组件；不能为 {@code null}
     * @throws IOException 加载建表 SQL 资源失败时抛出
     * @throws SQLException 执行 PostgreSQL DDL 失败时抛出
     */
    PostgresTestSchema(PostgresSchema schema) throws IOException, SQLException {
        schema.initialize();
    }
}
