package org.flow.core.jdbc.postgres;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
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

/**
 * 验证 4 表 PostgreSQL 基线建表脚本、19 个索引、{@code fillfactor = 75} 物理参数与重复初始化幂等性。
 */
@MicronautTest(transactional = false, rebuildContext = true)
@Property(name = "flow.test.initialize-schema", value = "false")
@EnabledIfEnvironmentVariable(named = "FLOW_UPSTREAM_TEST_URL", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/flow_unit")
class PostgresSchemaTest {
    private static Set<String> expectedTables = Set.of(
        "flows",
        "executions",
        "task_outputs",
        "triggers"
    );

    private static Set<String> expectedIndexes = Set.of(
        "flows_pkey",
        "uq_flows_tenant_id_revision",
        "idx_flows_latest_published",
        "executions_pkey",
        "uq_executions_tenant_id",
        "idx_executions_active_for_flow",
        "idx_executions_queued_for_flow",
        "idx_executions_parent",
        "idx_executions_pending_actions",
        "idx_executions_tenant_flow_start",
        "idx_executions_end_date",
        "task_outputs_pkey",
        "uq_task_outputs_receipt",
        "idx_task_outputs_exec_task_attempt",
        "idx_task_outputs_exec",
        "triggers_pkey",
        "uq_triggers_identity",
        "idx_triggers_config_active",
        "idx_triggers_window_expire"
    );

    @Inject
    PostgresSchema schema;

    @Inject
    @Named("flow")
    DataSource dataSource;

    /**
     * 校验初始化精确生成 4 张运行时表、19 个索引、零自定义枚举/函数及 {@code executions} 的 {@code fillfactor=75}，
     * 且重复执行初始化时保留既有表数据。
     *
     * @throws Exception 当数据库初始化或查询失败时抛出
     */
    @Test
    @Property(name = "datasources.flow.schema", value = "test_fresh_${random.uuid}")
    void initializesExactlyFourTablesAndNineteenIndexesAndPreservesDataOnRepeat() throws Exception {
        DSLContext sql = DSL.using(DelegatingDataSource.unwrapDataSource(dataSource), SQLDialect.POSTGRES);
        assertThat(tables(sql)).isEmpty();

        schema.initialize();

        assertThat(tables(sql)).isEqualTo(expectedTables);
        assertThat(indexes(sql)).isEqualTo(expectedIndexes);
        assertThat(indexes(sql)).hasSize(19);
        assertThat(customEnums(sql)).isEmpty();
        assertThat(customFunctions(sql)).isEmpty();
        assertThat(executionsRelOptions(sql)).contains("fillfactor=75");
        assertThat(DefaultSchema.DEFAULT_SCHEMA.getTables()).extracting(Table::getName)
            .containsExactlyInAnyOrderElementsOf(expectedTables);

        sql.execute("""
            INSERT INTO flows (key, tenant_id, id, revision, value, source_code, draft, disabled, deleted, updated_at)
            VALUES ('t1_f1_1', 't1', 'f1', 1, '{}'::jsonb, 'id: f1', false, false, false, 1700000000000)
            """);

        schema.initialize();

        assertThat(tables(sql)).isEqualTo(expectedTables);
        assertThat(indexes(sql)).isEqualTo(expectedIndexes);
        assertThat(sql.fetchSingle("SELECT source_code FROM flows WHERE key = 't1_f1_1'").get(0, String.class))
            .isEqualTo("id: f1");
    }

    /**
     * 校验在默认 {@code public} schema 上直接执行 {@code tables.sql} 时自动落入 {@code flow} schema，
     * 不向 {@code public} 写入任何运行时表。
     *
     * @throws Exception 当读取或执行 SQL 脚本失败时抛出
     */
    @Test
    @Property(name = "datasources.flow.schema", value = "test_public_guard_${random.uuid}")
    void defaultsToFlowSchemaWhenExecutedDirectlyOnPublic() throws Exception {
        String tablesSql;
        try (InputStream input = PostgresSchema.class.getResourceAsStream("/db/postgres/tables.sql")) {
            assertThat(input).isNotNull();
            tablesSql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }

        try (Connection connection = DelegatingDataSource.unwrapDataSource(dataSource).getConnection();
             Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            try {
                statement.execute("SET LOCAL search_path TO public");
                statement.execute(tablesSql);

                DSLContext sql = DSL.using(connection, SQLDialect.POSTGRES);
                assertThat(tablesInSchema(sql, "flow")).isEqualTo(expectedTables);
                assertThat(tablesInSchema(sql, "public")).doesNotContainAnyElementsOf(expectedTables);
            } finally {
                connection.rollback();
            }
        }
    }

    /**
     * 查询指定 PostgreSQL schema 下的全部用户表名称。
     *
     * @param sql 绑定到测试数据源的 jOOQ 上下文；不能为 {@code null}
     * @param schemaName 目标 schema 名称；不能为 {@code null}
     * @return 指定 schema 内的表名集合
     */
    private Set<String> tablesInSchema(DSLContext sql, String schemaName) {
        return sql.fetch("SELECT tablename FROM pg_tables WHERE schemaname = ?", schemaName)
            .stream().map(row -> row.get(0, String.class)).collect(Collectors.toSet());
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
     * 查询当前 PostgreSQL schema 下的全部索引名称（含主键索引与二级/部分索引）。
     *
     * @param sql 绑定到测试数据源的 jOOQ 上下文；不能为 {@code null}
     * @return 当前 schema 内的索引名集合
     */
    private Set<String> indexes(DSLContext sql) {
        return sql.fetch("SELECT indexname FROM pg_indexes WHERE schemaname = current_schema()")
            .stream().map(row -> row.get(0, String.class)).collect(Collectors.toSet());
    }

    /**
     * 查询当前 schema 中 {@code executions} 表的物理存储参数数组文本。
     *
     * @param sql 绑定到测试数据源的 jOOQ 上下文；不能为 {@code null}
     * @return {@code pg_class.reloptions} 字符串表示
     */
    private String executionsRelOptions(DSLContext sql) {
        String options = sql.fetchSingle("""
            SELECT COALESCE(array_to_string(c.reloptions, ','), '')
            FROM pg_class c
            JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = current_schema() AND c.relname = 'executions'
            """).get(0, String.class);
        return options == null ? "" : options;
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
