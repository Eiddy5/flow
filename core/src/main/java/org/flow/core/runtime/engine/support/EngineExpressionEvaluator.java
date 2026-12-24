package org.flow.core.runtime.engine.support;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.core.models.Label;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.FlowInterface;
import org.flow.core.models.property.Property;
import org.flow.core.models.property.PropertyContext;
import org.flow.core.models.tasks.Task;
import org.flow.core.runners.VariableRenderer;
import org.flow.core.runners.configuration.VariableConfiguration;
import org.flow.core.runners.pebble.ExtensionCustomizer;
import org.flow.core.runners.pebble.PebbleEngineFactory;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.LoopRunMeta;
import org.flow.core.serializers.JacksonMapper;
import org.flow.core.utils.ListUtils;
import org.flow.core.utils.TruthUtils;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micronaut.core.annotation.Nullable;
import io.pebbletemplates.pebble.PebbleEngine;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 状态机纯内存表达式求值器，封装 {@link VariableRenderer} 并在每次渲染时跳过属性缓存，
 * 避免多线程或跨实例共享模板定义引发的缓存串值问题；支持纯内存独立实例化（零 Micronaut 依赖）。
 */
@Singleton
public class EngineExpressionEvaluator {
    private VariableRenderer variableRenderer;

    /**
     * 使用 Micronaut 注入的可选 {@link VariableRenderer} 构造表达式求值器；
     * 若容器未提供渲染器则自动使用默认 {@link PebbleEngineFactory} 初始化。
     *
     * @param variableRenderer 变量渲染器；允许为 {@code null}
     */
    @Inject
    public EngineExpressionEvaluator(@Nullable VariableRenderer variableRenderer) {
        this.variableRenderer = variableRenderer != null ? variableRenderer : createDefaultRenderer();
    }

    /**
     * 创建不依赖 Micronaut 容器的独立纯内存表达式求值器，供单测使用。
     *
     * @return 新的 {@link EngineExpressionEvaluator} 实例
     */
    public static EngineExpressionEvaluator standalone() {
        return new EngineExpressionEvaluator(createDefaultRenderer());
    }

    /**
     * 构造当前执行快照、步骤与循环祖先栈对应的完整表达式变量上下文映射。
     *
     * @param envelope 当前执行信封；不能为 {@code null}
     * @param flow 当前流程定义；允许为 {@code null}
     * @param task 当前步骤定义；允许为 {@code null}
     * @param taskRun 当前步骤运行记录；允许为 {@code null}
     * @param outputsByTaskId 已合并的步骤产出映射（持久化回执 + 内联产出）；允许为 {@code null}
     * @param extra 附加局部变量（如 {@code iteration}、{@code trigger} 覆盖）；允许为 {@code null}
     * @return 可直接传入 Pebble 渲染的顶层变量映射
     */
    public Map<String, Object> buildContext(
        ExecutionEnvelope envelope,
        FlowInterface flow,
        Task task,
        TaskRun taskRun,
        Map<String, Map<String, Object>> outputsByTaskId,
        Map<String, Object> extra
    ) {
        Execution execution = envelope.execution();
        Map<String, Object> variables = new LinkedHashMap<>();

        if (flow != null) {
            Map<String, Object> flowMap = new LinkedHashMap<>();
            flowMap.put("id", flow.getId());
            if (flow.getRevision() != null) {
                flowMap.put("revision", flow.getRevision());
            }
            if (flow.getTenantId() != null) {
                flowMap.put("tenantId", flow.getTenantId());
            }
            variables.put("flow", flowMap);
        }

        Map<String, Object> execMap = new LinkedHashMap<>();
        execMap.put("id", execution.getId());
        execMap.put("originalId", execution.getOriginalId() != null ? execution.getOriginalId() : execution.getId());
        if (execution.getState() != null && execution.getState().getCurrent() != null) {
            execMap.put("state", execution.getState().getCurrent().name());
        }
        execMap.put("startDate", Instant.ofEpochMilli(envelope.startDate()));
        if (envelope.endDate() != null) {
            execMap.put("endDate", Instant.ofEpochMilli(envelope.endDate()));
        }
        if (envelope.outputs() != null && !envelope.outputs().isEmpty()) {
            execMap.put("outputs", envelope.outputs());
        }
        variables.put("execution", execMap);

        variables.put("inputs", execution.getInputs() == null ? Collections.emptyMap() : execution.getInputs());
        variables.put("vars", EngineStateStore.userVariables(execution));
        variables.put("labels", Label.toNestedMap(ListUtils.emptyOnNull(execution.getLabels())));

        Map<String, Object> outputsMap = new LinkedHashMap<>();
        if (outputsByTaskId != null && !outputsByTaskId.isEmpty()) {
            outputsMap.putAll(outputsByTaskId);
        }
        variables.put("outputs", outputsMap);

        if (execution.getTrigger() != null && execution.getTrigger().getVariables() != null) {
            variables.put("trigger", execution.getTrigger().getVariables());
        }

        if (task != null) {
            Map<String, Object> taskMap = new LinkedHashMap<>();
            taskMap.put("id", task.getId());
            taskMap.put("type", task.getType());
            variables.put("task", taskMap);
        }

        if (taskRun != null) {
            Map<String, Object> taskRunMap = new LinkedHashMap<>();
            taskRunMap.put("id", taskRun.getId());
            taskRunMap.put("attemptsCount", taskRun.attemptNumber());
            if (taskRun.getState() != null && taskRun.getState().getStartDate() != null) {
                taskRunMap.put("startDate", taskRun.getState().getStartDate());
            }
            if (taskRun.getParentTaskRunId() != null) {
                taskRunMap.put("parentId", taskRun.getParentTaskRunId());
            }
            if (taskRun.getValue() != null) {
                taskRunMap.put("value", taskRun.getValue());
            }
            if (taskRun.getIteration() != null) {
                taskRunMap.put("iteration", taskRun.getIteration());
            }
            variables.put("taskrun", taskRunMap);
        }

        LoopRunMeta loopRun = envelope.loopRun();
        if (loopRun != null) {
            variables.put("item", buildLoopItemMap(loopRun));
        }

        if (extra != null && !extra.isEmpty()) {
            variables.putAll(extra);
        }
        return variables;
    }

    /**
     * 将字符串模板渲染为字符串值；入参为 {@code null} 时返回 {@code null}。
     *
     * @param template 待渲染模板；允许为 {@code null}
     * @param context 变量上下文映射；不能为 {@code null}
     * @return 渲染结果字符串
     * @throws IllegalVariableEvaluationException 当表达式语法错误或引用未定义变量时抛出
     */
    public String renderString(String template, Map<String, Object> context) throws IllegalVariableEvaluationException {
        if (template == null) {
            return null;
        }
        return variableRenderer.render(template, context);
    }

    /**
     * 将字符串模板按保留原始类型方式渲染（用于严格布尔求值、对象与列表渲染）。
     *
     * @param template 待渲染模板；允许为 {@code null}
     * @param context 变量上下文映射；不能为 {@code null}
     * @return 渲染后的强类型对象
     * @throws IllegalVariableEvaluationException 当表达式求值失败时抛出
     */
    public Object renderTyped(String template, Map<String, Object> context) throws IllegalVariableEvaluationException {
        if (template == null) {
            return null;
        }
        return variableRenderer.renderTyped(template, context);
    }

    /**
     * 递归渲染键值映射中的全部键与值。
     *
     * @param rawMap 待渲染映射；允许为 {@code null}
     * @param context 变量上下文映射；不能为 {@code null}
     * @return 渲染后的新映射；输入为空时返回空映射
     * @throws IllegalVariableEvaluationException 当任意表达式渲染失败时抛出
     */
    public Map<String, Object> renderMap(Map<String, Object> rawMap, Map<String, Object> context)
        throws IllegalVariableEvaluationException {
        if (rawMap == null || rawMap.isEmpty()) {
            return Collections.emptyMap();
        }
        return variableRenderer.render(rawMap, context);
    }

    /**
     * 跳过属性缓存渲染单个 {@link Property} 并转换为目标类型。
     *
     * @param property 待渲染属性；允许为 {@code null}
     * @param context 变量上下文映射；不能为 {@code null}
     * @param targetClass 目标类型；不能为 {@code null}
     * @param <T> 目标泛型类型
     * @return 渲染并转换后的值；属性为空或渲染为空时返回 {@link Optional#empty()}
     * @throws IllegalVariableEvaluationException 当属性渲染或类型转换失败时抛出
     */
    public <T> Optional<T> renderProperty(Property<T> property, Map<String, Object> context, Class<T> targetClass)
        throws IllegalVariableEvaluationException {
        if (property == null) {
            return Optional.empty();
        }
        PropertyContext propertyContext = createPropertyContext(context);
        T value = Property.as(property.skipCache(), propertyContext, targetClass);
        return Optional.ofNullable(value);
    }

    /**
     * 跳过属性缓存渲染列表类型 {@link Property}。
     *
     * @param property 待渲染列表属性；允许为 {@code null}
     * @param context 变量上下文映射；不能为 {@code null}
     * @param itemClass 元素类型；不能为 {@code null}
     * @param <T> 列表元素类型
     * @return 渲染后的列表；属性为空时返回空列表
     * @throws IllegalVariableEvaluationException 当渲染或转换失败时抛出
     */
    public <T> List<T> renderPropertyList(Property<List<T>> property, Map<String, Object> context, Class<T> itemClass)
        throws IllegalVariableEvaluationException {
        if (property == null) {
            return Collections.emptyList();
        }
        PropertyContext propertyContext = createPropertyContext(context);
        List<T> value = Property.asList(property.skipCache(), propertyContext, itemClass);
        return value == null ? Collections.emptyList() : value;
    }

    /**
     * 跳过属性缓存渲染映射类型 {@link Property}。
     *
     * @param property 待渲染映射属性；允许为 {@code null}
     * @param context 变量上下文映射；不能为 {@code null}
     * @param keyClass 键类型；不能为 {@code null}
     * @param valueClass 值类型；不能为 {@code null}
     * @param <K> 键类型
     * @param <V> 值类型
     * @return 渲染后的映射；属性为空时返回空映射
     * @throws IllegalVariableEvaluationException 当渲染或转换失败时抛出
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public <K, V> Map<K, V> renderPropertyMap(
        Property<Map<K, V>> property,
        Map<String, Object> context,
        Class<K> keyClass,
        Class<V> valueClass
    ) throws IllegalVariableEvaluationException {
        if (property == null) {
            return Collections.emptyMap();
        }
        PropertyContext propertyContext = createPropertyContext(context);
        Map<?, ?> rawMap = Property.as((Property<Map>) (Property<?>) property.skipCache(), propertyContext, Map.class);
        if (rawMap == null || rawMap.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Object> asStringMap = new LinkedHashMap<>(rawMap.size());
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            asStringMap.put(entry.getKey() == null ? "" : String.valueOf(entry.getKey()), entry.getValue());
        }
        Map<String, Object> rendered = variableRenderer.render(asStringMap, context);
        ObjectMapper mapper = JacksonMapper.ofJson();
        Map<K, V> converted = new LinkedHashMap<>(rendered.size());
        for (Map.Entry<String, Object> entry : rendered.entrySet()) {
            K key = keyClass == String.class ? keyClass.cast(entry.getKey()) : mapper.convertValue(entry.getKey(), keyClass);
            V val = entry.getValue() == null
                ? null
                : (valueClass == Object.class ? valueClass.cast(entry.getValue()) : mapper.convertValue(entry.getValue(), valueClass));
            converted.put(key, val);
        }
        return converted;
    }

    /**
     * 按宽松布尔语义（{@link TruthUtils#isTruthy}）求值条件表达式。
     *
     * @param condition 条件表达式；为 {@code null} 或空白时返回 {@code false}
     * @param context 变量上下文映射；不能为 {@code null}
     * @return 条件求值为真返回 {@code true}，否则返回 {@code false}
     * @throws IllegalVariableEvaluationException 当表达式渲染失败时抛出
     */
    public boolean evaluateTruthy(String condition, Map<String, Object> context) throws IllegalVariableEvaluationException {
        if (condition == null || condition.isBlank()) {
            return false;
        }
        String rendered = renderString(condition, context);
        return TruthUtils.isTruthy(rendered);
    }

    /**
     * 按严格布尔语义（仅原始 {@link Boolean} 合法）求值启动前检查条件（{@code Check.when}）；
     * 若表达式渲染结果不是布尔类型，则按 {@code RUN-09} 抛出 {@link IllegalVariableEvaluationException}
     * 触发强制降级硬阻断。
     *
     * @param condition 启动前检查表达式；不能为 {@code null}
     * @param context 变量上下文映射；不能为 {@code null}
     * @return 当表达式渲染结果为严格布尔值时返回该布尔值
     * @throws IllegalVariableEvaluationException 当表达式求值异常或返回值非严格布尔类型时抛出
     */
    public boolean evaluateStrictBoolean(String condition, Map<String, Object> context)
        throws IllegalVariableEvaluationException {
        Object rendered = renderTyped(condition, context);
        if (rendered instanceof Boolean boolValue) {
            return boolValue;
        }
        String actualType = rendered == null ? "null" : rendered.getClass().getSimpleName();
        throw new IllegalVariableEvaluationException(
            "Check expression must evaluate to a strict boolean, but got " + actualType + ": " + rendered
        );
    }

    /**
     * 构造绑定指定变量映射的 {@link PropertyContext}，供 {@link Property} 无缓存渲染使用。
     *
     * @param context 变量上下文映射；不能为 {@code null}
     * @return 绑定变量的 {@link PropertyContext}
     */
    public PropertyContext createPropertyContext(Map<String, Object> context) {
        return new PropertyContext() {
            @Override
            public String render(String inline, Map<String, Object> extraVariables)
                throws IllegalVariableEvaluationException {
                return variableRenderer.render(inline, mergeContext(context, extraVariables));
            }

            @Override
            public Map<String, Object> render(Map<String, Object> inline, Map<String, Object> extraVariables)
                throws IllegalVariableEvaluationException {
                return variableRenderer.render(inline, mergeContext(context, extraVariables));
            }
        };
    }

    /**
     * 构造供表达式访问的 {@code item} 映射，完整暴露当前层、直接父层 {@code item.parent} 与全部祖先栈 {@code item.parents}。
     *
     * @param loopRun 循环子执行元数据；不能为 {@code null}
     * @return 表达式可用的 {@code item} 映射
     */
    private static Map<String, Object> buildLoopItemMap(LoopRunMeta loopRun) {
        Map<String, Object> itemMap = new LinkedHashMap<>();
        itemMap.put("index", loopRun.index());
        if (loopRun.key() != null) {
            itemMap.put("key", loopRun.key());
        }
        itemMap.put("value", loopRun.value());
        List<LoopRunMeta.Ancestor> ancestors = loopRun.parents();
        if (ancestors != null && !ancestors.isEmpty()) {
            List<Map<String, Object>> parentMaps = new ArrayList<>(ancestors.size());
            for (LoopRunMeta.Ancestor ancestor : ancestors) {
                parentMaps.add(toAncestorMap(ancestor));
            }
            itemMap.put("parent", parentMaps.getLast());
            itemMap.put("parents", parentMaps);
        }
        return itemMap;
    }

    /**
     * 将单个祖先循环帧转换为表达式可读取的键值映射。
     *
     * @param ancestor 祖先循环帧
     * @return 包含 {@code index}/{@code key}/{@code value} 的映射
     */
    private static Map<String, Object> toAncestorMap(LoopRunMeta.Ancestor ancestor) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("index", ancestor.index());
        if (ancestor.key() != null) {
            map.put("key", ancestor.key());
        }
        map.put("value", ancestor.value());
        return map;
    }

    /**
     * 合并基础上下文与附加变量映射，不修改输入映射。
     *
     * @param base 基础上下文
     * @param extra 附加变量；允许为 {@code null}
     * @return 合并后的映射
     */
    private static Map<String, Object> mergeContext(Map<String, Object> base, Map<String, Object> extra) {
        if (extra == null || extra.isEmpty()) {
            return base;
        }
        Map<String, Object> merged = new LinkedHashMap<>(base);
        merged.putAll(extra);
        return merged;
    }

    /**
     * 创建默认 {@link VariableRenderer} 实例（不依赖外部容器）。
     *
     * @return 默认变量渲染器
     */
    private static VariableRenderer createDefaultRenderer() {
        VariableConfiguration configuration = new VariableConfiguration();
        PebbleEngineFactory factory = new PebbleEngineFactory(null, configuration, null) {
            @Override
            public PebbleEngine create() {
                return new PebbleEngine.Builder()
                    .registerExtensionCustomizer(ExtensionCustomizer::new)
                    .strictVariables(true)
                    .cacheActive(false)
                    .newLineTrimming(false)
                    .autoEscaping(false)
                    .allowOverrideCoreOperators(true)
                    .build();
            }
        };
        return new VariableRenderer(factory, configuration);
    }
}
