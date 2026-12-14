package org.flow.core.tasks.test;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.core.models.conditions.ConditionContext;
import org.flow.core.models.triggers.AbstractTrigger;
import org.flow.core.models.triggers.PollingTriggerInterface;
import org.flow.core.models.triggers.TriggerContext;
import org.flow.core.models.triggers.TriggerEvaluationResult;

import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@NoArgsConstructor
public class FailingPollingTrigger extends AbstractTrigger implements PollingTriggerInterface {

    /**
     * 固定抛出运行时异常以模拟轮询触发器执行失败场景。
     *
     * @param conditionContext 条件上下文
     * @param context 触发器上下文
     * @return 不返回，始终抛出异常
     * @throws IllegalVariableEvaluationException 变量求值失败时抛出
     */
    @Override
    public Optional<TriggerEvaluationResult> eval(ConditionContext conditionContext, TriggerContext context) throws IllegalVariableEvaluationException {
        throw new RuntimeException("fail");
    }

    @Override
    public Duration getInterval() {
        return Duration.of(1, ChronoUnit.MINUTES);
    }
}
