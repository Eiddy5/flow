package org.flow.core.validations;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import jakarta.validation.Payload;

@Retention(RetentionPolicy.RUNTIME)
public @interface MultiselectInputValidation {
    String message() default "invalid multiselect input";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
