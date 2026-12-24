package org.flow.runtime.temporal;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.ports.FlowTransportPort;
import org.flow.core.utils.Hashing;
import org.paas.common.util.StringUtil;

import io.micronaut.context.annotation.Requires;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * {@link FlowWakeupActivity} 默认实现：按 {@link FlowDelayPayload#purpose()} 路由构造
 * {@link FlowAdvanceEvent#cronTrigger} 或 {@link FlowAdvanceEvent#delayFired}，
 * 并同步调用 {@link FlowTransportPort#publishAdvanceSync(FlowAdvanceEvent)}。
 */
@Singleton
@Requires(beans = FlowTransportPort.class)
public class FlowWakeupActivityImpl implements FlowWakeupActivity {
    private FlowTransportPort transportPort;
    private FlowClock clock;

    /**
     * 使用同步传输端口与可控时钟构造唤醒活动实现。
     *
     * @param transportPort 同步消息传输端口；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     */
    @Inject
    public FlowWakeupActivityImpl(FlowTransportPort transportPort, FlowClock clock) {
        this.transportPort = Objects.requireNonNull(transportPort, "transportPort must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void dispatchWakeup(FlowDelayPayload payload, long firedAtMillis) {
        Objects.requireNonNull(payload, "payload must not be null");
        long now = clock.nowMillis();
        long effectiveFireAt = firedAtMillis > 0L ? firedAtMillis : now;

        if (payload.isCronOrDateTrigger()) {
            String flowId = payload.flowId();
            if (flowId == null || flowId.isBlank()) {
                throw new IllegalArgumentException("flowId must not be blank for cron/date trigger wakeup");
            }
            String triggerId = (payload.triggerId() == null || payload.triggerId().isBlank())
                ? "schedule"
                : payload.triggerId();

            String deterministicExecutionId = (payload.executionId() != null && !payload.executionId().isBlank())
                ? payload.executionId()
                : Hashing.hashToString(
                    payload.tenantId(),
                    flowId,
                    triggerId,
                    String.valueOf(effectiveFireAt)
                );

            Map<String, Object> triggerMeta = new LinkedHashMap<>();
            triggerMeta.put("flowId", flowId);
            triggerMeta.put("triggerId", triggerId);
            if (payload.triggerType() != null && !payload.triggerType().isBlank()) {
                triggerMeta.put("triggerType", payload.triggerType());
            }
            triggerMeta.put("fireAtMillis", effectiveFireAt);
            triggerMeta.put("purpose", payload.purpose());
            if (!payload.inputs().isEmpty()) {
                triggerMeta.put("inputs", payload.inputs());
            }

            FlowAdvanceEvent cronEvent = FlowAdvanceEvent.cronTrigger(
                StringUtil.newId(),
                payload.tenantId(),
                deterministicExecutionId,
                triggerMeta,
                now
            );
            transportPort.publishAdvanceSync(cronEvent);
            return;
        }

        if (payload.executionId() == null || payload.executionId().isBlank()) {
            throw new IllegalArgumentException("executionId must not be blank for delay wakeup");
        }
        FlowAdvanceEvent delayEvent = FlowAdvanceEvent.delayFired(
            StringUtil.newId(),
            payload.tenantId(),
            payload.executionId(),
            payload.taskRunId(),
            payload.delayId(),
            now
        );
        transportPort.publishAdvanceSync(delayEvent);
    }
}
