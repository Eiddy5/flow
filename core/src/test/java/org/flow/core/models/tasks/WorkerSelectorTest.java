package org.flow.core.models.tasks;

import java.util.List;

import org.junit.jupiter.api.Test;

import org.flow.core.validations.FlowValidationService;

import static org.assertj.core.api.Assertions.assertThat;

class WorkerSelectorTest {

    private FlowValidationService validationService = FlowValidationService.standalone();

    /**
     * 验证 {@link WorkerSelector} 正确暴露标签列表与降级策略。
     */
    @Test
    void shouldExposeTagsAndFallback() {
        WorkerSelector req = new WorkerSelector(List.of("docker", "linux"), WorkerQueueFallback.WAIT);

        assertThat(req.tags()).containsExactly("docker", "linux");
        assertThat(req.fallback()).isEqualTo(WorkerQueueFallback.WAIT);
    }

    /**
     * 验证 {@link WorkerQueueFallback} 枚举包含全部 4 种策略值。
     */
    @Test
    void shouldDefineFourFallbackValues() {
        assertThat(WorkerQueueFallback.values())
            .containsExactlyInAnyOrder(
                WorkerQueueFallback.FAIL,
                WorkerQueueFallback.WAIT,
                WorkerQueueFallback.CANCEL,
                WorkerQueueFallback.IGNORE
            );
    }

    /**
     * 验证允许 {@code fallback} 为空。
     */
    @Test
    void shouldAllowNullFallback() {
        WorkerSelector req = new WorkerSelector(List.of("docker"), null);
        assertThat(req.fallback()).isNull();
    }

    /**
     * 验证未配置非空 {@code tags} 时设置 {@code fallback} 会被纯 Java 校验管线拒绝。
     */
    @Test
    void shouldRejectFallbackWithoutTags() {
        WorkerSelector emptyTags = new WorkerSelector(List.of(), WorkerQueueFallback.WAIT);
        WorkerSelector nullTags = new WorkerSelector(null, WorkerQueueFallback.WAIT);

        assertThat(validationService.validateViolations(emptyTags)).isNotEmpty();
        assertThat(validationService.validateViolations(nullTags)).isNotEmpty();
    }

    /**
     * 验证配置合法 {@code tags} 且不设置 {@code fallback} 时通过校验。
     */
    @Test
    void shouldAcceptTagsWithoutFallback() {
        WorkerSelector ok = new WorkerSelector(List.of("docker"), null);
        assertThat(validationService.validateViolations(ok)).isEmpty();
    }

    /**
     * 验证 {@link WorkerSelector} 正确暴露匹配策略字段。
     */
    @Test
    void shouldExposeMatchField() {
        WorkerSelector req = new WorkerSelector(List.of("docker"), WorkerSelectorMatch.ANY, null);

        assertThat(req.match()).isEqualTo(WorkerSelectorMatch.ANY);
    }

    /**
     * 验证未配置非空 {@code tags} 时设置 {@code match} 会被纯 Java 校验管线拒绝。
     */
    @Test
    void shouldRejectMatchWithoutTags() {
        WorkerSelector emptyTags = new WorkerSelector(List.of(), WorkerSelectorMatch.ANY, null);
        WorkerSelector nullTags = new WorkerSelector(null, WorkerSelectorMatch.ANY, null);

        assertThat(validationService.validateViolations(emptyTags)).isNotEmpty();
        assertThat(validationService.validateViolations(nullTags)).isNotEmpty();
    }
}
