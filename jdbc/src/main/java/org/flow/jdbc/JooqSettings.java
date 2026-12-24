package org.flow.jdbc;

import io.micronaut.context.annotation.Factory;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import org.jooq.conf.RenderKeywordCase;
import org.jooq.conf.Settings;

/**
 * 仅为 Flow 具名数据源提供 jOOQ {@link Settings}，不覆盖宿主其他数据源的 jOOQ 全局配置。
 */
@Factory
public class JooqSettings {

    /**
     * 创建绑定到 {@code @Named("flow")} 数据源的 jOOQ 设置，启用大写关键字渲染与告警读取。
     *
     * @return 专用于 {@code flow} 数据源的 {@link Settings} 实例
     */
    @Singleton
    @Named("flow")
    @FlowDatasourceEnabled
    public Settings settings() {
        return new Settings()
            .withRenderKeywordCase(RenderKeywordCase.UPPER)
            .withFetchWarnings(true);
    }
}
