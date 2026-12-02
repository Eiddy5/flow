package org.flow.core.runners;

import java.util.Collection;
import java.util.Optional;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.flows.FlowInterface;
import org.flow.core.models.flows.FlowWithSource;

public interface FlowMetaStoreInterface {

    /**
     * Find all flows.
     */
    Collection<FlowWithSource> allLastVersion();

    /**
     * Find a flow.
     */
    Optional<FlowInterface> findById(String tenantId, String id, Optional<Integer> revision);

    /**
     * Find a flow from a task.
     */
    default Optional<FlowInterface> findByIdFromTask(String tenantId, String id, Optional<Integer> revision, String fromTenant, String fromId) {
        return this.findById(tenantId, id, revision);
    }

    /**
     * Find a flow from an execution.
     */
    default Optional<FlowInterface> findByExecution(Execution execution) {
        if (execution.getFlowRevision() == null) {
            return Optional.empty();
        }

        return this.findById(
            execution.getTenantId(),
            execution.getFlowId(),
            Optional.of(execution.getFlowRevision())
        );
    }

    Optional<FlowWithSource> findByExecutionForRuntime(Execution execution);

    /**
     * Find a flow by identifier, processed for runtime — plugin defaults injected and, on editions supporting
     * it, governance applied. Callers creating an execution must use this rather than
     * {@link #findById(String, String, Optional)}: an execution snapshots the flow labels and variables
     * at creation time, so it must be built from the same flow the executor will run. The result also carries
     * the label keys governance pinned, if any.
     */
    Optional<ProcessedFlow> findByIdForRuntime(String tenantId, String id, Optional<Integer> revision);

    /**
     * Same as {@link #findByIdForRuntime(String, String, Optional)}, for use inside a task creating a child execution.
     */
    Optional<FlowWithSource> findByIdFromTaskForRuntime(String tenantId, String id, Optional<Integer> revision, String fromTenant, String fromId);
}
