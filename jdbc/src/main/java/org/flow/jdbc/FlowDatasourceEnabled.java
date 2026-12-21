package org.flow.jdbc;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import io.micronaut.context.annotation.Requires;

/**
 * 标记依赖具名 {@code flow} 数据源的组件。
 * <p>
 * 仅当配置了 {@code datasources.flow.url} 时才装配对应的 PostgreSQL 仓储、JDBC 队列、
 * 运行角色与后台协调组件，避免无数据源的轻量场景或单元测试触发数据库连接。
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.PACKAGE, ElementType.TYPE, ElementType.METHOD })
@Requires(property = "datasources.flow.url")
public @interface FlowDatasourceEnabled {
}
