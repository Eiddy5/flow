package org.flow.executor;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;

import org.flow.plugin.api.annotations.Plugin;
import org.flow.core.models.conditions.ConditionContext;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.ExecutionTrigger;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.triggers.AbstractTrigger;
import org.flow.core.models.triggers.PollingTriggerInterface;
import org.flow.core.models.triggers.RealtimeTriggerInterface;
import org.flow.core.models.triggers.TriggerContext;
import org.flow.core.models.triggers.TriggerEvaluationResult;

import reactor.core.publisher.Flux;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultExecutorTest {

    @Test
    void shouldDetectRealtimeTriggerExecutionWhenTriggerIsRealtime() {
        // Given
        FlowWithSource flow = flowWith(TestRealtimeTrigger.builder().id("realtime").type(TestRealtimeTrigger.class.getName()).build());
        Execution execution = executionWithTrigger("realtime", TestRealtimeTrigger.class.getName());

        // When - Then
        assertThat(ExecutorCore.isRealtimeTriggerExecution(flow, execution)).isTrue();
    }

    @Test
    void shouldNotDetectRealtimeTriggerExecutionWhenTriggerIsPolling() {
        // Given
        FlowWithSource flow = flowWith(TestPollingTrigger.builder().id("polling").type(TestPollingTrigger.class.getName()).build());
        Execution execution = executionWithTrigger("polling", TestPollingTrigger.class.getName());

        // When - Then
        assertThat(ExecutorCore.isRealtimeTriggerExecution(flow, execution)).isFalse();
    }

    @Test
    void shouldNotDetectRealtimeTriggerExecutionWhenTriggerIsNotFound() {
        // Given
        FlowWithSource flow = flowWith(TestRealtimeTrigger.builder().id("realtime").type(TestRealtimeTrigger.class.getName()).build());
        Execution execution = executionWithTrigger("removed", TestRealtimeTrigger.class.getName());

        // When - Then
        assertThat(ExecutorCore.isRealtimeTriggerExecution(flow, execution)).isFalse();
    }

    @Test
    void shouldNotDetectRealtimeTriggerExecutionWhenFlowIsNull() {
        // Given
        Execution execution = executionWithTrigger("realtime", TestRealtimeTrigger.class.getName());

        // When - Then
        assertThat(ExecutorCore.isRealtimeTriggerExecution(null, execution)).isFalse();
    }

    private static FlowWithSource flowWith(AbstractTrigger trigger) {
        return FlowWithSource.builder()
            .id("flow")
            .revision(1)
            .triggers(List.of(trigger))
            .build();
    }

    private static Execution executionWithTrigger(String triggerId, String triggerType) {
        return Execution.builder()
            .id("execution")
            .trigger(ExecutionTrigger.builder().id(triggerId).type(triggerType).build())
            .build();
    }

    @Plugin(internal = true)
    @SuperBuilder
    @NoArgsConstructor
    public static class TestRealtimeTrigger extends AbstractTrigger implements RealtimeTriggerInterface {
        /**
         * 测试桩实现，返回空触发流。
         *
         * @param conditionContext 条件上下文；测试中不消费
         * @param context 触发上下文；测试中不消费
         * @return 空触发结果流
         */
        @Override
        public Publisher<TriggerEvaluationResult> eval(ConditionContext conditionContext, TriggerContext context) {
            return Flux.empty();
        }
    }

    @Plugin(internal = true)
    @SuperBuilder
    @NoArgsConstructor
    @Getter
    public static class TestPollingTrigger extends AbstractTrigger implements PollingTriggerInterface {
        private Duration interval;

        /**
         * 测试桩实现，返回空触发结果。
         *
         * @param conditionContext 条件上下文；测试中不消费
         * @param context 触发上下文；测试中不消费
         * @return 空触发结果
         */
        @Override
        public Optional<TriggerEvaluationResult> eval(ConditionContext conditionContext, TriggerContext context) {
            return Optional.empty();
        }
    }
}
