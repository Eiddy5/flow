package org.flow.core.validations;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import jakarta.validation.Payload;

@Retention(RetentionPolicy.RUNTIME)
public @interface TestSuiteAssertionValidation {
    String message() default "invalid TestSuite Assertion";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
