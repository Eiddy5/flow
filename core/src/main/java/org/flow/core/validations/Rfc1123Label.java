package org.flow.core.validations;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Payload;

import static java.lang.annotation.ElementType.*;

/**
 * 约束字符串必须为合法的 RFC 1123 主机名标签：仅包含小写字母、数字和连字符，
 * 首尾必须为字母或数字，最大长度 64 个字符。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ METHOD, FIELD, ANNOTATION_TYPE, CONSTRUCTOR, PARAMETER, TYPE_USE })
public @interface Rfc1123Label {
    String message() default "must be an RFC 1123 label (lowercase alphanumerics and hyphens, "
        + "must start and end with alphanumeric, max 64 chars), got '${validatedValue}'";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
