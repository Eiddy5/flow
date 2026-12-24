package org.flow.core.runtime.engine;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.serializers.JacksonMapper;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 流程级并发实例限流策略值对象，定义同一企业下单个流程的最大活跃实例上限与超限处置行为。
 *
 * @param limit 最大并发活跃实例数；必须大于等于 1
 * @param behavior 超限时的处置行为（{@code QUEUE}/{@code CANCEL}/{@code FAIL}）；不能为 {@code null}
 */
public record ConcurrencyPolicy(int limit, Behavior behavior) {
    /** 在流程 {@code variables} 或 YAML 顶层声明并发限流时使用的配置键名。 */
    public static final String FLOW_CONCURRENCY_KEY = "concurrency";
    /** 在流程 {@code variables} 中声明隐藏并发限流配置时使用的保留键名。 */
    public static final String INTERNAL_CONCURRENCY_KEY = "_concurrency";

    /**
     * 流程级并发超限处置行为枚举。
     */
    public enum Behavior {
        /** 超限时新实例进入 {@code QUEUED} 排队等待前序释放名额。 */
        QUEUE,
        /** 超限时新实例直接以 {@code CANCELLED} 终结，不执行任何步骤。 */
        CANCEL,
        /** 超限时新实例直接以 {@code FAILED} 终结，不执行任何步骤。 */
        FAIL;

        /**
         * 将大小写无关的文本解析为并发超限处置行为；为空时默认返回 {@link #QUEUE}。
         *
         * @param raw 原始文本；允许为 {@code null} 或空白
         * @return 对应的 {@link Behavior} 枚举值
         * @throws IllegalArgumentException 当文本无法识别为有效策略时抛出
         */
        public static Behavior fromText(String raw) {
            if (raw == null || raw.isBlank()) {
                return QUEUE;
            }
            String normalized = raw.trim().toUpperCase();
            if ("CANCELLED".equals(normalized)) {
                return CANCEL;
            }
            if ("FAILED".equals(normalized)) {
                return FAIL;
            }
            return Behavior.valueOf(normalized);
        }
    }

    /**
     * 紧凑构造方法，校验最大并发上限为正整数且行为非空。
     *
     * @param limit 最大并发活跃实例数；必须大于等于 1
     * @param behavior 超限处置行为；不能为 {@code null}
     * @throws IllegalArgumentException 当 {@code limit < 1} 时抛出
     * @throws NullPointerException 当 {@code behavior} 为 {@code null} 时抛出
     */
    public ConcurrencyPolicy {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be >= 1");
        }
        Objects.requireNonNull(behavior, "behavior must not be null");
    }

    /**
     * 创建流程级并发限流策略实例。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
     *
     * @param limit 最大并发活跃实例数；必须大于等于 1
     * @param behavior 超限处置行为；不能为 {@code null}
     * @return 不可变的 {@link ConcurrencyPolicy} 实例
     */
    public static ConcurrencyPolicy from(int limit, Behavior behavior) {
        return new ConcurrencyPolicy(limit, behavior);
    }

    /**
     * 从流程定义解析流程级并发限流配置；优先读取流程 {@code variables} 中的配置映射，
     * 其次解析流程 YAML 源码顶层的 {@code concurrency} 节点。
     *
     * @param flow 目标流程定义；允许为 {@code null}
     * @return 若配置了有效的并发限流则返回对应策略，否则返回 {@link Optional#empty()}
     */
    public static Optional<ConcurrencyPolicy> resolveFromFlow(FlowWithSource flow) {
        if (flow == null) {
            return Optional.empty();
        }
        Map<String, Object> variables = flow.getVariables();
        if (variables != null) {
            Object raw = variables.get(INTERNAL_CONCURRENCY_KEY);
            if (raw == null) {
                raw = variables.get(FLOW_CONCURRENCY_KEY);
            }
            Optional<ConcurrencyPolicy> fromMap = parseFromObject(raw);
            if (fromMap.isPresent()) {
                return fromMap;
            }
        }
        String source = flow.getSource();
        if (source != null && !source.isBlank()) {
            try {
                JsonNode root = JacksonMapper.ofYaml().readTree(source);
                if (root != null && root.isObject() && root.has(FLOW_CONCURRENCY_KEY)) {
                    JsonNode node = root.get(FLOW_CONCURRENCY_KEY);
                    if (node != null && node.isObject() && node.has("limit")) {
                        int limit = node.get("limit").asInt(0);
                        if (limit > 0) {
                            String behaviorText = node.has("behavior") ? node.get("behavior").asText(null) : null;
                            return Optional.of(from(limit, Behavior.fromText(behaviorText)));
                        }
                    }
                }
            } catch (Exception ignored) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * 从内存对象（{@link ConcurrencyPolicy} 或键值映射）解析并发策略。
     *
     * @param raw 原始配置对象；允许为 {@code null}
     * @return 解析成功返回策略，否则返回 {@link Optional#empty()}
     */
    @SuppressWarnings("unchecked")
    private static Optional<ConcurrencyPolicy> parseFromObject(Object raw) {
        if (raw == null) {
            return Optional.empty();
        }
        if (raw instanceof ConcurrencyPolicy policy) {
            return Optional.of(policy);
        }
        if (raw instanceof Map<?, ?> map) {
            Map<String, Object> typed = (Map<String, Object>) map;
            Object limitObj = typed.get("limit");
            if (limitObj == null) {
                return Optional.empty();
            }
            int limit;
            if (limitObj instanceof Number number) {
                limit = number.intValue();
            } else {
                limit = Integer.parseInt(String.valueOf(limitObj).trim());
            }
            if (limit < 1) {
                return Optional.empty();
            }
            Object behaviorObj = typed.get("behavior");
            Behavior behavior = behaviorObj instanceof Behavior b
                ? b
                : Behavior.fromText(behaviorObj == null ? null : String.valueOf(behaviorObj));
            return Optional.of(from(limit, behavior));
        }
        return Optional.empty();
    }
}
