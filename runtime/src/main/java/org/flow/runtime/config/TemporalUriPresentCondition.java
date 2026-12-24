package org.flow.runtime.config;

import java.util.Optional;

import io.micronaut.context.condition.Condition;
import io.micronaut.context.condition.ConditionContext;
import io.micronaut.core.value.PropertyResolver;

/**
 * Micronaut 装配条件：当 {@code flow.runtime.temporal-uri} 或 {@code temporal.uri}
 * 任一配置项存在且非空白时满足，消除兜底 Temporal 工厂与属性配置回退链路之间的条件割裂。
 */
public class TemporalUriPresentCondition implements Condition {
    private static final String FLOW_TEMPORAL_URI_KEY = "flow.runtime.temporal-uri";
    private static final String ROOT_TEMPORAL_URI_KEY = "temporal.uri";

    /**
     * 构造条件判断器。
     */
    public TemporalUriPresentCondition() {
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean matches(ConditionContext context) {
        if (context == null || !(context.getBeanContext() instanceof PropertyResolver resolver)) {
            return false;
        }
        if (hasNonBlankProperty(resolver, FLOW_TEMPORAL_URI_KEY)
            || hasNonBlankProperty(resolver, ROOT_TEMPORAL_URI_KEY)) {
            return true;
        }
        context.fail("Neither '" + FLOW_TEMPORAL_URI_KEY + "' nor '" + ROOT_TEMPORAL_URI_KEY + "' is configured");
        return false;
    }

    /**
     * 判断指定配置键在当前环境中是否存在且为非空白字符串。
     *
     * @param resolver Micronaut 属性解析器
     * @param key 配置键名
     * @return 非空白返回 {@code true}
     */
    private static boolean hasNonBlankProperty(PropertyResolver resolver, String key) {
        Optional<String> value = resolver.getProperty(key, String.class);
        return value.isPresent() && !value.get().isBlank();
    }
}
