package org.flow.core.exceptions;

import java.io.Serial;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.ExecutionId;

/**
 * Exception that can be thrown when a Flow is not found.
 */
public class FlowNotFoundException extends NotFoundException {
    @Serial
    private static final long serialVersionUID = 1L;

    private static final String FLOW_NOT_FOUND_MESSAGE = "Unable to find flow %s.%s revision %s for execution %s";

    public FlowNotFoundException() {
        super();
    }

    public FlowNotFoundException(final String message) {
        super(message);
    }

    public FlowNotFoundException(final Execution execution) {
        super(FLOW_NOT_FOUND_MESSAGE.formatted(execution.getTenantId(), execution.getFlowId(), execution.getFlowRevision(), execution.getId()));
    }

    public FlowNotFoundException(final ExecutionId executionId, Integer flowRevision) {
        super(FLOW_NOT_FOUND_MESSAGE.formatted(executionId.tenantId(), executionId.flowId(), flowRevision, executionId.executionId()));
    }
}
