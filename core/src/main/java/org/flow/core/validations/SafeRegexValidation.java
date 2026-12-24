package org.flow.core.validations;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Payload;

@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.METHOD, ElementType.FIELD, ElementType.PARAMETER, ElementType.TYPE_USE })
public @interface SafeRegexValidation {
    String message() default "regex pattern is too long or prone to catastrophic backtracking";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
