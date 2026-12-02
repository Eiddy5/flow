package org.flow.core.executor.command;

import java.time.Instant;

import org.flow.core.events.EventId;
import org.flow.core.models.executions.Execution;

import jakarta.annotation.Nullable;

public record ForceRun(String tenantId,
    String flowId,
    String executionId,
    Instant timestamp,
    EventId eventId,
    @Nullable String operationId) implements ExecutionCommand {

    public static ForceRun from(Execution execution) {
        return new ForceRun(
            execution.getTenantId(),
            execution.getFlowId(),
            execution.getId(),
            Instant.now(),
            EventId.create(),
            null
        );
    }

    public ForceRun withOperationId(String operationId) {
        return new ForceRun(tenantId, flowId, executionId, timestamp, eventId, operationId);
    }
}
