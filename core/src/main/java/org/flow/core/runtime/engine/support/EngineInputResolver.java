package org.flow.core.runtime.engine.support;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.core.models.flows.Data;
import org.flow.core.models.flows.DependsOn;
import org.flow.core.models.flows.Input;
import org.flow.core.models.flows.Output;
import org.flow.core.models.flows.RenderableInput;
import org.flow.core.models.flows.Type;
import org.flow.core.models.flows.input.ItemTypeInterface;
import org.flow.core.models.flows.input.SecretInput;
import org.flow.core.models.property.PropertyContext;
import org.flow.core.models.tasks.common.EncryptedString;
import org.flow.core.models.validations.FlowConstraintViolationException;
import org.flow.core.models.validations.ManualConstraintViolation;
import org.flow.core.runners.FlowInputOutput;
import org.flow.core.serializers.JacksonMapper;
import org.flow.core.utils.MapUtils;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;

/**
 * 统一 16 类非文件输入解析与流程级输出类型校验器，供启动入口（{@code RUN-06}/{@code RUN-07}）、
 * 暂停节点 {@code onResume} 输入校验（{@code CTL-24}）与终态流程级输出汇总（{@code RUN-15}）共同复用。
 */
@Singleton
public class EngineInputResolver {
    private static final ObjectMapper ION_MAPPER = JacksonMapper.ofIon();
    private static final ObjectMapper YAML_MAPPER = JacksonMapper.ofYaml();

    private EngineExpressionEvaluator evaluator;

    /**
     * 使用表达式求值器构造统一输入输出解析器。
     *
     * @param evaluator 状态机表达式求值器；不能为 {@code null}
     * @throws NullPointerException 当 {@code evaluator} 为 {@code null} 时抛出
     */
    @Inject
    public EngineInputResolver(EngineExpressionEvaluator evaluator) {
        this.evaluator = Objects.requireNonNull(evaluator, "evaluator must not be null");
    }

    /**
     * 创建不依赖 Micronaut 容器的独立输入输出解析器，供纯内存单测使用。
     *
     * @return 新的 {@link EngineInputResolver} 实例
     */
    public static EngineInputResolver standalone() {
        return new EngineInputResolver(EngineExpressionEvaluator.standalone());
    }

    /**
     * 解析并校验声明的输入列表（支持全部 16 类非文件输入：STRING、INT、FLOAT、BOOL、SELECT、MULTISELECT、
     * ARRAY、DATE、TIME、DATETIME、DURATION、URI、EMAIL、JSON、YAML、ION、FORM、SECRET），
     * 完成默认值补齐、依赖条件判断、类型转换与输入约束校验；调用方传入但未在 {@code declaredInputs}
     * 中声明的入参原样保留透传，最终输出嵌套结构映射。
     *
     * @param declaredInputs 流程或暂停节点声明的输入列表；为空时原样保留 {@code rawInputs}
     * @param rawInputs 调用方传入的原始输入映射；允许为 {@code null}
     * @param baseContext 基础表达式上下文（用于渲染默认值与动态选项）；允许为 {@code null}
     * @return 通过解析、默认值补齐、校验并合并未声明原始入参后的嵌套输入映射
     * @throws ConstraintViolationException 当缺失必填项、类型不匹配、越出枚举或违反输入校验规则时抛出
     */
    public Map<String, Object> resolveAndValidateInputs(
        List<Input<?>> declaredInputs,
        Map<String, ?> rawInputs,
        Map<String, Object> baseContext
    ) {
        if (declaredInputs == null || declaredInputs.isEmpty()) {
            return copyNonBlankRawInputs(rawInputs);
        }
        Map<String, Object> flatRaw = flattenInputData(rawInputs);
        List<Input<?>> leaves = Input.expandToLeaves(declaredInputs);
        Map<String, Input<?>> byId = new LinkedHashMap<>();
        for (Input<?> leaf : leaves) {
            byId.put(leaf.getId(), leaf);
        }

        Map<String, Object> undeclaredBase = new LinkedHashMap<>();
        mergeUndeclaredRawInputs(rawInputs, "", byId.keySet(), undeclaredBase);
        Map<String, Object> effectiveBaseContext = enrichBaseContextWithUndeclaredInputs(baseContext, undeclaredBase);

        Map<String, Object> resolvedFlat = new LinkedHashMap<>();
        Map<String, Boolean> enabledById = new LinkedHashMap<>();
        Set<String> resolving = new LinkedHashSet<>();
        Set<ConstraintViolation<?>> violations = new LinkedHashSet<>();

        for (Input<?> leaf : leaves) {
            resolveSingleInput(
                leaf,
                byId,
                flatRaw,
                effectiveBaseContext,
                resolvedFlat,
                enabledById,
                resolving,
                violations
            );
        }

        if (!violations.isEmpty()) {
            throw new FlowConstraintViolationException(violations);
        }
        Map<String, Object> resolved = new LinkedHashMap<>(MapUtils.flattenToNestedMap(resolvedFlat));
        mergeUndeclaredRawInputs(rawInputs, "", byId.keySet(), resolved);
        return resolved;
    }

    /**
     * 渲染并按声明类型校验流程级输出列表（{@code RUN-15}）。
     *
     * @param declaredOutputs 流程声明的输出列表；为空时返回空映射
     * @param context 终态渲染上下文（含全部步骤产出、输入与变量）；不能为 {@code null}
     * @return 校验通过且已完成类型转换的流程级输出映射
     * @throws IllegalArgumentException 当任意输出渲染失败、必填输出为空或类型转换失败时抛出
     */
    public Map<String, Object> resolveAndValidateOutputs(
        List<Output> declaredOutputs,
        Map<String, Object> context
    ) {
        if (declaredOutputs == null || declaredOutputs.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Output output : declaredOutputs) {
            Object rawValue = output.getValue();
            Object rendered;
            try {
                rendered = renderOutputValue(rawValue, context);
            } catch (IllegalVariableEvaluationException e) {
                throw new IllegalArgumentException(
                    "Failed to render output '" + output.getId() + "': " + e.getMessage(),
                    e
                );
            }
            if (rendered == null) {
                if (Boolean.FALSE.equals(output.getRequired())) {
                    result.put(output.getId(), null);
                    continue;
                }
                throw new IllegalArgumentException("Output '" + output.getId() + "' is required but rendered to null");
            }
            Object typed = parseTypedValue(output, rendered);
            result.put(output.getId(), typed);
        }
        return JacksonMapper.toMap(result);
    }

    /**
     * 解析并校验单个叶子输入（递归优先解析其 {@code dependsOn} 依赖输入）。
     *
     * @param input 目标叶子输入定义
     * @param byId 全部叶子输入索引
     * @param flatRaw 扁平化的原始调用方输入
     * @param baseContext 基础渲染上下文
     * @param resolvedFlat 已解析完成的扁平结果映射
     * @param enabledById 已判定启用状态映射
     * @param resolving 防环递归栈
     * @param violations 累积的校验违例集合
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    private void resolveSingleInput(
        Input<?> input,
        Map<String, Input<?>> byId,
        Map<String, Object> flatRaw,
        Map<String, Object> baseContext,
        Map<String, Object> resolvedFlat,
        Map<String, Boolean> enabledById,
        Set<String> resolving,
        Set<ConstraintViolation<?>> violations
    ) {
        String id = input.getId();
        if (enabledById.containsKey(id) || !resolving.add(id)) {
            return;
        }
        try {
            boolean enabled = true;
            DependsOn dependsOn = input.getDependsOn();
            if (dependsOn != null && dependsOn.inputs() != null) {
                for (String depId : dependsOn.inputs()) {
                    if (id.equals(depId)) {
                        continue;
                    }
                    Input<?> depInput = byId.get(depId);
                    if (depInput != null) {
                        resolveSingleInput(depInput, byId, flatRaw, baseContext, resolvedFlat, enabledById, resolving, violations);
                        if (!Boolean.TRUE.equals(enabledById.get(depId)) || resolvedFlat.get(depId) == null) {
                            enabled = false;
                        }
                    }
                }
            }

            Map<String, Object> renderCtx = buildInputRenderContext(baseContext, resolvedFlat);
            if (enabled && dependsOn != null && dependsOn.condition() != null && !dependsOn.condition().isBlank()) {
                try {
                    enabled = evaluator.evaluateStrictBoolean(dependsOn.condition(), renderCtx);
                } catch (IllegalVariableEvaluationException e) {
                    violations.add(violation(input, id, "Invalid dependsOn condition: " + e.getMessage(), null));
                    enabled = false;
                }
            }

            enabledById.put(id, enabled);
            if (!enabled) {
                return;
            }

            Input<?> effectiveInput = input;
            try {
                effectiveInput = RenderableInput.mayRenderInput(input, expr -> {
                    try {
                        return evaluator.renderTyped(expr, renderCtx);
                    } catch (IllegalVariableEvaluationException e) {
                        throw new RuntimeException(e.getMessage(), e);
                    }
                });
            } catch (RuntimeException e) {
                violations.add(violation(input, id, "Failed to render input definition: " + e.getMessage(), null));
                return;
            }

            Object rawValue = flatRaw.get(id);
            if (rawValue instanceof String str && str.isEmpty() && !isTextType(effectiveInput.getType())) {
                rawValue = null;
            }

            if (rawValue == null && effectiveInput.getDefaults() != null) {
                try {
                    PropertyContext propertyContext = evaluator.createPropertyContext(renderCtx);
                    rawValue = FlowInputOutput.resolveDefaultValue(effectiveInput, propertyContext);
                } catch (Exception e) {
                    violations.add(violation(effectiveInput, id, "Failed to render default value: " + e.getMessage(), null));
                    return;
                }
            }

            if (rawValue == null) {
                if (Boolean.TRUE.equals(effectiveInput.getRequired())) {
                    violations.add(violation(effectiveInput, id, "Missing required input: " + id, null));
                } else {
                    resolvedFlat.put(id, null);
                }
                return;
            }

            try {
                Object typed = parseTypedValue(effectiveInput, rawValue);
                if (!(effectiveInput instanceof SecretInput && typed instanceof String)) {
                    ((Input) effectiveInput).validate(typed);
                }
                resolvedFlat.put(id, typed);
            } catch (ConstraintViolationException e) {
                if (e.getConstraintViolations() != null && !e.getConstraintViolations().isEmpty()) {
                    violations.addAll(e.getConstraintViolations());
                } else {
                    violations.add(violation(effectiveInput, id, e.getMessage(), rawValue));
                }
            } catch (Exception e) {
                violations.add(violation(effectiveInput, id, e.getMessage(), rawValue));
            }
        } finally {
            resolving.remove(id);
        }
    }

    /**
     * 按 {@link Data} 声明的类型解析并转换单个输入或输出值（覆盖全部 16 类非文件类型）。
     *
     * @param data 输入或输出定义对象
     * @param rawValue 原始值；不能为 {@code null}
     * @return 转换后的强类型对象
     * @throws IllegalArgumentException 当类型格式非法或不受支持时抛出
     */
    private Object parseTypedValue(Data data, Object rawValue) {
        Type type = data.getType();
        if (type == null) {
            return rawValue;
        }
        Type elementType = data instanceof ItemTypeInterface itemTypeInterface ? itemTypeInterface.getItemType() : null;
        return parseType(type, elementType, rawValue, data);
    }

    /**
     * 递归将原始值解析为指定 {@link Type}。
     *
     * @param type 目标类型
     * @param elementType 数组/多选元素类型；非集合类型时为 {@code null}
     * @param current 原始值
     * @param data 对应字段定义
     * @return 转换后的目标类型对象
     */
    private Object parseType(Type type, Type elementType, Object current, Data data) {
        return switch (type) {
            case STRING, EMAIL, SELECT, INT, FLOAT, BOOL, DATETIME, DATE, TIME, DURATION ->
                FlowInputOutput.parseScalarInputValue(type, current).orElseThrow(
                    () -> new IllegalArgumentException("Unable to parse `" + current + "` as " + type)
                );
            case URI -> {
                String text = String.valueOf(current);
                URI uri = URI.create(text);
                if (uri.getScheme() == null) {
                    throw new IllegalArgumentException("Invalid URI format: " + text);
                }
                yield text;
            }
            case SECRET -> {
                if (current instanceof EncryptedString) {
                    yield current;
                }
                String secretValue = String.valueOf(current);
                if (data instanceof SecretInput secretInput) {
                    secretInput.validate(secretValue);
                }
                yield secretValue;
            }
            case JSON -> {
                if (current instanceof Map<?, ?> || current instanceof Collection<?>) {
                    yield current;
                }
                try {
                    yield JacksonMapper.toObject(String.valueOf(current));
                } catch (Exception e) {
                    throw new IllegalArgumentException("Invalid JSON input: " + e.getMessage(), e);
                }
            }
            case YAML -> {
                if (current instanceof Map<?, ?> || current instanceof Collection<?>) {
                    yield current;
                }
                try {
                    yield YAML_MAPPER.readValue(String.valueOf(current), JacksonMapper.OBJECT_TYPE_REFERENCE);
                } catch (Exception e) {
                    throw new IllegalArgumentException("Invalid YAML input: " + e.getMessage(), e);
                }
            }
            case ION -> {
                if (current instanceof Map<?, ?> || current instanceof Collection<?>) {
                    yield current;
                }
                try {
                    yield ION_MAPPER.readValue(String.valueOf(current), JacksonMapper.OBJECT_TYPE_REFERENCE);
                } catch (Exception e) {
                    throw new IllegalArgumentException("Invalid ION input: " + e.getMessage(), e);
                }
            }
            case ARRAY, MULTISELECT -> {
                List<?> rawList;
                if (current instanceof List<?> list) {
                    rawList = list;
                } else if (current instanceof Collection<?> collection) {
                    rawList = new ArrayList<>(collection);
                } else {
                    try {
                        rawList = JacksonMapper.toList(String.valueOf(current));
                    } catch (Exception e) {
                        throw new IllegalArgumentException("Invalid list input: " + e.getMessage(), e);
                    }
                }
                if (elementType == null) {
                    yield rawList;
                }
                List<Object> converted = new ArrayList<>(rawList.size());
                for (Object item : rawList) {
                    if (item == null) {
                        throw new IllegalArgumentException("Array element must not be null for itemType " + elementType);
                    }
                    converted.add(parseType(elementType, null, item, data));
                }
                yield converted;
            }
            case FILE -> throw new IllegalArgumentException("FILE input/output is not supported in non-file mode");
            case FORM, REUSABLE_INPUTS -> throw new IllegalStateException("FORM/REUSABLE_INPUTS must be expanded before resolution");
        };
    }

    /**
     * 递归渲染流程输出声明的值（支持字符串模板、嵌套 Map 与 List）。
     *
     * @param rawValue 声明的输出值；允许为 {@code null}
     * @param context 渲染上下文
     * @return 渲染结果
     * @throws IllegalVariableEvaluationException 当表达式渲染失败时抛出
     */
    @SuppressWarnings("unchecked")
    private Object renderOutputValue(Object rawValue, Map<String, Object> context)
        throws IllegalVariableEvaluationException {
        if (rawValue == null) {
            return null;
        }
        if (rawValue instanceof String str) {
            return evaluator.renderTyped(str, context);
        }
        if (rawValue instanceof Map<?, ?> map) {
            return evaluator.renderMap((Map<String, Object>) map, context);
        }
        if (rawValue instanceof List<?> list) {
            List<Object> rendered = new ArrayList<>(list.size());
            for (Object item : list) {
                rendered.add(renderOutputValue(item, context));
            }
            return rendered;
        }
        return rawValue;
    }

    /**
     * 将可能嵌套的输入映射同时展开为点分隔扁平键，方便兼容 {@code FORM} 表单叶子的嵌套或点分传参。
     *
     * @param rawInputs 原始输入映射；允许为 {@code null}
     * @return 展平后的键值映射
     */
    private static Map<String, Object> flattenInputData(Map<String, ?> rawInputs) {
        Map<String, Object> flat = new LinkedHashMap<>();
        if (rawInputs == null || rawInputs.isEmpty()) {
            return flat;
        }
        for (Map.Entry<String, ?> entry : rawInputs.entrySet()) {
            flat.put(entry.getKey(), entry.getValue());
            if (entry.getValue() instanceof Map<?, ?> nested) {
                flattenNested(entry.getKey(), nested, flat);
            }
        }
        return flat;
    }

    /**
     * 递归展开嵌套 Map 到点分键，便于匹配 {@code FORM} 扁平化后的叶子输入 ID。
     *
     * @param prefix 键前缀
     * @param nested 嵌套映射
     * @param target 目标扁平映射
     */
    private static void flattenNested(String prefix, Map<?, ?> nested, Map<String, Object> target) {
        for (Map.Entry<?, ?> entry : nested.entrySet()) {
            String key = prefix + "." + entry.getKey();
            target.putIfAbsent(key, entry.getValue());
            if (entry.getValue() instanceof Map<?, ?> child) {
                flattenNested(key, child, target);
            }
        }
    }

    /**
     * 拷贝非空白键名的原始输入映射（供流程未声明任何 {@code inputs} 时原样透传调用方入参）。
     *
     * @param rawInputs 调用方传入的原始输入映射；允许为 {@code null}
     * @return 保留插入顺序的输入映射
     */
    private static Map<String, Object> copyNonBlankRawInputs(Map<String, ?> rawInputs) {
        if (rawInputs == null || rawInputs.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, ?> entry : rawInputs.entrySet()) {
            String key = entry.getKey();
            if (key != null && !key.isBlank()) {
                copy.put(key, entry.getValue());
            }
        }
        return copy;
    }

    /**
     * 将调用方传入但未在 {@code declaredLeafIds} 中声明的入参递归合并至目标映射，绝不覆盖已声明键的解析结果。
     *
     * @param rawSource 原始输入映射
     * @param prefix 当前点分路径前缀
     * @param declaredLeafIds 已声明的叶子输入标识集合
     * @param target 目标合并映射
     */
    private static void mergeUndeclaredRawInputs(
        Map<?, ?> rawSource,
        String prefix,
        Set<String> declaredLeafIds,
        Map<String, Object> target
    ) {
        if (rawSource == null || rawSource.isEmpty()) {
            return;
        }
        for (Map.Entry<?, ?> entry : rawSource.entrySet()) {
            if (!(entry.getKey() instanceof String key) || key.isBlank()) {
                continue;
            }
            String fullPath = prefix.isEmpty() ? key : prefix + "." + key;
            if (declaredLeafIds.contains(fullPath)) {
                continue;
            }
            Object rawVal = entry.getValue();
            Object existingVal = target.get(key);
            if (rawVal instanceof Map<?, ?> rawNested && existingVal instanceof Map<?, ?> existingNested) {
                Map<String, Object> mergedChild = new LinkedHashMap<>();
                for (Map.Entry<?, ?> childEntry : existingNested.entrySet()) {
                    if (childEntry.getKey() instanceof String childKey) {
                        mergedChild.put(childKey, childEntry.getValue());
                    }
                }
                mergeUndeclaredRawInputs(rawNested, fullPath, declaredLeafIds, mergedChild);
                target.put(key, mergedChild);
            } else if (!target.containsKey(key)) {
                target.put(key, rawVal);
            }
        }
    }

    /**
     * 将未声明的透传入参预先注入基础求值上下文，使已声明输入的 {@code defaults} 与 {@code dependsOn} 也可引用它们。
     *
     * @param baseContext 原始基础上下文
     * @param undeclaredBase 未声明的透传入参映射
     * @return 增强后的基础上下文
     */
    private static Map<String, Object> enrichBaseContextWithUndeclaredInputs(
        Map<String, Object> baseContext,
        Map<String, Object> undeclaredBase
    ) {
        Map<String, Object> ctx = baseContext == null ? new LinkedHashMap<>() : new LinkedHashMap<>(baseContext);
        if (!undeclaredBase.isEmpty()) {
            Map<String, Object> seedInputs = new LinkedHashMap<>();
            if (ctx.get("inputs") instanceof Map<?, ?> existingInputs) {
                for (Map.Entry<?, ?> entry : existingInputs.entrySet()) {
                    if (entry.getKey() instanceof String key) {
                        seedInputs.put(key, entry.getValue());
                    }
                }
            }
            seedInputs.putAll(undeclaredBase);
            ctx.put("inputs", seedInputs);
        }
        return ctx;
    }

    /**
     * 构造输入依赖求值时的表达式上下文。
     *
     * @param baseContext 基础上下文
     * @param resolvedFlat 已解析完成的输入扁平映射
     * @return 合并后的渲染上下文
     */
    private static Map<String, Object> buildInputRenderContext(
        Map<String, Object> baseContext,
        Map<String, Object> resolvedFlat
    ) {
        Map<String, Object> ctx = new LinkedHashMap<>(baseContext);
        Map<String, Object> mergedInputs = new LinkedHashMap<>();
        if (ctx.get("inputs") instanceof Map<?, ?> seedInputs) {
            for (Map.Entry<?, ?> entry : seedInputs.entrySet()) {
                if (entry.getKey() instanceof String key) {
                    mergedInputs.put(key, entry.getValue());
                }
            }
        }
        mergedInputs.putAll(MapUtils.flattenToNestedMap(resolvedFlat));
        ctx.put("inputs", mergedInputs);
        return ctx;
    }

    /**
     * 判断输入类型是否把空字符串视为有效文本而非缺省。
     *
     * @param type 输入类型
     * @return 文本类型返回 {@code true}
     */
    private static boolean isTextType(Type type) {
        return type == Type.STRING || type == Type.SELECT || type == Type.EMAIL || type == Type.SECRET;
    }

    /**
     * 构造单条约束违例对象。
     *
     * @param input 输入定义对象
     * @param path 字段路径
     * @param message 错误消息
     * @param invalidValue 非法值
     * @return {@link ConstraintViolation} 实例
     */
    @SuppressWarnings("unchecked")
    private static ConstraintViolation<?> violation(Input<?> input, String path, String message, Object invalidValue) {
        String safeMessage = (message == null || message.isBlank()) ? "Invalid input value" : message;
        return ManualConstraintViolation.of(
            safeMessage,
            input,
            (Class<Input<?>>) (Class<?>) Input.class,
            "inputs." + path,
            invalidValue
        );
    }
}
