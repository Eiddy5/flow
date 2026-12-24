package org.flow.core.validations;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import jakarta.validation.Payload;

@Retention(RetentionPolicy.RUNTIME)
public @interface WorkingDirectoryTaskValidation {
    String message() default "invalid WorkingDirectory task";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
