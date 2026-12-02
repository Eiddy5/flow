package org.flow.core.executor.command;

import java.time.Instant;

import org.flow.core.events.EventId;
import org.flow.core.models.executions.Execution;

import jakarta.annotation.Nullable;

public record Pause(String tenantId,
    String flowId,
    String executionId,
    Instant timestamp,
    EventId eventId,
    @Nullable String operationId) implements ExecutionCommand {
    public static Pause from(Execution execution) {
        return new Pause(
            execution.getTenantId(),
            execution.getFlowId(),
            execution.getId(),
            Instant.now(),
            EventId.create(),
            null
        );
    }

    public Pause withOperationId(String operationId) {
        return new Pause(tenantId, flowId, executionId, timestamp, eventId, operationId);
    }
}
