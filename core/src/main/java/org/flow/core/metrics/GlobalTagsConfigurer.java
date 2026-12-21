package org.flow.core.metrics;

import java.util.stream.Stream;

import org.flow.core.models.ServerType;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micronaut.configuration.metrics.aggregator.MeterRegistryConfigurer;
import io.micronaut.context.annotation.Requires;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

@Singleton
@Requires(beans = MetricConfig.class)
public class GlobalTagsConfigurer implements MeterRegistryConfigurer<SimpleMeterRegistry> {
    @Inject
    MetricConfig metricConfig;

    /**
     * 为指标注册表注入全局标签及固定的内嵌服务类型标签。
     *
     * @param meterRegistry 待配置的指标注册表；不能为 {@code null}
     */
    @Override
    public void configure(SimpleMeterRegistry meterRegistry) {
        String[] tags = Stream
            .concat(
                metricConfig.getTags() != null ? metricConfig.getTags()
                    .entrySet()
                    .stream()
                    .flatMap(e -> Stream.of(e.getKey(), e.getValue())) : Stream.empty(),
                Stream.of("server_type", ServerType.STANDALONE.name())
            )
            .toList()
            .toArray(String[]::new);

        meterRegistry
            .config()
            .commonTags(tags);
    }

    @Override
    public boolean supports(SimpleMeterRegistry meterRegistry) {
        return MeterRegistryConfigurer.super.supports(meterRegistry);
    }

    @Override
    public Class<SimpleMeterRegistry> getType() {
        return SimpleMeterRegistry.class;
    }

}