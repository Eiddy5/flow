package org.flow.core.models.triggers;

import org.reactivestreams.Publisher;

import org.flow.core.models.conditions.ConditionContext;

public interface RealtimeTriggerInterface extends WorkerTriggerInterface {

    /**
     * 评估实时触发器并返回轻量触发结果流。
     *
     * @param conditionContext 条件评估上下文；不能为 {@code null}
     * @param context 触发器状态上下文；不能为 {@code null}
     * @return 触发结果发布流
     * @throws Exception 评估过程发生异常时抛出
     */
    Publisher<TriggerEvaluationResult> eval(ConditionContext conditionContext, TriggerContext context) throws Exception;
}
