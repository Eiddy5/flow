package org.flow.core.validations;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import jakarta.validation.Payload;

@Retention(RetentionPolicy.RUNTIME)
public @interface DagTaskValidation {
    String message() default "invalid Dag task";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
