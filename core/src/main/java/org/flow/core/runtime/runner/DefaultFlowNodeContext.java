package org.flow.core.runtime.runner;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.core.models.property.Property;
import org.flow.core.runners.RunContext;
import org.flow.core.runtime.ports.FlowNodeContext;
import org.flow.core.runtime.ports.FlowSessionResolver;
import org.flow.core.utils.PebbleUtil;

import jakarta.annotation.Nullable;

/**
 * {@link FlowNodeContext} 的默认实现，封装单次节点尝试的身份标识、独立 {@link RunContext}、
 * 尝试级幂等键生成、防缓存串值渲染及通过 {@link FlowSessionResolver} 按需解析的宿主会话。
 */
public class DefaultFlowNodeContext implements FlowNodeContext {
    private String tenantId;
    private String actorId;
    private String executionId;
    private String taskRunId;
    private int attempt;
    private RunContext runContext;
    private Map<String, String> labels;
    private FlowSessionResolver<?, ?> sessionResolver;
    private volatile boolean sessionResolved;
    private volatile Optional<Object> cachedHostSession;

    /**
     * 使用校验后的字段初始化节点上下文实例。外部调用方请使用 {@link #create} 工厂方法。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param actorId 操作者标识；允许为 {@code null}
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param attempt 尝试序号；必须大于等于 1
     * @param runContext 当前任务独立的 {@link RunContext}；不能为 {@code null}
     * @param labels 执行实例标签映射；允许为 {@code null}
     * @param sessionResolver 可选的宿主会话解析器；允许为 {@code null}
     */
    protected DefaultFlowNodeContext(
        String tenantId,
        @Nullable String actorId,
        String executionId,
        String taskRunId,
        int attempt,
        RunContext runContext,
        @Nullable Map<String, String> labels,
        @Nullable FlowSessionResolver<?, ?> sessionResolver
    ) {
        this.tenantId = requireText(tenantId, "tenantId");
        this.actorId = actorId;
        this.executionId = requireText(executionId, "executionId");
        this.taskRunId = requireText(taskRunId, "taskRunId");
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt must be >= 1");
        }
        this.attempt = attempt;
        this.runContext = Objects.requireNonNull(runContext, "runContext must not be null");
        this.labels = copyLabels(labels);
        this.sessionResolver = sessionResolver;
        this.sessionResolved = false;
        this.cachedHostSession = Optional.empty();
    }

    /**
     * 创建与单次任务尝试绑定的 {@link DefaultFlowNodeContext} 实例。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param actorId 触发或恢复操作者标识；系统触发时允许为 {@code null}
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param attempt 尝试序号（从 1 开始）；必须大于等于 1
     * @param runContext 当前任务独立构建的 {@link RunContext}；不能为 {@code null}
     * @param labels 执行实例标签映射；允许为 {@code null}，将被防御性复制为不可变映射
     * @param sessionResolver 可选宿主会话解析器；允许为 {@code null}
     * @return 新建的 {@link DefaultFlowNodeContext} 实例
     * @throws IllegalArgumentException 当必填标识为空白或 {@code attempt < 1} 时抛出
     * @throws NullPointerException 当 {@code runContext} 为 {@code null} 时抛出
     */
    public static DefaultFlowNodeContext create(
        String tenantId,
        @Nullable String actorId,
        String executionId,
        String taskRunId,
        int attempt,
        RunContext runContext,
        @Nullable Map<String, String> labels,
        @Nullable FlowSessionResolver<?, ?> sessionResolver
    ) {
        return new DefaultFlowNodeContext(
            tenantId,
            actorId,
            executionId,
            taskRunId,
            attempt,
            runContext,
            labels,
            sessionResolver
        );
    }

    /**
     * 返回当前执行所属企业标识。
     *
     * @return 非空企业标识
     */
    @Override
    public String tenantId() {
        return tenantId;
    }

    /**
     * 返回当前执行或恢复操作者标识。
     *
     * @return 操作者标识；系统触发时可能为 {@code null}
     */
    @Override
    public String actorId() {
        return actorId;
    }

    /**
     * 返回当前执行实例编号。
     *
     * @return 非空执行实例编号
     */
    @Override
    public String executionId() {
        return executionId;
    }

    /**
     * 返回当前步骤运行记录标识。
     *
     * @return 非空步骤运行记录标识
     */
    @Override
    public String taskRunId() {
        return taskRunId;
    }

    /**
     * 返回当前步骤执行的尝试序号（从 1 开始）。
     *
     * @return 大于等于 1 的尝试序号
     */
    @Override
    public int attempt() {
        return attempt;
    }

    /**
     * 拼装格式为 {@code tenantId:executionId:taskRunId:attempt:action} 的尝试级幂等键。
     *
     * @param action 业务动作标识；不能为 {@code null} 或空白
     * @return 尝试级幂等键字符串
     * @throws IllegalArgumentException 当 {@code action} 为 {@code null} 或空白时抛出
     */
    @Override
    public String idempotencyKey(String action) {
        requireText(action, "action");
        return tenantId + ":" + executionId + ":" + taskRunId + ":" + attempt + ":" + action;
    }

    /**
     * 拼装格式为 {@code tenantId:executionId:taskRunId:action} 的步骤级稳定幂等键（跨重试保持一致）。
     *
     * @param action 业务动作标识；不能为 {@code null} 或空白
     * @return 步骤级稳定幂等键字符串
     * @throws IllegalArgumentException 当 {@code action} 为 {@code null} 或空白时抛出
     */
    @Override
    public String taskRunIdempotencyKey(String action) {
        requireText(action, "action");
        return tenantId + ":" + executionId + ":" + taskRunId + ":" + action;
    }

    /**
     * 使用当前任务独立的 {@link RunContext} 渲染 {@link Property}，并始终跳过原属性实例内部缓存以防并发或循环串值。
     * <p>
     * 针对 {@code Property<Map>} / {@code Property<List>} 等复合结构，保留其容器类型并逐项渲染嵌套表达式；
     * 针对单个 Pebble 表达式，通过 {@link RunContext#renderTyped(String)} 保留求值结果类型；
     * 针对静态标量值，通过 {@link Property#skipCache()} 独立求值而不读写原属性缓存。
     *
     * @param property 待渲染属性对象；为 {@code null} 时返回 {@code null}
     * @param <T> 期望返回类型
     * @return 渲染结果；输入为 {@code null} 时返回 {@code null}
     * @throws IllegalVariableEvaluationException 当表达式求值或类型转换失败时抛出
     */
    @Override
    @SuppressWarnings("unchecked")
    public <T> T render(Property<T> property) throws IllegalVariableEvaluationException {
        if (property == null) {
            return null;
        }
        String expression = property.toString();
        if (expression == null) {
            return null;
        }
        String trimmed = expression.trim();
        boolean isPebbleBlock = PebbleUtil.startsWithOpeningBlockDelimiter(trimmed)
            && PebbleUtil.endsWithClosingBlockDelimiter(trimmed);

        if (!isPebbleBlock && trimmed.startsWith("{") && trimmed.endsWith("}")) {
            try {
                return (T) Property.asMap((Property<Map<Object, Object>>) property.skipCache(), runContext, Object.class, Object.class);
            } catch (IllegalVariableEvaluationException ignored) {
                // 非 JSON 对象字面量（如普通字符串含花括号），回退至通用表达式渲染
            }
        }
        if (!isPebbleBlock && trimmed.startsWith("[") && trimmed.endsWith("]")) {
            try {
                return (T) Property.asList((Property<List<Object>>) property.skipCache(), runContext, Object.class);
            } catch (IllegalVariableEvaluationException ignored) {
                // 非 JSON 数组字面量，回退至通用表达式渲染
            }
        }
        if (containsPebbleExpression(expression)) {
            return (T) runContext.renderTyped(expression);
        }
        return Property.as(property.skipCache(), runContext, (Class<T>) Object.class);
    }

    /**
     * 使用当前任务独立的 {@link RunContext} 将 {@link Property} 渲染并显式转换为目标类型。
     * 每次调用均通过 {@link Property#skipCache()} 在独立属性副本上求值，绝不读写原属性实例缓存。
     *
     * @param property 待渲染属性对象；为 {@code null} 时返回 {@code null}
     * @param targetType 目标转换类型；不能为 {@code null}
     * @param <T> 期望结果类型
     * @return 渲染并转换后的结果；{@code property} 为 {@code null} 时返回 {@code null}
     * @throws NullPointerException 当 {@code targetType} 为 {@code null} 时抛出
     * @throws IllegalVariableEvaluationException 当表达式求值或类型转换失败时抛出
     */
    @Override
    public <T> T render(Property<T> property, Class<T> targetType) throws IllegalVariableEvaluationException {
        Objects.requireNonNull(targetType, "targetType must not be null");
        if (property == null) {
            return null;
        }
        return Property.as(property.skipCache(), runContext, targetType);
    }

    /**
     * 通过已配置的 {@link FlowSessionResolver} 按需还原宿主会话并在当前上下文内缓存一次。
     *
     * @return 解析到的宿主会话；未配置解析器或无法还原时返回 {@link Optional#empty()}
     */
    @Override
    public Optional<Object> hostSession() {
        if (sessionResolver == null) {
            return Optional.empty();
        }
        if (!sessionResolved) {
            synchronized (this) {
                if (!sessionResolved) {
                    Optional<?> resolved = sessionResolver.resolve(tenantId, actorId, labels);
                    this.cachedHostSession = resolved == null ? Optional.empty() : resolved.map(session -> session);
                    this.sessionResolved = true;
                }
            }
        }
        return cachedHostSession;
    }

    /**
     * 返回当前节点绑定的独立 {@link RunContext}。
     *
     * @return 当前任务的 {@link RunContext} 实例
     */
    public RunContext runContext() {
        return runContext;
    }

    /**
     * 返回当前执行上下文携带的不可变标签映射。
     *
     * @return 不可变标签映射
     */
    public Map<String, String> labels() {
        return labels;
    }

    /**
     * 判断字符串是否包含 Pebble 表达式定界符（{@code {{}、{@code {%} 或 {@code {#}）。
     *
     * @param expression 待检查的字符串；不能为 {@code null}
     * @return 包含 Pebble 表达式标记时返回 {@code true}，否则返回 {@code false}
     */
    private static boolean containsPebbleExpression(String expression) {
        return expression.contains("{{") || expression.contains("{%") || expression.contains("{#");
    }

    /**
     * 防御性复制标签映射为不可变映射。
     *
     * @param source 原始标签映射；允许为 {@code null}
     * @return 不可变标签映射；输入为空时返回空映射
     */
    private static Map<String, String> copyLabels(@Nullable Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    /**
     * 校验文本参数非空且非空白。
     *
     * @param value 待校验文本
     * @param fieldName 参数名称
     * @return 原始文本
     * @throws IllegalArgumentException 当文本为 {@code null} 或空白时抛出
     */
    private static String requireText(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value;
    }
}
