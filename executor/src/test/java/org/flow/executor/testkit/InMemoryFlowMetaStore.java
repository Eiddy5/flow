package org.flow.executor.testkit;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.flows.FlowInterface;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.runners.FlowMetaStoreInterface;
import org.flow.core.runners.ProcessedFlow;

/**
 * Map-backed {@link FlowMetaStoreInterface}. Flows must be registered up-front with
 * {@link #register(FlowWithSource)}; they are returned as-is (no plugin-defaults injection).
 */
public class InMemoryFlowMetaStore implements FlowMetaStoreInterface {
    private final Map<String, FlowWithSource> flows = new ConcurrentHashMap<>();

    public void register(FlowWithSource flow) {
        flows.put(key(flow.getTenantId(), flow.getId()), flow);
    }

    @Override
    public Collection<FlowWithSource> allLastVersion() {
        return flows.values();
    }

    @Override
    public Optional<FlowInterface> findById(String tenantId, String id, Optional<Integer> revision) {
        return Optional.ofNullable(flows.get(key(tenantId, id)));
    }

    @Override
    public Optional<FlowInterface> findByExecution(Execution execution) {
        // unlike the interface default, does not require a flow revision on the execution:
        // fixture flows are registered as single latest versions
        return Optional.ofNullable(flows.get(key(execution.getTenantId(), execution.getFlowId())));
    }

    @Override
    public Optional<FlowWithSource> findByExecutionForRuntime(Execution execution) {
        return Optional.ofNullable(flows.get(key(execution.getTenantId(), execution.getFlowId())));
    }

    @Override
    public Optional<ProcessedFlow> findByIdForRuntime(String tenantId, String id, Optional<Integer> revision) {
        return Optional.ofNullable(flows.get(key(tenantId, id)))
            .map(flow -> new ProcessedFlow(flow, null));
    }

    @Override
    public Optional<FlowWithSource> findByIdFromTaskForRuntime(String tenantId, String id, Optional<Integer> revision, String fromTenant, String fromId) {
        return Optional.ofNullable(flows.get(key(tenantId, id)));
    }

    private static String key(String tenantId, String id) {
        return tenantId + "|" + id;
    }
}
