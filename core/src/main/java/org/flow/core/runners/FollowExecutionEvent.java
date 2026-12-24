package org.flow.core.runners;

import java.time.Instant;

import org.flow.core.models.HasUID;
import org.flow.core.models.executions.Execution;

public record FollowExecutionEvent(String tenantId, String flowId, String executionId, Instant eventDate, ExecutionEventType eventType) implements HasUID {
    public FollowExecutionEvent(Execution execution, ExecutionEventType eventType) {
        this(execution.getTenantId(), execution.getFlowId(), execution.getId(), Instant.now(), eventType);
    }

    @Override
    public String uid() {
        return executionId;
    }

    public String key() {
        return executionId;
    }
}
