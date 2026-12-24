package org.flow.core.validations;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Payload;

/**
 * 约束 {@link java.time.Duration} 不得小于 {@link #min()}（默认 1 毫秒，即默认拒绝零时长与负时长）。
 * 由 {@link FlowValidationService} 直接读取注解上的 {@link #min()} 参数执行校验，不依赖 Hibernate Validator，
 * 无参数退化问题，可同时标注在字段、方法及 {@code Property<@DurationMin(...) Duration>} 类型参数上。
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
public @interface DurationMin {
    /**
     * 允许的最小时长，使用 ISO-8601 时长格式，默认为 1 毫秒（{@code PT0.001S}）。
     *
     * @return 最小时长 ISO-8601 字符串
     */
    String min() default "PT0.001S";

    /**
     * 校验失败时的错误消息模板，支持 {@code {min}} 与 {@code {validatedValue}} 占位符。
     *
     * @return 错误消息模板
     */
    String message() default "duration must be at least {min}";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
