package org.flow.core.validations;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Payload;

@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.METHOD, ElementType.FIELD, ElementType.TYPE, ElementType.TYPE_USE })
public @interface NoSystemLabelValidation {
    String message() default "System labels can only be set by Flow itself.";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
