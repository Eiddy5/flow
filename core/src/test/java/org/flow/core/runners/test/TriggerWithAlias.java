package org.flow.core.runners.test;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.plugin.api.annotations.Plugin;
import org.flow.core.models.conditions.ConditionContext;
import org.flow.core.models.triggers.AbstractTrigger;
import org.flow.core.models.triggers.PollingTriggerInterface;
import org.flow.core.models.triggers.TriggerContext;
import org.flow.core.models.triggers.TriggerEvaluationResult;

import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@NoArgsConstructor
@Plugin(
    aliases = "org.flow.core.runners.test.trigger.Alias"
)
public class TriggerWithAlias extends AbstractTrigger implements PollingTriggerInterface {

    /**
     * 返回空触发结果，仅用于测试触发器别名解析。
     *
     * @param conditionContext 条件上下文
     * @param context 触发器上下文
     * @return 固定返回 {@link Optional#empty()}
     * @throws IllegalVariableEvaluationException 变量求值失败时抛出
     */
    @Override
    public Optional<TriggerEvaluationResult> eval(ConditionContext conditionContext, TriggerContext context) throws IllegalVariableEvaluationException {
        return Optional.empty();
    }

    @Override
    public Duration getInterval() {
        return Duration.of(1, ChronoUnit.HOURS);
    }
}
