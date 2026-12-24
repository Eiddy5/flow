package org.flow.core.jdbc.postgres;

import java.util.Set;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.flow.gen.flow.DefaultSchema;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.Table;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import io.micronaut.context.annotation.Property;
import io.micronaut.data.connection.jdbc.advice.DelegatingDataSource;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import jakarta.inject.Named;

import static org.assertj.core.api.Assertions.assertThat;

@MicronautTest(transactional = false, rebuildContext = true)
@Property(name = "flow.test.initialize-schema", value = "false")
@EnabledIfEnvironmentVariable(named = "FLOW_UPSTREAM_TEST_URL", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/flow_unit")
class PostgresSchemaTest {
    private static final Set<String> EXPECTED_TABLES = Set.of(
        "queues", "flows", "executions", "triggers", "multipleconditions", "executordelayed",
        "settings", "service_instance", "worker_job_running", "locks", "task_outputs", "execution_outputs"
    );

    @Inject
    PostgresSchema schema;

    @Inject
    @Named("flow")
    DataSource dataSource;

    @Test
    @Property(name = "datasources.flow.schema", value = "test_fresh_${random.uuid}")
    void initializesExactlyTheRuntimeTablesAndPreservesDataOnRepeat() throws Exception {
        DSLContext sql = DSL.using(DelegatingDataSource.unwrapDataSource(dataSource), SQLDialect.POSTGRES);
        assertThat(tables(sql)).isEmpty();

        schema.initialize();

        assertThat(tables(sql)).isEqualTo(EXPECTED_TABLES);
        assertThat(customEnums(sql)).isEmpty();
        assertThat(customFunctions(sql)).isEmpty();
        assertThat(DefaultSchema.DEFAULT_SCHEMA.getTables()).extracting(Table::getName)
            .containsExactlyInAnyOrderElementsOf(EXPECTED_TABLES);
        sql.execute("INSERT INTO settings (key, value) VALUES ('existing', '{\"value\":true}')");

        schema.initialize();

        assertThat(tables(sql)).isEqualTo(EXPECTED_TABLES);
        assertThat(sql.fetchSingle("SELECT value->>'value' FROM settings WHERE key = 'existing'").get(0, String.class)).isEqualTo("true");
    }

    /**
     * 校验锁表在保留超长业务标识宽度的同时，能通过 JSONB 生成列正确提取类别、标识与持有者。
     *
     * @throws Exception 当 schema 初始化或数据库查询失败时抛出
     */
    @Test
    @Property(name = "datasources.flow.schema", value = "test_schema_locks_${random.uuid}")
    void createsLockColumnsWithTheRuntimeWidth() throws Exception {
        schema.initialize();
        DSLContext sql = DSL.using(DelegatingDataSource.unwrapDataSource(dataSource), SQLDialect.POSTGRES);
        String longId = "a".repeat(480);
        sql.execute("""
            INSERT INTO locks (key, value) VALUES
                (?, jsonb_build_object('category', 'lease', 'id', ?, 'owner', 'worker'))
            """, longId, longId);

        var lease = sql.fetchSingle("SELECT category, id, owner FROM locks WHERE key = ?", longId);
        assertThat(lease.get("category", String.class)).isEqualTo("lease");
        assertThat(lease.get("id", String.class)).isEqualTo(longId);
        assertThat(lease.get("owner", String.class)).isEqualTo("worker");
    }

    /**
     * 查询当前 PostgreSQL schema 下的全部用户表名称。
     *
     * @param sql 绑定到测试数据源的 jOOQ 上下文；不能为 {@code null}
     * @return 当前 schema 内的表名集合
     */
    private Set<String> tables(DSLContext sql) {
        return sql.fetch("SELECT tablename FROM pg_tables WHERE schemaname = current_schema()")
            .stream().map(row -> row.get(0, String.class)).collect(Collectors.toSet());
    }

    /**
     * 查询当前 PostgreSQL schema 下定义的自定义枚举类型名称。
     *
     * @param sql 绑定到测试数据源的 jOOQ 上下文；不能为 {@code null}
     * @return 自定义枚举类型名称集合
     */
    private Set<String> customEnums(DSLContext sql) {
        return sql.fetch("""
            SELECT t.typname
            FROM pg_type t
            JOIN pg_namespace n ON n.oid = t.typnamespace
            WHERE n.nspname = current_schema() AND t.typtype = 'e'
            """).stream().map(row -> row.get(0, String.class)).collect(Collectors.toSet());
    }

    /**
     * 查询当前 PostgreSQL schema 下定义的自定义函数名称。
     *
     * @param sql 绑定到测试数据源的 jOOQ 上下文；不能为 {@code null}
     * @return 自定义函数名称集合
     */
    private Set<String> customFunctions(DSLContext sql) {
        return sql.fetch("""
            SELECT p.proname
            FROM pg_proc p
            JOIN pg_namespace n ON n.oid = p.pronamespace
            WHERE n.nspname = current_schema()
            """).stream().map(row -> row.get(0, String.class)).collect(Collectors.toSet());
    }
}
