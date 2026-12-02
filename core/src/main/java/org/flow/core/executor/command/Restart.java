package org.flow.core.executor.command;

import java.time.Instant;

import org.flow.core.events.EventId;
import org.flow.core.models.executions.Execution;

import jakarta.annotation.Nullable;

public record Restart(String tenantId,
    String flowId,
    String executionId,
    Instant timestamp,
    EventId eventId,
    @Nullable Integer revision,
    @Nullable String operationId) implements ExecutionCommand {
    public static Restart from(Execution execution, Integer revision) {
        return new Restart(
            execution.getTenantId(),
            execution.getFlowId(),
            execution.getId(),
            Instant.now(),
            EventId.create(),
            revision,
            null
        );
    }

    public Restart withOperationId(String operationId) {
        return new Restart(tenantId, flowId, executionId, timestamp, eventId, revision, operationId);
    }
}
