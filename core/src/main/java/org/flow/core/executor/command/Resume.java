package org.flow.core.executor.command;

import java.time.Instant;
import java.util.Map;

import org.flow.core.events.EventId;
import org.flow.core.models.executions.Execution;
import org.flow.plugin.core.flow.Pause;

import jakarta.annotation.Nullable;

public record Resume(String tenantId,
    String flowId,
    String executionId,
    Instant timestamp,
    EventId eventId,
    Pause.Resumed resumed,
    @Nullable Map<String, Object> resumeInputs,
    @Nullable String taskRunId,
    @Nullable String operationId) implements ExecutionCommand {
    public static Resume from(Execution execution, Pause.Resumed resumed) {
        return from(execution, null, resumed, null);
    }

    public static Resume from(Execution execution, Pause.Resumed resumed, @Nullable Map<String, Object> resumeInputs) {
        return from(execution, null, resumed, resumeInputs);
    }

    public static Resume from(
        Execution execution,
        @Nullable String taskRunId,
        Pause.Resumed resumed,
        @Nullable Map<String, Object> resumeInputs) {
        return new Resume(
            execution.getTenantId(),
            execution.getFlowId(),
            execution.getId(),
            Instant.now(),
            EventId.create(),
            resumed,
            resumeInputs,
            taskRunId,
            null
        );
    }

    public Resume withOperationId(String operationId) {
        return new Resume(tenantId, flowId, executionId, timestamp, eventId, resumed, resumeInputs, taskRunId, operationId);
    }
}
