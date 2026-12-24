package org.flow.runtime.temporal;

import java.time.Duration;

import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.workflow.Workflow;

/**
 * {@link FlowDelayWorkflow} 的标准确定性实现：基于 {@link Workflow#currentTimeMillis()} 计算剩余等待时长，
 * 必要时调用 {@link Workflow#sleep(Duration)} 耐用休眠，并在唤醒后通过可无限退避重试的
 * {@link FlowWakeupActivity} 将唤醒事件可靠投递至 Pulsar（保障 C9 全集群停机数小时重启后 100% 续跑）。
 */
public class FlowDelayWorkflowImpl implements FlowDelayWorkflow {
    private static final Duration ACTIVITY_START_TO_CLOSE_TIMEOUT = Duration.ofSeconds(30L);
    private static final Duration RETRY_INITIAL_INTERVAL = Duration.ofSeconds(1L);
    private static final Duration RETRY_MAX_INTERVAL = Duration.ofMinutes(1L);
    private static final double RETRY_BACKOFF_COEFFICIENT = 2.0d;

    /**
     * 构造工作流实例（供 Temporal Worker 反射实例化）。
     */
    public FlowDelayWorkflowImpl() {
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void awaitAndWakeup(FlowDelayPayload payload) {
        if (payload == null) {
            return;
        }
        long now = Workflow.currentTimeMillis();
        long remaining = Math.max(0L, payload.fireAtMillis() - now);
        if (remaining > 0L) {
            Workflow.sleep(Duration.ofMillis(remaining));
        }

        long firedAtMillis = payload.fireAtMillis() > 0L
            ? payload.fireAtMillis()
            : Workflow.currentTimeMillis();

        ActivityOptions activityOptions = ActivityOptions.newBuilder()
            .setStartToCloseTimeout(ACTIVITY_START_TO_CLOSE_TIMEOUT)
            .setRetryOptions(
                RetryOptions.newBuilder()
                    .setInitialInterval(RETRY_INITIAL_INTERVAL)
                    .setBackoffCoefficient(RETRY_BACKOFF_COEFFICIENT)
                    .setMaximumInterval(RETRY_MAX_INTERVAL)
                    .build()
            )
            .build();
        FlowWakeupActivity wakeupActivity = Workflow.newActivityStub(FlowWakeupActivity.class, activityOptions);
        wakeupActivity.dispatchWakeup(payload, firedAtMillis);
    }
}
