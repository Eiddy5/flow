package org.flow.core.runners;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;

import org.flow.core.contexts.FlowContext;
import org.flow.core.jdbc.postgres.PostgresSchema;
import org.flow.core.models.ServerType;
import org.flow.core.repositories.FlowRepositoryInterface;
import org.flow.core.services.ExecutionService;
import org.flow.core.services.FlowService;
import org.flow.core.services.PluginService;
import org.flow.core.storages.NoopStorage;
import org.flow.core.storages.StorageInterface;
import org.junit.jupiter.api.Test;
import org.paas.common.util.StringUtil;

import io.micronaut.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证零 {@code flow.*} 业务配置下的内嵌启动与未配数据源时的安全隔离。
 */
class FlowEngineZeroConfigTest {

    /**
     * 验证仅配置 {@code datasources.flow}（不含任何 {@code flow.*} 配置项）且表结构已预先就绪时，
     * 容器自动装配所有核心服务、默认 {@link NoopStorage}，并自动启动 {@link FlowEngine}。
     *
     * @throws Exception 预建测试 schema 或连接测试数据库失败时抛出
     */
    @Test
    void startsEngineWithOnlyFlowDatasourceConfigured() throws Exception {
        String url = System.getenv().getOrDefault("FLOW_UPSTREAM_TEST_URL", "jdbc:postgresql://localhost:5432/flow_unit");
        String username = System.getenv().getOrDefault("FLOW_UPSTREAM_TEST_USER", "flow");
        String password = System.getenv().getOrDefault("FLOW_UPSTREAM_TEST_PASSWORD", "flow");
        String schema = "zero_cfg_" + StringUtil.newId().toLowerCase();

        // 模拟业务侧在应用启动前通过统一 SQL 预先完成建表。
        try (ApplicationContext setupContext = ApplicationContext.builder()
            .deduceEnvironment(false)
            .properties(Map.of(
                "datasources.flow.url", url,
                "datasources.flow.username", username,
                "datasources.flow.password", password,
                "datasources.flow.schema", schema,
                "flow.engine.auto-start", false
            ))
            .start()) {
            assertThat(setupContext.getBean(FlowEngine.class).isRunning()).isFalse();
            setupContext.getBean(PostgresSchema.class).initialize();
        }

        try {
            // 仅传入 datasources.flow.*，不传任何 flow.* 配置项。
            try (ApplicationContext hostContext = ApplicationContext.builder()
                .deduceEnvironment(false)
                .properties(Map.of(
                    "datasources.flow.url", url,
                    "datasources.flow.username", username,
                    "datasources.flow.password", password,
                    "datasources.flow.schema", schema
                ))
                .start()) {
                FlowEngine engine = hostContext.getBean(FlowEngine.class);
                assertThat(engine.isRunning()).isTrue();
                assertThat(hostContext.getBean(StorageInterface.class)).isInstanceOf(NoopStorage.class);
                assertThat(hostContext.getBean(FlowService.class)).isNotNull();
                assertThat(hostContext.getBean(ExecutionService.class)).isNotNull();
                assertThat(hostContext.getBean(PluginService.class).plugins()).isNotEmpty();
                assertThat(FlowContext.getContext().getServerType()).isEqualTo(ServerType.STANDALONE);
            }
        } finally {
            try (Connection connection = DriverManager.getConnection(url, username, password);
                 Statement statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
            }
        }
    }

    /**
     * 验证未配置 {@code datasources.flow.url} 时，不装配数据库仓储和 {@link FlowEngine}，
     * 仅保留轻量的插件查询与默认存储能力。
     */
    @Test
    void skipsEngineAndDatabaseBeansWhenFlowDatasourceNotConfigured() {
        try (ApplicationContext lightContext = ApplicationContext.builder().deduceEnvironment(false).start()) {
            assertThat(lightContext.containsBean(FlowEngine.class)).isFalse();
            assertThat(lightContext.containsBean(FlowEngineAutoStarter.class)).isFalse();
            assertThat(lightContext.containsBean(FlowRepositoryInterface.class)).isFalse();
            assertThat(lightContext.getBean(StorageInterface.class)).isInstanceOf(NoopStorage.class);
            assertThat(lightContext.getBean(PluginService.class).plugins()).isNotEmpty();
        }
    }
}
