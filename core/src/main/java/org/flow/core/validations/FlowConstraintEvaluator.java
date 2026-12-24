package org.flow.core.validations;

import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.text.SimpleDateFormat;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.PatternSyntaxException;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.flow.core.models.Label;
import org.flow.core.utils.RegexUtils;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * 纯 Java 约束注解求值器，负责执行 12 个标准 Jakarta 字段注解与全部 Flow 标量注解的校验逻辑。
 * 本类不注册为 Micronaut Bean，也不实现任何 {@code ConstraintValidator} 接口，确保宿主容器零污染。
 */
class FlowConstraintEvaluator {
    private static final int RFC1123_MAX_LENGTH = 64;
    private static final String RFC1123_REGEX = "^[a-z0-9]([a-z0-9-]{0,62}[a-z0-9])?$";
    private static final String JAKARTA_TEMPLATE_PREFIX = "{jakarta.validation.";

    private static java.util.regex.Pattern rfc1123Pattern = java.util.regex.Pattern.compile(RFC1123_REGEX);
    private static ObjectMapper jsonMapper = new ObjectMapper();

    /**
     * 针对单个待检值执行给定注解列表中的所有已支持约束检查，并返回全部失败消息。
     *
     * @param value 待校验的值，允许为 {@code null}
     * @param annotations 标注在字段、方法或类型参数上的注解数组，为 {@code null} 时返回空列表
     * @return 校验失败消息列表；全部通过时返回空列表
     */
    List<String> evaluateAll(Object value, Annotation[] annotations) {
        List<String> messages = new ArrayList<>();
        if (annotations == null || annotations.length == 0) {
            return messages;
        }
        for (Annotation annotation : annotations) {
            evaluateSingle(value, annotation).ifPresent(messages::add);
        }
        return messages;
    }

    /**
     * 判断给定注解是否属于本求值器支持的单值或标量约束注解。
     *
     * @param annotation 待判定的注解实例，允许为 {@code null}
     * @return 若为受支持的约束注解则返回 {@code true}，否则返回 {@code false}
     */
    boolean isSupportedConstraint(Annotation annotation) {
        if (annotation == null) {
            return false;
        }
        return annotation instanceof NotNull
            || annotation instanceof NotBlank
            || annotation instanceof NotEmpty
            || annotation instanceof Min
            || annotation instanceof Max
            || annotation instanceof Positive
            || annotation instanceof PositiveOrZero
            || annotation instanceof Size
            || annotation instanceof Pattern
            || annotation instanceof Digits
            || annotation instanceof AssertTrue
            || annotation instanceof Null
            || annotation instanceof DurationMin
            || annotation instanceof DurationMax
            || annotation instanceof TimezoneId
            || annotation instanceof Regex
            || annotation instanceof SafeRegexValidation
            || annotation instanceof Rfc1123Label
            || annotation instanceof JsonString
            || annotation instanceof DateFormat
            || annotation instanceof NoSystemLabelValidation;
    }

    /**
     * 针对单个值与单个约束注解执行校验，通过时返回空 {@link Optional}，失败时返回格式化后的违例消息。
     *
     * @param value 待校验的值，允许为 {@code null}
     * @param annotation 约束注解实例，不能为 {@code null}
     * @return 校验失败时的错误消息；通过或注解不受支持时返回空 {@link Optional}
     */
    Optional<String> evaluateSingle(Object value, Annotation annotation) {
        if (annotation instanceof NotNull notNull) {
            return checkNotNull(value, notNull);
        }
        if (annotation instanceof NotBlank notBlank) {
            return checkNotBlank(value, notBlank);
        }
        if (annotation instanceof NotEmpty notEmpty) {
            return checkNotEmpty(value, notEmpty);
        }
        if (annotation instanceof Min min) {
            return checkMin(value, min);
        }
        if (annotation instanceof Max max) {
            return checkMax(value, max);
        }
        if (annotation instanceof Positive positive) {
            return checkPositive(value, positive);
        }
        if (annotation instanceof PositiveOrZero positiveOrZero) {
            return checkPositiveOrZero(value, positiveOrZero);
        }
        if (annotation instanceof Size size) {
            return checkSize(value, size);
        }
        if (annotation instanceof Pattern pattern) {
            return checkPattern(value, pattern);
        }
        if (annotation instanceof Digits digits) {
            return checkDigits(value, digits);
        }
        if (annotation instanceof AssertTrue assertTrue) {
            return checkAssertTrue(value, assertTrue);
        }
        if (annotation instanceof Null nullAnnotation) {
            return checkNull(value, nullAnnotation);
        }
        if (annotation instanceof DurationMin durationMin) {
            return checkDurationMin(value, durationMin);
        }
        if (annotation instanceof DurationMax durationMax) {
            return checkDurationMax(value, durationMax);
        }
        if (annotation instanceof TimezoneId timezoneId) {
            return checkTimezoneId(value, timezoneId);
        }
        if (annotation instanceof Regex regex) {
            return checkRegex(value, regex);
        }
        if (annotation instanceof SafeRegexValidation safeRegex) {
            return checkSafeRegex(value, safeRegex);
        }
        if (annotation instanceof Rfc1123Label rfc1123Label) {
            return checkRfc1123Label(value, rfc1123Label);
        }
        if (annotation instanceof JsonString jsonString) {
            return checkJsonString(value, jsonString);
        }
        if (annotation instanceof DateFormat dateFormat) {
            return checkDateFormat(value, dateFormat);
        }
        if (annotation instanceof NoSystemLabelValidation noSystemLabel) {
            return checkNoSystemLabel(value, noSystemLabel);
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link NotNull} 约束。
     *
     * @param value 待校验的值
     * @param annotation 注解实例
     * @return 为 {@code null} 时返回错误消息，否则返回空
     */
    private Optional<String> checkNotNull(Object value, NotNull annotation) {
        if (value == null) {
            return Optional.of(resolveMessage(annotation.message(), "must not be null", value, Map.of()));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link NotBlank} 约束，要求字符序列非空且至少包含一个非空白字符。
     *
     * @param value 待校验的值
     * @param annotation 注解实例
     * @return 为空或全空白时返回错误消息，否则返回空
     */
    private Optional<String> checkNotBlank(Object value, NotBlank annotation) {
        if (value == null) {
            return Optional.of(resolveMessage(annotation.message(), "must not be blank", null, Map.of()));
        }
        if (value instanceof CharSequence charSequence && charSequence.toString().trim().isEmpty()) {
            return Optional.of(resolveMessage(annotation.message(), "must not be blank", value, Map.of()));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link NotEmpty} 约束，支持字符序列、集合、Map 与数组。
     *
     * @param value 待校验的值
     * @param annotation 注解实例
     * @return 为空或元素数量为 0 时返回错误消息，否则返回空
     */
    private Optional<String> checkNotEmpty(Object value, NotEmpty annotation) {
        if (value == null) {
            return Optional.of(resolveMessage(annotation.message(), "must not be empty", null, Map.of()));
        }
        int length = measureSize(value);
        if (length == 0) {
            return Optional.of(resolveMessage(annotation.message(), "must not be empty", value, Map.of()));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link Min} 数值下界约束；按 Jakarta 规范，{@code null} 值直接通过。
     *
     * @param value 待校验的数值或数字字符串
     * @param annotation 注解实例
     * @return 小于最小值时返回错误消息，否则返回空
     */
    private Optional<String> checkMin(Object value, Min annotation) {
        if (value == null) {
            return Optional.empty();
        }
        BigDecimal number = toBigDecimal(value);
        if (number == null) {
            return Optional.empty();
        }
        if (number.compareTo(BigDecimal.valueOf(annotation.value())) < 0) {
            String defaultMessage = "must be greater than or equal to " + annotation.value();
            return Optional.of(resolveMessage(
                annotation.message(),
                defaultMessage,
                value,
                Map.of("value", String.valueOf(annotation.value()))
            ));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link Max} 数值上界约束；按 Jakarta 规范，{@code null} 值直接通过。
     *
     * @param value 待校验的数值或数字字符串
     * @param annotation 注解实例
     * @return 大于最大值时返回错误消息，否则返回空
     */
    private Optional<String> checkMax(Object value, Max annotation) {
        if (value == null) {
            return Optional.empty();
        }
        BigDecimal number = toBigDecimal(value);
        if (number == null) {
            return Optional.empty();
        }
        if (number.compareTo(BigDecimal.valueOf(annotation.value())) > 0) {
            String defaultMessage = "must be less than or equal to " + annotation.value();
            return Optional.of(resolveMessage(
                annotation.message(),
                defaultMessage,
                value,
                Map.of("value", String.valueOf(annotation.value()))
            ));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link Positive} 严格正数约束；{@code null} 值直接通过。
     *
     * @param value 待校验的数值
     * @param annotation 注解实例
     * @return 小于等于 0 时返回错误消息，否则返回空
     */
    private Optional<String> checkPositive(Object value, Positive annotation) {
        if (value == null) {
            return Optional.empty();
        }
        BigDecimal number = toBigDecimal(value);
        if (number != null && number.compareTo(BigDecimal.ZERO) <= 0) {
            return Optional.of(resolveMessage(annotation.message(), "must be greater than 0", value, Map.of()));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link PositiveOrZero} 非负数约束；{@code null} 值直接通过。
     *
     * @param value 待校验的数值
     * @param annotation 注解实例
     * @return 小于 0 时返回错误消息，否则返回空
     */
    private Optional<String> checkPositiveOrZero(Object value, PositiveOrZero annotation) {
        if (value == null) {
            return Optional.empty();
        }
        BigDecimal number = toBigDecimal(value);
        if (number != null && number.compareTo(BigDecimal.ZERO) < 0) {
            return Optional.of(resolveMessage(
                annotation.message(),
                "must be greater than or equal to 0",
                value,
                Map.of()
            ));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link Size} 长度或元素个数范围约束；{@code null} 值直接通过。
     *
     * @param value 待校验的字符序列、集合、Map 或数组
     * @param annotation 注解实例
     * @return 大小不在 {@code [min, max]} 闭区间内时返回错误消息，否则返回空
     */
    private Optional<String> checkSize(Object value, Size annotation) {
        if (value == null) {
            return Optional.empty();
        }
        int size = measureSize(value);
        if (size < 0) {
            return Optional.empty();
        }
        if (size < annotation.min() || size > annotation.max()) {
            String defaultMessage = "size must be between " + annotation.min() + " and " + annotation.max();
            return Optional.of(resolveMessage(
                annotation.message(),
                defaultMessage,
                value,
                Map.of(
                    "min", String.valueOf(annotation.min()),
                    "max", String.valueOf(annotation.max())
                )
            ));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link Pattern} 正则表达式匹配约束；{@code null} 值直接通过。
     *
     * @param value 待校验的字符序列
     * @param annotation 注解实例
     * @return 不匹配指定正则时返回错误消息，否则返回空
     */
    private Optional<String> checkPattern(Object value, Pattern annotation) {
        if (value == null) {
            return Optional.empty();
        }
        if (!(value instanceof CharSequence charSequence)) {
            return Optional.empty();
        }
        int flags = 0;
        for (Pattern.Flag flag : annotation.flags()) {
            flags |= flag.getValue();
        }
        java.util.regex.Pattern compiled = java.util.regex.Pattern.compile(annotation.regexp(), flags);
        if (!compiled.matcher(charSequence).matches()) {
            String defaultMessage = "must match \"" + annotation.regexp() + "\"";
            return Optional.of(resolveMessage(
                annotation.message(),
                defaultMessage,
                value,
                Map.of("regexp", annotation.regexp())
            ));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link Digits} 整数位与小数位上限约束；{@code null} 值直接通过。
     *
     * @param value 待校验的数值或数字字符串
     * @param annotation 注解实例
     * @return 整数位或小数位超出上限或无法解析为数值时返回错误消息，否则返回空
     */
    private Optional<String> checkDigits(Object value, Digits annotation) {
        if (value == null) {
            return Optional.empty();
        }
        BigDecimal number = toBigDecimal(value);
        if (number == null) {
            String defaultMessage = "numeric value out of bounds (<" + annotation.integer() + " digits>.<"
                + annotation.fraction() + " digits> expected)";
            return Optional.of(resolveMessage(
                annotation.message(),
                defaultMessage,
                value,
                Map.of(
                    "integer", String.valueOf(annotation.integer()),
                    "fraction", String.valueOf(annotation.fraction())
                )
            ));
        }
        BigDecimal normalized = number.stripTrailingZeros();
        int integerPartLength = normalized.precision() - normalized.scale();
        if (integerPartLength < 0) {
            integerPartLength = 0;
        }
        int fractionPartLength = Math.max(normalized.scale(), 0);
        if (integerPartLength > annotation.integer() || fractionPartLength > annotation.fraction()) {
            String defaultMessage = "numeric value out of bounds (<" + annotation.integer() + " digits>.<"
                + annotation.fraction() + " digits> expected)";
            return Optional.of(resolveMessage(
                annotation.message(),
                defaultMessage,
                value,
                Map.of(
                    "integer", String.valueOf(annotation.integer()),
                    "fraction", String.valueOf(annotation.fraction())
                )
            ));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link AssertTrue} 布尔真值约束；按 Jakarta 规范，{@code null} 值直接通过。
     *
     * @param value 待校验的布尔值
     * @param annotation 注解实例
     * @return 为 {@link Boolean#FALSE} 时返回错误消息，否则返回空
     */
    private Optional<String> checkAssertTrue(Object value, AssertTrue annotation) {
        if (value == null) {
            return Optional.empty();
        }
        if (value instanceof Boolean bool && !bool) {
            return Optional.of(resolveMessage(annotation.message(), "must be true", value, Map.of()));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link Null} 空值约束。
     *
     * @param value 待校验的值
     * @param annotation 注解实例
     * @return 非 {@code null} 时返回错误消息，否则返回空
     */
    private Optional<String> checkNull(Object value, Null annotation) {
        if (value != null) {
            return Optional.of(resolveMessage(annotation.message(), "must be null", value, Map.of()));
        }
        return Optional.empty();
    }

    /**
     * 校验 Flow 自定义 {@link DurationMin} 约束，精确读取注解的 {@link DurationMin#min()} 边界值。
     *
     * @param value 待校验的 {@link Duration} 对象，允许为 {@code null}
     * @param annotation 注解实例
     * @return 时长小于最小允许值时返回错误消息，否则返回空
     */
    private Optional<String> checkDurationMin(Object value, DurationMin annotation) {
        if (value == null || !(value instanceof Duration duration)) {
            return Optional.empty();
        }
        String minText = annotation.min();
        Duration minDuration = Duration.parse(minText);
        if (duration.compareTo(minDuration) < 0) {
            String defaultMessage = "duration '" + duration + "' must be at least " + minText;
            return Optional.of(resolveCustomMessage(
                annotation.message(),
                "duration must be at least {min}",
                defaultMessage,
                duration,
                Map.of("min", minText)
            ));
        }
        return Optional.empty();
    }

    /**
     * 校验 Flow 自定义 {@link DurationMax} 约束，精确读取注解的 {@link DurationMax#max()} 边界值。
     *
     * @param value 待校验的 {@link Duration} 对象，允许为 {@code null}
     * @param annotation 注解实例
     * @return 时长大于最大允许值时返回错误消息，否则返回空
     */
    private Optional<String> checkDurationMax(Object value, DurationMax annotation) {
        if (value == null || !(value instanceof Duration duration)) {
            return Optional.empty();
        }
        String maxText = annotation.max();
        Duration maxDuration = Duration.parse(maxText);
        if (duration.compareTo(maxDuration) > 0) {
            String defaultMessage = "duration '" + duration + "' must not exceed " + maxText;
            return Optional.of(resolveCustomMessage(
                annotation.message(),
                "duration must not exceed {max}",
                defaultMessage,
                duration,
                Map.of("max", maxText)
            ));
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link TimezoneId} 时区标识合法性。
     *
     * @param value 待校验的时区 ID 字符串，允许为 {@code null}
     * @param annotation 注解实例
     * @return 无法解析为合法 {@link ZoneId} 时返回错误消息，否则返回空
     */
    private Optional<String> checkTimezoneId(Object value, TimezoneId annotation) {
        if (value == null || !(value instanceof String timezone)) {
            return Optional.empty();
        }
        try {
            ZoneId.of(timezone);
            return Optional.empty();
        } catch (DateTimeException e) {
            String defaultMessage = "timezone '(" + timezone + ")' is not a valid time-zone ID";
            return Optional.of(resolveCustomMessage(
                annotation.message(),
                "invalid timezone ({validatedValue})",
                defaultMessage,
                timezone,
                Map.of()
            ));
        }
    }

    /**
     * 校验 {@link Regex} 正则语法合法性。
     *
     * @param value 待校验的正则字符串，允许为 {@code null}
     * @param annotation 注解实例
     * @return 编译正则抛出 {@link PatternSyntaxException} 时返回错误消息，否则返回空
     */
    private Optional<String> checkRegex(Object value, Regex annotation) {
        if (value == null || !(value instanceof String regex)) {
            return Optional.empty();
        }
        try {
            java.util.regex.Pattern.compile(regex);
            return Optional.empty();
        } catch (PatternSyntaxException e) {
            String defaultMessage = "invalid pattern [" + regex + "]";
            return Optional.of(resolveCustomMessage(
                annotation.message(),
                "invalid pattern ({validatedValue})",
                defaultMessage,
                regex,
                Map.of()
            ));
        }
    }

    /**
     * 校验 {@link SafeRegexValidation} 防回溯安全正则约束。
     *
     * @param value 待校验的正则字符串，允许为 {@code null}
     * @param annotation 注解实例
     * @return 正则超长、易发生灾难性回溯或存在语法错误时返回错误消息，否则返回空
     */
    private Optional<String> checkSafeRegex(Object value, SafeRegexValidation annotation) {
        if (value == null || !(value instanceof String regex)) {
            return Optional.empty();
        }
        if (!RegexUtils.isSafeUserRegex(regex)) {
            return Optional.of(interpolate(annotation.message(), regex, Map.of()));
        }
        Optional<String> syntaxError = RegexUtils.syntaxError(regex);
        if (syntaxError.isPresent()) {
            return Optional.of("invalid regex pattern '" + regex + "': " + syntaxError.get());
        }
        return Optional.empty();
    }

    /**
     * 校验 {@link Rfc1123Label} 主机名标签格式约束。
     *
     * @param value 待校验的标签字符串，允许为 {@code null}
     * @param annotation 注解实例
     * @return 不符合 RFC 1123 标签格式时返回错误消息，否则返回空
     */
    private Optional<String> checkRfc1123Label(Object value, Rfc1123Label annotation) {
        if (value == null || !(value instanceof String label)) {
            return Optional.empty();
        }
        if (!isValidRfc1123Label(label)) {
            return Optional.of(interpolate(annotation.message(), label, Map.of()));
        }
        return Optional.empty();
    }

    /**
     * 判断字符串是否为合法的 RFC 1123 标签。
     *
     * @param value 待检查的字符串
     * @return 非 {@code null}、长度不超过 64 且匹配 RFC 1123 正则时返回 {@code true}
     */
    static boolean isValidRfc1123Label(String value) {
        return value != null && value.length() <= RFC1123_MAX_LENGTH && rfc1123Pattern.matcher(value).matches();
    }

    /**
     * 校验 {@link JsonString} JSON 语法合法性。
     *
     * @param value 待校验的 JSON 字符串，允许为 {@code null}
     * @param annotation 注解实例
     * @return 解析 JSON 失败时返回错误消息，否则返回空
     */
    private Optional<String> checkJsonString(Object value, JsonString annotation) {
        if (value == null || !(value instanceof String json)) {
            return Optional.empty();
        }
        try {
            jsonMapper.readTree(json);
            return Optional.empty();
        } catch (IOException e) {
            String defaultMessage = "invalid json '(" + json + ")': " + e.getMessage();
            return Optional.of(resolveCustomMessage(
                annotation.message(),
                "invalid json ({validatedValue})",
                defaultMessage,
                json,
                Map.of()
            ));
        }
    }

    /**
     * 校验 {@link DateFormat} 日期格式字符串合法性。
     *
     * @param value 待校验的日期格式模板，允许为 {@code null}
     * @param annotation 注解实例
     * @return 无法构造 {@link SimpleDateFormat} 或格式化失败时返回错误消息，否则返回空
     */
    private Optional<String> checkDateFormat(Object value, DateFormat annotation) {
        if (value == null || !(value instanceof String format)) {
            return Optional.empty();
        }
        try {
            SimpleDateFormat dateFormat = new SimpleDateFormat(format);
            dateFormat.format(new Date());
            return Optional.empty();
        } catch (Exception e) {
            String defaultMessage = "invalid date format value '(" + format + ")': " + e.getMessage();
            return Optional.of(resolveCustomMessage(
                annotation.message(),
                "invalid date format value",
                defaultMessage,
                format,
                Map.of()
            ));
        }
    }

    /**
     * 校验 {@link NoSystemLabelValidation} 禁止用户手工设置系统保留前缀标签的约束。
     *
     * @param value 待校验的 {@link Label} 对象，允许为 {@code null}
     * @param annotation 注解实例
     * @return 标签键以 {@link Label#SYSTEM_PREFIX} 开头时返回错误消息，否则返回空
     */
    private Optional<String> checkNoSystemLabel(Object value, NoSystemLabelValidation annotation) {
        if (value == null || !(value instanceof Label label)) {
            return Optional.empty();
        }
        if (label.key() != null && label.key().startsWith(Label.SYSTEM_PREFIX)) {
            String defaultMessage = "System labels can only be set by Flow itself, offending label: "
                + label.key() + "=" + label.value() + ".";
            return Optional.of(resolveCustomMessage(
                annotation.message(),
                "System labels can only be set by Flow itself.",
                defaultMessage,
                label,
                Map.of()
            ));
        }
        return Optional.empty();
    }

    /**
     * 度量字符序列、集合、Map 或数组的长度/元素数；不支持的类型返回 {@code -1}。
     *
     * @param value 待度量对象，不能为 {@code null}
     * @return 长度或元素数量；不支持该类型时返回 {@code -1}
     */
    private int measureSize(Object value) {
        if (value instanceof CharSequence charSequence) {
            return charSequence.length();
        }
        if (value instanceof Collection<?> collection) {
            return collection.size();
        }
        if (value instanceof Map<?, ?> map) {
            return map.size();
        }
        if (value.getClass().isArray()) {
            return Array.getLength(value);
        }
        return -1;
    }

    /**
     * 将数值对象或数字字符串转换为 {@link BigDecimal}；无法转换时返回 {@code null}。
     *
     * @param value 待转换的对象，不能为 {@code null}
     * @return 对应的 {@link BigDecimal} 实例；类型不支持或格式非法时返回 {@code null}
     */
    private BigDecimal toBigDecimal(Object value) {
        if (value instanceof BigDecimal bigDecimal) {
            return bigDecimal;
        }
        if (value instanceof BigInteger bigInteger) {
            return new BigDecimal(bigInteger);
        }
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return BigDecimal.valueOf(((Number) value).longValue());
        }
        if (value instanceof Float || value instanceof Double) {
            double doubleValue = ((Number) value).doubleValue();
            if (Double.isNaN(doubleValue) || Double.isInfinite(doubleValue)) {
                return null;
            }
            return BigDecimal.valueOf(doubleValue);
        }
        if (value instanceof CharSequence charSequence) {
            try {
                return new BigDecimal(charSequence.toString().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * 解析标准 Jakarta 约束注解的消息模板；若为内置默认占位键则回退到英文标准消息，否则插值自定义模板。
     *
     * @param template 注解上的 message 属性值
     * @param defaultMessage 标准英文默认消息
     * @param validatedValue 被校验的值
     * @param parameters 模板占位参数表
     * @return 最终可读的错误消息
     */
    private String resolveMessage(
        String template,
        String defaultMessage,
        Object validatedValue,
        Map<String, String> parameters) {
        if (template == null || template.isBlank() || template.startsWith(JAKARTA_TEMPLATE_PREFIX)) {
            return defaultMessage;
        }
        return interpolate(template, validatedValue, parameters);
    }

    /**
     * 解析 Flow 自定义约束注解的消息模板；当注解使用默认模板时返回更详尽的默认消息，否则插值自定义模板。
     *
     * @param template 注解实际声明的 message
     * @param annotationDefault 注解定义的默认 message 字面量
     * @param detailedDefault 校验器提供的详尽默认消息
     * @param validatedValue 被校验的值
     * @param parameters 模板占位参数表
     * @return 最终可读的错误消息
     */
    private String resolveCustomMessage(
        String template,
        String annotationDefault,
        String detailedDefault,
        Object validatedValue,
        Map<String, String> parameters) {
        if (template == null || template.isBlank() || template.equals(annotationDefault)) {
            return detailedDefault;
        }
        return interpolate(template, validatedValue, parameters);
    }

    /**
     * 对消息模板中的 {@code {key}}、{@code {validatedValue}} 与 {@code ${validatedValue}} 执行简单字符串插值。
     *
     * @param template 原始模板文本
     * @param validatedValue 被校验的实际值
     * @param parameters 键值对替换表
     * @return 插值后的最终文本
     */
    private String interpolate(String template, Object validatedValue, Map<String, String> parameters) {
        String rendered = template
            .replace("${validatedValue}", String.valueOf(validatedValue))
            .replace("{validatedValue}", String.valueOf(validatedValue));
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            rendered = rendered.replace("{" + entry.getKey() + "}", entry.getValue());
        }
        return rendered;
    }
}
