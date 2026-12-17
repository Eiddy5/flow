package org.flow.executor.testkit;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.flow.core.models.executions.Execution;
import org.flow.executor.ExecutionStateStore;
import org.flow.executor.ExecutorContext;

/**
 * Map-backed {@link ExecutionStateStore}. {@code lock()} runs the callback synchronously and
 * persists the resulting execution, mirroring the JDBC SELECT FOR UPDATE → apply → UPDATE cycle.
 */
public class InMemoryExecutionStateStore implements ExecutionStateStore {
    private final Map<String, Execution> executions = new ConcurrentHashMap<>();

    @Override
    public synchronized Optional<ExecutorContext> lock(String executionId, Function<Execution, ExecutorContext> function) {
        Execution execution = executions.get(executionId);
        if (execution == null) {
            // not ready for now, skip and wait for a first state (JDBC impl behavior)
            return Optional.empty();
        }

        ExecutorContext result = function.apply(execution);
        if (result == null) {
            return Optional.empty();
        }
        if (result.getExecution() != null) {
            // persist under the RETURNED execution's id: the callback may return a different
            // execution (replay/CREATE_NEW_EXECUTION retry) — JDBC INSERTs it and leaves the
            // locked row untouched (AbstractJdbcExecutionRepository#lock)
            executions.put(result.getExecution().getId(), result.getExecution());
        }
        return Optional.of(result);
    }

    @Override
    public Execution create(Execution execution) {
        executions.put(execution.getId(), execution);
        return execution;
    }

    @Override
    public Execution findByIdWithoutAcl(String id) {
        return executions.get(id);
    }

    /**
     * Test seeding/inspection helper — equivalent to what a prior cycle would have persisted.
     */
    public void save(Execution execution) {
        executions.put(execution.getId(), execution);
    }

    /**
     * 返回当前内存中保存的全部执行快照，供测试替身查询子流程与循环子执行。
     *
     * @return 当前所有执行实例的不可变列表
     */
    public java.util.List<Execution> all() {
        return java.util.List.copyOf(executions.values());
    }
}
