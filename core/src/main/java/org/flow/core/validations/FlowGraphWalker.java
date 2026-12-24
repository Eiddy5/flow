package org.flow.core.validations;

import java.io.File;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedArrayType;
import java.lang.reflect.AnnotatedParameterizedType;
import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.flow.core.models.property.Property;
import org.flow.core.models.validations.ManualConstraintViolation;
import org.flow.core.utils.PebbleUtil;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;

/**
 * 纯 Java 反射对象图递归校验遍历器。
 * 支持未标注 {@code @Introspected} 的外部插件类、继承链字段、接口 getter 注解、
 * {@code @AssertTrue} 方法、集合/Map/数组级联以及 {@link Property} 静态值解包与动态表达式跳过。
 */
class FlowGraphWalker {
    private static Field propertyValueField;
    private static Field propertyExpressionField;

    static {
        try {
            propertyValueField = Property.class.getDeclaredField("value");
            propertyValueField.setAccessible(true);
            propertyExpressionField = Property.class.getDeclaredField("expression");
            propertyExpressionField.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException("Unable to inspect Property fields", e);
        }
    }

    private FlowConstraintEvaluator constraintEvaluator;
    private FlowStructuralRules structuralRules;

    /**
     * 创建对象图递归遍历器。
     *
     * @param constraintEvaluator 单值与标量约束求值器，不能为 {@code null}
     * @param structuralRules 结构与跨字段规则链，不能为 {@code null}
     */
    FlowGraphWalker(FlowConstraintEvaluator constraintEvaluator, FlowStructuralRules structuralRules) {
        this.constraintEvaluator = constraintEvaluator;
        this.structuralRules = structuralRules;
    }

    /**
     * 对给定根模型对象执行全树递归校验，并返回所有触发的约束违例集合。
     *
     * @param root 待校验的根模型对象，不能为 {@code null}
     * @param <T> 根模型对象类型
     * @return 校验违例集合；全部合法时返回空集合
     */
    @SuppressWarnings("unchecked")
    <T> Set<ConstraintViolation<T>> walk(T root) {
        Set<ConstraintViolation<T>> violations = new LinkedHashSet<>();
        if (root == null) {
            return violations;
        }
        Class<T> rootClass = (Class<T>) root.getClass();
        IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
        visitObject(root, root, rootClass, "", visited, violations);
        return violations;
    }

    /**
     * 递归校验单个复合对象的结构规则、声明字段、受约束 getter 方法与 {@link AssertTrue} 校验方法。
     *
     * @param bean 当前访问的对象
     * @param root 顶层根对象
     * @param rootClass 顶层根对象类型
     * @param currentPath 当前对象对应的属性路径
     * @param visited 已访问对象集合，用于阻断循环引用
     * @param violations 违例输出集合
     * @param <T> 根对象类型
     */
    private <T> void visitObject(
        Object bean,
        T root,
        Class<T> rootClass,
        String currentPath,
        IdentityHashMap<Object, Boolean> visited,
        Set<ConstraintViolation<T>> violations) {
        if (bean == null || isLeafScalarType(bean.getClass()) || isFrameworkInternalClass(bean.getClass())) {
            return;
        }
        if (visited.put(bean, Boolean.TRUE) != null) {
            return;
        }

        // 1. 类级结构规则
        List<String> structuralMessages = structuralRules.validate(bean);
        for (String message : structuralMessages) {
            violations.add(ManualConstraintViolation.of(message, root, rootClass, bean, currentPath, bean));
        }

        // 2. 沿继承链收集并校验全部非静态字段
        Set<String> checkedPropertyAnnotations = new HashSet<>();
        List<Field> fields = collectHierarchyFields(bean.getClass());
        for (Field field : fields) {
            String fieldName = field.getName();
            String fieldPath = appendPath(currentPath, fieldName);
            Object fieldValue = readFieldValue(bean, field);

            Annotation[] fieldAnnotations = collectUniqueAnnotations(field.getAnnotations(), field.getAnnotatedType());
            for (Annotation annotation : fieldAnnotations) {
                if (constraintEvaluator.isSupportedConstraint(annotation)) {
                    checkedPropertyAnnotations.add(constraintKey(fieldName, annotation.annotationType()));
                    constraintEvaluator.evaluateSingle(fieldValue, annotation)
                        .ifPresent(msg -> violations.add(
                            ManualConstraintViolation.of(msg, root, rootClass, bean, fieldPath, fieldValue)
                        ));
                }
            }

            if (fieldValue == null) {
                continue;
            }

            boolean fieldHasValid = hasValidAnnotation(fieldAnnotations);
            AnnotatedType annotatedType = field.getAnnotatedType();
            if (fieldValue instanceof Property<?> property) {
                validatePropertyField(property, annotatedType, fieldHasValid, fieldPath, bean, root, rootClass, visited, violations);
            } else {
                validateNestedValue(fieldValue, annotatedType, fieldHasValid, fieldPath, bean, root, rootClass, visited, violations);
            }
        }

        // 3. 校验无参 @AssertTrue 方法及接口/父类上与字段互补的受约束 getter 方法
        validateConstrainedMethods(bean, root, rootClass, currentPath, checkedPropertyAnnotations, visited, violations);
    }

    /**
     * 解包 {@link Property} 静态值并对其泛型参数上的约束注解与 {@link Valid} 级联执行校验；
     * 若属性为未渲染的动态表达式则直接跳过静态校验。
     *
     * @param property 属性包装对象
     * @param fieldAnnotatedType 字段声明的注解类型
     * @param fieldHasValid 字段本身是否标注了 {@link Valid}
     * @param fieldPath 字段属性路径
     * @param ownerBean 字段所属对象
     * @param root 顶层根对象
     * @param rootClass 顶层根对象类型
     * @param visited 已访问对象集合
     * @param violations 违例输出集合
     * @param <T> 根对象类型
     */
    private <T> void validatePropertyField(
        Property<?> property,
        AnnotatedType fieldAnnotatedType,
        boolean fieldHasValid,
        String fieldPath,
        Object ownerBean,
        T root,
        Class<T> rootClass,
        IdentityHashMap<Object, Boolean> visited,
        Set<ConstraintViolation<T>> violations) {
        AnnotatedType valueAnnotatedType = extractTypeArgument(fieldAnnotatedType, 0);
        PropertyExtraction extraction = extractPropertyValue(property, valueAnnotatedType);
        if (extraction.skipped()) {
            return;
        }
        Object unwrappedValue = extraction.value();
        boolean cascadeValid = fieldHasValid;
        if (valueAnnotatedType != null) {
            Annotation[] typeArgAnnotations = valueAnnotatedType.getAnnotations();
            for (String msg : constraintEvaluator.evaluateAll(unwrappedValue, typeArgAnnotations)) {
                violations.add(ManualConstraintViolation.of(msg, root, rootClass, ownerBean, fieldPath, unwrappedValue));
            }
            if (hasValidAnnotation(typeArgAnnotations)) {
                cascadeValid = true;
            }
        }
        if (unwrappedValue != null) {
            validateNestedValue(
                unwrappedValue,
                valueAnnotatedType,
                cascadeValid,
                fieldPath,
                ownerBean,
                root,
                rootClass,
                visited,
                violations
            );
        }
    }

    /**
     * 递归处理容器类型（{@link Iterable}、{@link Map}、数组、{@link Optional}）以及标注 {@link Valid} 的嵌套对象。
     *
     * @param value 当前待检查值，不能为 {@code null}
     * @param annotatedType 该值对应的反射注解类型，可为 {@code null}
     * @param cascadeValid 外层是否已声明 {@link Valid} 级联
     * @param currentPath 当前路径
     * @param ownerBean 所属容器或宿主对象
     * @param root 顶层根对象
     * @param rootClass 顶层根对象类型
     * @param visited 已访问对象集合
     * @param violations 违例输出集合
     * @param <T> 根对象类型
     */
    private <T> void validateNestedValue(
        Object value,
        AnnotatedType annotatedType,
        boolean cascadeValid,
        String currentPath,
        Object ownerBean,
        T root,
        Class<T> rootClass,
        IdentityHashMap<Object, Boolean> visited,
        Set<ConstraintViolation<T>> violations) {
        if (value instanceof Optional<?> optional) {
            if (optional.isPresent()) {
                AnnotatedType elemType = extractTypeArgument(annotatedType, 0);
                validateElementValue(
                    optional.get(),
                    elemType,
                    cascadeValid,
                    currentPath,
                    ownerBean,
                    root,
                    rootClass,
                    visited,
                    violations
                );
            }
            return;
        }

        if (value instanceof Iterable<?> iterable) {
            AnnotatedType elemType = extractTypeArgument(annotatedType, 0);
            int index = 0;
            for (Object element : iterable) {
                String elemPath = currentPath + "[" + index + "]";
                validateElementValue(
                    element,
                    elemType,
                    cascadeValid,
                    elemPath,
                    element != null ? element : ownerBean,
                    root,
                    rootClass,
                    visited,
                    violations
                );
                index++;
            }
            return;
        }

        if (value instanceof Map<?, ?> map) {
            AnnotatedType keyType = extractTypeArgument(annotatedType, 0);
            AnnotatedType valType = extractTypeArgument(annotatedType, 1);
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object entryKey = entry.getKey();
                Object entryValue = entry.getValue();
                String entryPath = currentPath + "[" + entryKey + "]";
                if (keyType != null) {
                    validateElementValue(
                        entryKey,
                        keyType,
                        false,
                        entryPath,
                        ownerBean,
                        root,
                        rootClass,
                        visited,
                        violations
                    );
                }
                validateElementValue(
                    entryValue,
                    valType,
                    cascadeValid,
                    entryPath,
                    entryValue != null ? entryValue : ownerBean,
                    root,
                    rootClass,
                    visited,
                    violations
                );
            }
            return;
        }

        if (value.getClass().isArray()) {
            AnnotatedType componentType = annotatedType instanceof AnnotatedArrayType arrayType
                ? arrayType.getAnnotatedGenericComponentType()
                : null;
            int length = Array.getLength(value);
            for (int index = 0; index < length; index++) {
                Object element = Array.get(value, index);
                String elemPath = currentPath + "[" + index + "]";
                validateElementValue(
                    element,
                    componentType,
                    cascadeValid,
                    elemPath,
                    element != null ? element : ownerBean,
                    root,
                    rootClass,
                    visited,
                    violations
                );
            }
            return;
        }

        if (cascadeValid) {
            visitObject(value, root, rootClass, currentPath, visited, violations);
        }
    }

    /**
     * 校验容器内的单个元素：先检查该元素类型参数上的注解，再按需级联进入元素对象或下层容器。
     *
     * @param element 容器元素值，允许为 {@code null}
     * @param elementAnnotatedType 元素类型参数对应的 {@link AnnotatedType}，可为 {@code null}
     * @param parentCascade 外层容器是否已开启 {@link Valid} 级联
     * @param elementPath 元素属性路径
     * @param leafBean 违例归属叶子对象
     * @param root 顶层根对象
     * @param rootClass 顶层根对象类型
     * @param visited 已访问对象集合
     * @param violations 违例输出集合
     * @param <T> 根对象类型
     */
    private <T> void validateElementValue(
        Object element,
        AnnotatedType elementAnnotatedType,
        boolean parentCascade,
        String elementPath,
        Object leafBean,
        T root,
        Class<T> rootClass,
        IdentityHashMap<Object, Boolean> visited,
        Set<ConstraintViolation<T>> violations) {
        boolean elemCascade = parentCascade;
        if (elementAnnotatedType != null) {
            Annotation[] elemAnnotations = elementAnnotatedType.getAnnotations();
            for (String msg : constraintEvaluator.evaluateAll(element, elemAnnotations)) {
                violations.add(ManualConstraintViolation.of(msg, root, rootClass, leafBean, elementPath, element));
            }
            if (hasValidAnnotation(elemAnnotations)) {
                elemCascade = true;
            }
        }
        if (element == null) {
            return;
        }
        if (element instanceof Property<?> property) {
            validatePropertyField(
                property,
                elementAnnotatedType,
                elemCascade,
                elementPath,
                leafBean,
                root,
                rootClass,
                visited,
                violations
            );
            return;
        }
        validateNestedValue(
            element,
            elementAnnotatedType,
            elemCascade,
            elementPath,
            leafBean,
            root,
            rootClass,
            visited,
            violations
        );
    }

    /**
     * 扫描并执行类层次与所有接口上的无参 {@link AssertTrue} 校验方法及与字段互补的受约束 getter 方法。
     *
     * @param bean 当前被校验对象
     * @param root 顶层根对象
     * @param rootClass 顶层根对象类型
     * @param currentPath 当前路径
     * @param checkedPropertyAnnotations 字段阶段已执行过的 {@code 属性名#注解类} 键集合
     * @param visited 已访问对象集合
     * @param violations 违例输出集合
     * @param <T> 根对象类型
     */
    private <T> void validateConstrainedMethods(
        Object bean,
        T root,
        Class<T> rootClass,
        String currentPath,
        Set<String> checkedPropertyAnnotations,
        IdentityHashMap<Object, Boolean> visited,
        Set<ConstraintViolation<T>> violations) {
        Map<String, List<Annotation>> methodAnnotationsByName = collectMethodConstraints(bean.getClass());
        for (Map.Entry<String, List<Annotation>> entry : methodAnnotationsByName.entrySet()) {
            String methodName = entry.getKey();
            List<Annotation> annotations = entry.getValue();
            String propName = derivePropertyName(methodName);

            List<Annotation> pendingAnnotations = new ArrayList<>();
            boolean hasValid = false;
            for (Annotation annotation : annotations) {
                if (annotation instanceof Valid) {
                    hasValid = true;
                    continue;
                }
                if (annotation instanceof AssertTrue) {
                    pendingAnnotations.add(annotation);
                    continue;
                }
                if (constraintEvaluator.isSupportedConstraint(annotation)) {
                    String key = constraintKey(propName, annotation.annotationType());
                    if (checkedPropertyAnnotations.add(key)) {
                        pendingAnnotations.add(annotation);
                    }
                }
            }

            if (pendingAnnotations.isEmpty() && !hasValid) {
                continue;
            }

            Method executableMethod = findZeroArgMethod(bean.getClass(), methodName);
            if (executableMethod == null) {
                continue;
            }
            Object returnValue = invokeZeroArgMethod(bean, executableMethod);
            String propPath = appendPath(currentPath, propName);

            for (Annotation annotation : pendingAnnotations) {
                constraintEvaluator.evaluateSingle(returnValue, annotation)
                    .ifPresent(msg -> violations.add(
                        ManualConstraintViolation.of(msg, root, rootClass, bean, propPath, returnValue)
                    ));
            }
            if (hasValid && returnValue != null) {
                validateNestedValue(
                    returnValue,
                    executableMethod.getAnnotatedReturnType(),
                    true,
                    propPath,
                    bean,
                    root,
                    rootClass,
                    visited,
                    violations
                );
            }
        }
    }

    /**
     * 沿类继承链与全部接口收集带有约束注解或 {@link Valid} 的无参实例方法注解映射。
     *
     * @param startClass 起始类型
     * @return 方法名到去重注解列表的映射
     */
    private Map<String, List<Annotation>> collectMethodConstraints(Class<?> startClass) {
        Map<String, List<Annotation>> result = new LinkedHashMap<>();
        Set<Class<?>> visitedTypes = new HashSet<>();
        Deque<Class<?>> queue = new ArrayDeque<>();
        queue.add(startClass);

        while (!queue.isEmpty()) {
            Class<?> current = queue.poll();
            if (current == null || current == Object.class || !visitedTypes.add(current)) {
                continue;
            }
            if (isFrameworkInternalClass(current)) {
                continue;
            }
            for (Method method : current.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers())
                    || method.isSynthetic()
                    || method.isBridge()
                    || method.getParameterCount() != 0
                    || method.getReturnType() == Void.TYPE) {
                    continue;
                }
                Annotation[] annotations = collectUniqueAnnotations(method.getAnnotations(), method.getAnnotatedReturnType());
                List<Annotation> relevant = new ArrayList<>();
                for (Annotation annotation : annotations) {
                    if (annotation instanceof Valid || constraintEvaluator.isSupportedConstraint(annotation)) {
                        relevant.add(annotation);
                    }
                }
                if (!relevant.isEmpty()) {
                    List<Annotation> existing = result.computeIfAbsent(method.getName(), ignored -> new ArrayList<>());
                    for (Annotation candidate : relevant) {
                        boolean alreadyPresent = existing.stream()
                            .anyMatch(a -> a.annotationType().equals(candidate.annotationType()));
                        if (!alreadyPresent) {
                            existing.add(candidate);
                        }
                    }
                }
            }
            if (current.getSuperclass() != null && current.getSuperclass() != Object.class) {
                queue.add(current.getSuperclass());
            }
            for (Class<?> iface : current.getInterfaces()) {
                queue.add(iface);
            }
        }
        return result;
    }

    /**
     * 沿类继承链查找指定名称的无参实例方法并设置可访问。
     *
     * @param clazz 目标类
     * @param methodName 方法名
     * @return 找到的 {@link Method}，不存在时返回 {@code null}
     */
    private Method findZeroArgMethod(Class<?> clazz, String methodName) {
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            try {
                Method method = current.getDeclaredMethod(methodName);
                if (!Modifier.isStatic(method.getModifiers()) && !method.isBridge()) {
                    method.setAccessible(true);
                    return method;
                }
            } catch (NoSuchMethodException ignored) {
                // 继续向上查找父类
            }
            current = current.getSuperclass();
        }
        try {
            Method publicMethod = clazz.getMethod(methodName);
            publicMethod.setAccessible(true);
            return publicMethod;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    /**
     * 安全调用无参实例方法并返回结果。
     *
     * @param bean 目标对象实例
     * @param method 无参方法
     * @return 方法返回值；若调用失败则抛出 {@link IllegalStateException}
     */
    private Object invokeZeroArgMethod(Object bean, Method method) {
        try {
            return method.invoke(bean);
        } catch (Exception e) {
            throw new IllegalStateException(
                "Failed to invoke validation method " + method.getDeclaringClass().getName() + "#" + method.getName(),
                e
            );
        }
    }

    /**
     * 沿类继承链收集全部非静态、非合成实例字段（子类同名字段覆盖父类）。
     *
     * @param startClass 起始类型
     * @return 按类层次顺序排列的字段列表
     */
    private List<Field> collectHierarchyFields(Class<?> startClass) {
        List<Field> fields = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();
        Class<?> current = startClass;
        while (current != null && current != Object.class && !isFrameworkInternalClass(current)) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                if (seenNames.add(field.getName())) {
                    field.setAccessible(true);
                    fields.add(field);
                }
            }
            current = current.getSuperclass();
        }
        return fields;
    }

    /**
     * 反射读取指定对象的字段值。
     *
     * @param bean 目标对象实例
     * @param field 已设置可访问的字段对象
     * @return 字段当前值
     */
    private Object readFieldValue(Object bean, Field field) {
        try {
            return field.get(bean);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(
                "Failed to read field " + field.getDeclaringClass().getName() + "#" + field.getName(),
                e
            );
        }
    }

    /**
     * 解包 {@link Property} 的静态值；若为未渲染的动态表达式则返回跳过标记。
     *
     * @param property 属性实例
     * @param valueAnnotatedType 属性泛型参数的注解类型，可为 {@code null}
     * @return 解包结果 {@link PropertyExtraction}
     */
    private PropertyExtraction extractPropertyValue(Property<?> property, AnnotatedType valueAnnotatedType) {
        try {
            Object directValue = propertyValueField.get(property);
            if (directValue != null) {
                return PropertyExtraction.from(false, directValue);
            }
            String expression = (String) propertyExpressionField.get(property);
            if (expression == null) {
                return PropertyExtraction.from(false, null);
            }
            if (PebbleUtil.containsOpeningBlockDelimiter(expression)) {
                return PropertyExtraction.from(true, null);
            }
            Class<?> targetClass = resolveRawClass(valueAnnotatedType);
            return tryParseStaticLiteral(expression, targetClass);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Unable to read Property internals", e);
        }
    }

    /**
     * 将不含动态表达式的静态字符串字面量按目标标量类型解析，用于覆盖反序列化场景下的静态约束检查。
     *
     * @param literal 静态字符串字面量
     * @param targetClass 目标类型，可为 {@code null}
     * @return 解析成功时返回未跳过的结果，复杂类型或不可解析字面量返回跳过标记
     */
    private PropertyExtraction tryParseStaticLiteral(String literal, Class<?> targetClass) {
        if (targetClass == null) {
            return PropertyExtraction.from(true, null);
        }
        try {
            if (targetClass == String.class || targetClass == CharSequence.class) {
                return PropertyExtraction.from(false, literal);
            }
            if (targetClass == Duration.class) {
                return PropertyExtraction.from(false, Duration.parse(literal.trim()));
            }
            if (targetClass == Integer.class || targetClass == int.class) {
                return PropertyExtraction.from(false, Integer.valueOf(literal.trim()));
            }
            if (targetClass == Long.class || targetClass == long.class) {
                return PropertyExtraction.from(false, Long.valueOf(literal.trim()));
            }
            if (targetClass == Short.class || targetClass == short.class) {
                return PropertyExtraction.from(false, Short.valueOf(literal.trim()));
            }
            if (targetClass == Byte.class || targetClass == byte.class) {
                return PropertyExtraction.from(false, Byte.valueOf(literal.trim()));
            }
            if (targetClass == Double.class || targetClass == double.class) {
                return PropertyExtraction.from(false, Double.valueOf(literal.trim()));
            }
            if (targetClass == Float.class || targetClass == float.class) {
                return PropertyExtraction.from(false, Float.valueOf(literal.trim()));
            }
            if (targetClass == BigDecimal.class) {
                return PropertyExtraction.from(false, new BigDecimal(literal.trim()));
            }
            if (targetClass == BigInteger.class) {
                return PropertyExtraction.from(false, new BigInteger(literal.trim()));
            }
            if (targetClass == Boolean.class || targetClass == boolean.class) {
                String trimmed = literal.trim();
                if ("true".equalsIgnoreCase(trimmed) || "false".equalsIgnoreCase(trimmed)) {
                    return PropertyExtraction.from(false, Boolean.valueOf(trimmed));
                }
            }
        } catch (Exception ignored) {
            return PropertyExtraction.from(true, null);
        }
        return PropertyExtraction.from(true, null);
    }

    /**
     * 提取参数化注解类型中指定下标的泛型参数 {@link AnnotatedType}。
     *
     * @param annotatedType 外层注解类型，可为 {@code null}
     * @param index 类型参数索引（从 0 开始）
     * @return 对应位置的 {@link AnnotatedType}，非参数化类型或越界时返回 {@code null}
     */
    private AnnotatedType extractTypeArgument(AnnotatedType annotatedType, int index) {
        if (annotatedType instanceof AnnotatedParameterizedType parameterized) {
            AnnotatedType[] args = parameterized.getAnnotatedActualTypeArguments();
            if (index >= 0 && index < args.length) {
                return args[index];
            }
        }
        return null;
    }

    /**
     * 解析 {@link AnnotatedType} 对应的原始 {@link Class}。
     *
     * @param annotatedType 注解类型，可为 {@code null}
     * @return 原始类对象，无法确定时返回 {@code null}
     */
    private Class<?> resolveRawClass(AnnotatedType annotatedType) {
        if (annotatedType == null) {
            return null;
        }
        Type raw = annotatedType.getType();
        if (raw instanceof Class<?> clazz) {
            return clazz;
        }
        if (raw instanceof ParameterizedType parameterized && parameterized.getRawType() instanceof Class<?> clazz) {
            return clazz;
        }
        return null;
    }

    /**
     * 合并声明元素注解与 {@code TYPE_USE} 注解并按注解类型去重。
     *
     * @param primaryAnnotations 声明元素上的注解数组
     * @param annotatedType 关联的注解类型，可为 {@code null}
     * @return 去重后的注解数组
     */
    private Annotation[] collectUniqueAnnotations(Annotation[] primaryAnnotations, AnnotatedType annotatedType) {
        Map<Class<? extends Annotation>, Annotation> merged = new LinkedHashMap<>();
        if (primaryAnnotations != null) {
            for (Annotation annotation : primaryAnnotations) {
                merged.putIfAbsent(annotation.annotationType(), annotation);
            }
        }
        if (annotatedType != null) {
            for (Annotation annotation : annotatedType.getAnnotations()) {
                merged.putIfAbsent(annotation.annotationType(), annotation);
            }
        }
        return merged.values().toArray(new Annotation[0]);
    }

    /**
     * 检查注解数组中是否包含 {@link Valid}。
     *
     * @param annotations 注解数组
     * @return 包含 {@link Valid} 时返回 {@code true}
     */
    private boolean hasValidAnnotation(Annotation[] annotations) {
        if (annotations == null) {
            return false;
        }
        for (Annotation annotation : annotations) {
            if (annotation instanceof Valid) {
                return true;
            }
        }
        return false;
    }

    /**
     * 依据 JavaBean 命名约定从方法名推导属性名（如 {@code getId} 推导为 {@code id}，{@code isValid} 推导为 {@code valid}）。
     *
     * @param methodName 方法名
     * @return 推导得到的属性名
     */
    private String derivePropertyName(String methodName) {
        if (methodName.startsWith("get") && methodName.length() > 3) {
            return Character.toLowerCase(methodName.charAt(3)) + methodName.substring(4);
        }
        if (methodName.startsWith("is") && methodName.length() > 2) {
            return Character.toLowerCase(methodName.charAt(2)) + methodName.substring(3);
        }
        return methodName;
    }

    /**
     * 拼接属性路径段。
     *
     * @param base 基础路径，允许为空字符串
     * @param segment 新增路径段
     * @return 拼接后的属性路径
     */
    private String appendPath(String base, String segment) {
        if (base == null || base.isEmpty()) {
            return segment;
        }
        return base + "." + segment;
    }

    /**
     * 构造属性约束去重键，避免字段与 getter 方法重复执行同类约束。
     *
     * @param propertyName 属性名
     * @param annotationType 约束注解类型
     * @return 唯一去重键
     */
    private String constraintKey(String propertyName, Class<? extends Annotation> annotationType) {
        return propertyName + "#" + annotationType.getName();
    }

    /**
     * 判断目标类是否为无需继续递归内部字段的基础标量或时间/路径值类型。
     *
     * @param clazz 待判定类型
     * @return 为标量叶类型时返回 {@code true}
     */
    private boolean isLeafScalarType(Class<?> clazz) {
        return clazz.isPrimitive()
            || clazz.isEnum()
            || CharSequence.class.isAssignableFrom(clazz)
            || Number.class.isAssignableFrom(clazz)
            || clazz == Boolean.class
            || clazz == Character.class
            || clazz == Class.class
            || clazz == Duration.class
            || clazz == Instant.class
            || clazz == LocalDate.class
            || clazz == LocalTime.class
            || clazz == LocalDateTime.class
            || clazz == ZonedDateTime.class
            || clazz == OffsetDateTime.class
            || clazz == ZoneId.class
            || clazz == URI.class
            || clazz == URL.class
            || clazz == File.class
            || Path.class.isAssignableFrom(clazz)
            || clazz == UUID.class
            || clazz == Locale.class
            || clazz == Date.class
            || clazz == java.util.regex.Pattern.class;
    }

    /**
     * 判断目标类是否属于 JDK 或外部基础框架内部类型，不应反射扫描其内部实现字段。
     *
     * @param clazz 待判定类型
     * @return 为基础库内部类型时返回 {@code true}
     */
    private boolean isFrameworkInternalClass(Class<?> clazz) {
        String name = clazz.getName();
        return name.startsWith("java.")
            || name.startsWith("javax.")
            || name.startsWith("jakarta.")
            || name.startsWith("sun.")
            || name.startsWith("jdk.")
            || name.startsWith("io.micronaut.")
            || name.startsWith("com.fasterxml.");
    }

    /**
     * {@link Property} 静态值提取结果记录。
     *
     * @param skipped 是否因为动态表达式或无法静态解析而跳过校验
     * @param value 解包得到的静态值，允许为 {@code null}
     */
    private record PropertyExtraction(boolean skipped, Object value) {
        /**
         * 构造属性静态值提取结果。
         *
         * @param skipped 是否跳过静态校验
         * @param value 解包后的值
         * @return 新的 {@link PropertyExtraction} 实例
         */
        static PropertyExtraction from(boolean skipped, Object value) {
            return new PropertyExtraction(skipped, value);
        }
    }
}
