package org.flow.core.validations;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import jakarta.validation.Payload;

@Retention(RetentionPolicy.RUNTIME)
public @interface FileInputValidation {
    String message() default "invalid file input";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
