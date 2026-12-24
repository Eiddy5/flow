package org.flow.jdbc;

import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Value;
import jakarta.annotation.Nullable;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import jakarta.validation.constraints.NotNull;
import lombok.extern.slf4j.Slf4j;
import org.jooq.ExecuteContext;
import org.jooq.ExecuteListener;
import org.jooq.ExecuteListenerProvider;

/**
 * 仅为 Flow 具名数据源注册 jOOQ SQL 耗时监控监听器，不介入宿主其他数据源的查询执行。
 */
@Slf4j
@Factory
public class JooqExecuteListenerFactory {
    private static final String QUERY_DURATION = "jdbc.query.duration";
    private static final String QUERY_DURATION_DESCRIPTION = "Duration of database queries, including row fetch, tagged with sanitized SQL (IN-lists collapsed, identifiers and sort columns redacted). Only queries above the 'flow.jdbc.metrics.query-duration-threshold-ms' threshold (default 10ms) are monitored";

    /**
     * 为 {@code @Named("flow")} 数据源创建 SQL 监听器提供者，记录超过阈值的查询并保留配置前缀及 Registry 公共标签。
     *
     * @param meterRegistry 当前应用使用的指标 Registry；不能为 {@code null}
     * @param metricConfig 查询计时阈值配置；不能为 {@code null}
     * @param metricPrefix 指标名前缀；{@code null} 时不加前缀，非 {@code null} 时在前缀后追加句点
     * @return 专用于 {@code flow} 数据源的监听器提供者，每次查询创建独立计时状态
     */
    @Singleton
    @Named("flow")
    @FlowDatasourceEnabled
    public ExecuteListenerProvider jooqConfiguration(MeterRegistry meterRegistry, JdbcMetricConfig metricConfig,
        @Nullable @Value("${flow.metrics.prefix}") String metricPrefix) {
        String metricName = (metricPrefix != null ? metricPrefix + "." : "") + QUERY_DURATION;
        return new ExecuteListenerProvider() {
            /**
             * 创建带有独立起始时间戳的查询执行监听器。
             *
             * @return 新建的 {@link ExecuteListener} 实例
             */
            @Override
            public @NotNull ExecuteListener provide() {
                return new ExecuteListener() {
                    private long startTime;

                    /**
                     * 记录本次 SQL 执行的起始纳秒时间戳。
                     *
                     * @param ctx 当前查询上下文；不能为 {@code null}
                     */
                    @Override
                    public void executeStart(ExecuteContext ctx) {
                        startTime = System.nanoTime();
                    }

                    /**
                     * 记录超过配置阈值且非多语句批处理的 SQL 耗时指标，并以脱敏 SQL 作为标签。
                     *
                     * @param ctx 当前查询上下文；不能为 {@code null}，无 SQL 文本时不记录指标
                     */
                    @Override
                    public void executeEnd(ExecuteContext ctx) {
                        long duration = System.nanoTime() - startTime;

                        if (duration > metricConfig.queryDurationThresholdMs() * 1_000_000L
                            && ctx.batchMode() != ExecuteContext.BatchMode.MULTIPLE
                            && ctx.sql() != null) {
                            Timer.builder(metricName)
                                .description(QUERY_DURATION_DESCRIPTION)
                                .tag("sql", JdbcSqlSanitizer.sanitize(ctx.sql()))
                                .register(meterRegistry)
                                .record(duration, TimeUnit.NANOSECONDS);
                        }

                        if (log.isTraceEnabled()) {
                            log.trace("[Duration: {}] [Rows: {}] [Query: {}]", duration, ctx.rows(), ctx.query());
                        } else if (log.isDebugEnabled()) {
                            log.debug("[Duration: {}] [Rows: {}] [Query: {}]", duration, ctx.rows(), ctx.sql());
                        }
                    }
                };
            }
        };
    }
}
