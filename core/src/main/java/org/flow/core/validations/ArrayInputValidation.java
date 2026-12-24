package org.flow.core.validations;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import jakarta.validation.Payload;

@Retention(RetentionPolicy.RUNTIME)
public @interface ArrayInputValidation {
    String message() default "invalid array input";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
