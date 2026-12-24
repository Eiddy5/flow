package org.flow.jdbc;

import io.micronaut.context.annotation.ConfigurationProperties;
import io.micronaut.core.bind.annotation.Bindable;

/**
 * Flow JDBC 慢查询指标配置，绑定前缀 {@code flow.jdbc.metrics}。
 *
 * @param queryDurationThresholdMs 记录 SQL 耗时指标的最小阈值（单位毫秒）；默认值为 10 毫秒，负数会被规范化为 0
 */
@ConfigurationProperties("flow.jdbc.metrics")
public record JdbcMetricConfig(
    @Bindable(defaultValue = "10") long queryDurationThresholdMs
) {
    /**
     * 紧凑构造器：确保查询耗时阈值不为负数。
     */
    public JdbcMetricConfig {
        if (queryDurationThresholdMs < 0L) {
            queryDurationThresholdMs = 0L;
        }
    }

    /**
     * 按给定毫秒阈值创建 {@link JdbcMetricConfig} 实例。
     *
     * @param queryDurationThresholdMs 记录查询耗时指标的最小阈值（单位毫秒）；小于 0 时按 0 处理
     * @return 新建的 {@link JdbcMetricConfig} 实例
     */
    public static JdbcMetricConfig from(long queryDurationThresholdMs) {
        return new JdbcMetricConfig(queryDurationThresholdMs);
    }
}
