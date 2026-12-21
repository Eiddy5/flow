package org.flow.core.models.triggers;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.Optional;

import org.flow.core.exceptions.InvalidTriggerConfigurationException;
import org.flow.plugin.api.annotations.PluginProperty;
import org.flow.core.models.conditions.ConditionContext;
import org.flow.core.scheduler.SchedulerClock;

import io.swagger.v3.oas.annotations.media.Schema;

public interface PollingTriggerInterface extends WorkerTriggerInterface {
    @Schema(
        title = "Interval between polling.",
        description = "The interval between 2 different polls of schedule, this can avoid to overload the remote system " +
            "with too many calls. For most of the triggers that depend on external systems, a minimal interval must be " +
            "at least PT30S.\n" +
            "See [ISO_8601 Durations](https://en.wikipedia.org/wiki/ISO_8601#Durations) for more information of available interval values."
    )
    @PluginProperty
    Duration getInterval();

    /**
     * 评估轮询触发器并在满足触发条件时返回轻量触发结果。
     *
     * @param conditionContext 条件评估上下文；不能为 {@code null}
     * @param context 触发器状态上下文；不能为 {@code null}
     * @return 命中触发条件时返回触发结果，否则返回空 Optional
     * @throws Exception 评估过程发生异常时抛出
     */
    Optional<TriggerEvaluationResult> eval(ConditionContext conditionContext, TriggerContext context) throws Exception;

    /**
     * Compute the next evaluation date of the trigger based on the existing trigger context: by default, it uses the current date and the interval.
     * Schedulable triggers must override this method.
     */
    default ZonedDateTime nextEvaluationDate(ConditionContext conditionContext, Optional<? extends TriggerContext> last) throws InvalidTriggerConfigurationException {
        return computeNextEvaluationDate();
    }

    /**
     * Compute the next evaluation date of the trigger: by default, it uses the current date and the interval.
     * Schedulable triggers must override this method as it's used to init them when there is no evaluation date.
     */
    default ZonedDateTime nextEvaluationDate() throws InvalidTriggerConfigurationException {
        return computeNextEvaluationDate();
    }

    /**
     * computes the next evaluation date using the configured interval.
     * Throw InvalidTriggerConfigurationException, if the interval causes date overflow.
     */
    private ZonedDateTime computeNextEvaluationDate() throws InvalidTriggerConfigurationException {
        Duration interval = this.getInterval();

        try {
            return SchedulerClock.now().plus(interval);
        } catch (DateTimeException | ArithmeticException e) {
            throw new InvalidTriggerConfigurationException("Trigger interval duration too large '" + interval + "'", e);
        }
    }
}
