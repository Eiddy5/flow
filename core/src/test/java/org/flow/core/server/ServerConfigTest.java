package org.flow.core.server;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;

import org.flow.core.serializers.JacksonMapper;

import io.micronaut.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

class ServerConfigTest {

    /**
     * 验证仅配置 {@code initial-delay} 与 {@code fixed-delay} 而未配置 {@code retention} 时，
     * Micronaut 绑定后的 {@link ServerConfig.Service.Purge#retention()} 返回默认保留时长 30 天。
     */
    @Test
    void shouldUseDefaultPurgeRetentionWhenOmittedInConfiguration() {
        try (
            ApplicationContext context = ApplicationContext.builder()
                .deduceEnvironment(false)
                .properties(
                    Map.of(
                        "flow.server.service.purge.initial-delay", "PT1H",
                        "flow.server.service.purge.fixed-delay", "P1D"
                    )
                )
                .start()
        ) {
            ServerConfig config = context.getBean(ServerConfig.class);
            assertThat(config.service()).isNotNull();
            assertThat(config.service().purge()).isNotNull();
            assertThat(config.service().purge().retention()).isEqualTo(Duration.ofDays(30));
        }
    }

    /**
     * 验证显式配置 {@code flow.server.service.purge.retention} 时，
     * Micronaut 绑定结果会覆盖默认值并支持 ISO-8601 与简写时长格式。
     */
    @Test
    void shouldOverridePurgeRetentionFromConfiguration() {
        try (
            ApplicationContext context = ApplicationContext.builder()
                .deduceEnvironment(false)
                .properties(Map.of("flow.server.service.purge.retention", "P7D"))
                .start()
        ) {
            ServerConfig config = context.getBean(ServerConfig.class);
            assertThat(config.service()).isNotNull();
            assertThat(config.service().purge()).isNotNull();
            assertThat(config.service().purge().retention()).isEqualTo(Duration.ofDays(7));
        }

        try (
            ApplicationContext context = ApplicationContext.builder()
                .deduceEnvironment(false)
                .properties(Map.of("flow.server.service.purge.retention", "12h"))
                .start()
        ) {
            ServerConfig config = context.getBean(ServerConfig.class);
            assertThat(config.service()).isNotNull();
            assertThat(config.service().purge()).isNotNull();
            assertThat(config.service().purge().retention()).isEqualTo(Duration.ofHours(12));
        }
    }

    /**
     * 验证未配置任何 {@code flow.server.service.*} 属性时，{@link ServerConfig} 也能正常完成绑定，
     * 且在 {@link ServerConfig#service()} 与 {@link ServerConfig.Service#purge()} 非空时返回默认 30 天保留时长。
     */
    @Test
    void shouldBindCleanlyWhenNoPurgePropertiesConfigured() {
        try (
            ApplicationContext context = ApplicationContext.builder()
                .deduceEnvironment(false)
                .start()
        ) {
            ServerConfig config = context.getBean(ServerConfig.class);
            assertThat(config).isNotNull();
            if (config.service() != null && config.service().purge() != null) {
                assertThat(config.service().purge().retention()).isEqualTo(Duration.ofDays(30));
            }
        }
    }

    /**
     * 验证通过构造方法显式传入 {@code null} 时，{@link ServerConfig.Service.Purge#retention()}
     * 仍返回默认 30 天，且与 JSON 序列化反序列化兼容。
     *
     * @throws Exception 当 JSON 序列化或反序列化失败时抛出
     */
    @Test
    void shouldFallbackToDefaultRetentionWhenConstructedOrDeserializedWithNull() throws Exception {
        ServerConfig.Service.Purge purge = new ServerConfig.Service.Purge(null);
        assertThat(purge.retention()).isEqualTo(Duration.ofDays(30));

        ServerConfig deserialized = JacksonMapper.ofJson().readValue(
            "{\"terminationGracePeriod\":\"PT5M\",\"service\":{\"purge\":{\"retention\":null}}}",
            ServerConfig.class
        );
        assertThat(deserialized.service()).isNotNull();
        assertThat(deserialized.service().purge()).isNotNull();
        assertThat(deserialized.service().purge().retention()).isEqualTo(Duration.ofDays(30));
    }
}
