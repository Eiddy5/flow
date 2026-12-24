package org.flow.core.validations;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import jakarta.validation.Payload;

@Retention(RetentionPolicy.RUNTIME)
public @interface ScheduleValidation {
    String message() default "invalid cron expression ({validatedValue.cron})";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
