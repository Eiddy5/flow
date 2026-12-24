package org.flow.core.validations;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Payload;

/**
 * 约束 {@link java.time.Duration} 不得大于 {@link #max()}（默认 10 年）。
 * 由 {@link FlowValidationService} 在纯 Java 校验管线中按声明的 {@link #max()} 参数执行校验。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({
    ElementType.METHOD,
    ElementType.FIELD,
    ElementType.ANNOTATION_TYPE,
    ElementType.CONSTRUCTOR,
    ElementType.PARAMETER,
    ElementType.TYPE_USE
})
public @interface DurationMax {
    /**
     * 允许的最大时长，使用 ISO-8601 时长格式，默认为 10 年。
     *
     * @return 最大时长 ISO-8601 字符串
     */
    String max() default "P3650D";

    /**
     * 校验失败时的错误消息模板，支持 {@code {max}} 与 {@code {validatedValue}} 占位符。
     *
     * @return 错误消息模板
     */
    String message() default "duration must not exceed {max}";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
