package org.flow.plugin.core.flow;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import org.flow.core.models.property.Property;
import org.flow.core.validations.FlowValidationService;
import org.flow.plugin.core.log.Log;

import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import jakarta.validation.ConstraintViolation;

import static org.assertj.core.api.Assertions.assertThat;

@MicronautTest
class FlowableConcurrencyValidationTest {
    @Inject
    private FlowValidationService flowValidationService;

    /**
     * 验证负数的 {@link Parallel} 并发度会被 Flow 模型校验器拒绝。
     */
    @Test
    void shouldRejectNegativeParallelConcurrent() {
        Parallel task = Parallel.builder()
            .id("p")
            .type(Parallel.class.getName())
            .concurrent(Property.ofValue(-1))
            .tasks(List.of(Log.builder().id("a").type(Log.class.getName()).message("hi").build()))
            .build();

        Set<? extends ConstraintViolation<?>> violations = flowValidationService.validateViolations(task);
        assertThat(violations).anyMatch(v -> v.getMessage().contains("greater than or equal to 0"));
    }

    /**
     * 验证并发度为 0 的 {@link Parallel} 任务通过 Flow 模型校验。
     */
    @Test
    void shouldAcceptZeroParallelConcurrent() {
        Parallel task = Parallel.builder()
            .id("p")
            .type(Parallel.class.getName())
            .concurrent(Property.ofValue(0))
            .tasks(List.of(Log.builder().id("a").type(Log.class.getName()).message("hi").build()))
            .build();

        assertThat(flowValidationService.validateViolations(task)).isEmpty();
    }

    /**
     * 验证负数的 {@link LoopUntil} 最大迭代次数会被 Flow 模型校验器拒绝。
     */
    @Test
    void shouldRejectNegativeLoopUntilMaxIterations() {
        LoopUntil task = LoopUntil.builder()
            .id("l")
            .type(LoopUntil.class.getName())
            .condition(Property.ofValue("{{ true }}"))
            .checkFrequency(LoopUntil.CheckFrequency.builder().maxIterations(Property.ofValue(-1)).build())
            .tasks(List.of(Log.builder().id("a").type(Log.class.getName()).message("hi").build()))
            .build();

        Set<? extends ConstraintViolation<?>> violations = flowValidationService.validateViolations(task);
        assertThat(violations).anyMatch(v -> v.getMessage().contains("must be greater than 0"));
    }
}
