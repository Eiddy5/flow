package org.flow.core.repositories;

import java.util.List;
import java.util.Optional;

import org.flow.core.models.QueryFilter;
import org.flow.core.models.SearchResult;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.flows.*;

import io.micronaut.data.model.Pageable;
import jakarta.annotation.Nullable;
import jakarta.validation.ConstraintViolationException;
import reactor.core.publisher.Flux;

public interface FlowRepositoryInterface {

    Optional<Flow> findById(String tenantId, String id, Optional<Integer> revision, Boolean allowDeleted);

    default Optional<Flow> findById(String tenantId, String id, Optional<Integer> revision) {
        return this.findById(tenantId, id, revision, false);
    }

    Optional<Flow> findByIdWithoutAcl(String tenantId, String id, Optional<Integer> revision);

    /**
     * Used only if result is used internally and not exposed to the user.
     * It is useful when we want to restart/resume a flow.
     */
    default FlowWithSource findByExecutionWithoutAcl(Execution execution) {
        Optional<FlowWithSource> find = this.findByIdWithSourceWithoutAcl(
            execution.getTenantId(),
            execution.getFlowId(),
            Optional.ofNullable(execution.getFlowRevision())
        );

        if (find.isEmpty()) {
            throw new IllegalStateException(
                "Unable to find flow '" + execution.getFlowId() + "' with revision " + execution.getFlowRevision() + " on execution " +
                    execution.getId()
            );
        } else {
            return find.get();
        }
    }

    default Flow findByExecution(Execution execution) {
        Optional<Flow> find = this.findById(
            execution.getTenantId(),
            execution.getFlowId(),
            Optional.ofNullable(execution.getFlowRevision())
        );

        if (find.isEmpty()) {
            throw new IllegalStateException(
                "Unable to find flow '" + execution.getFlowId() + "' with revision " + execution.getFlowRevision() + " on execution " +
                    execution.getId()
            );
        } else {
            return find.get();
        }
    }

    default FlowWithSource findByExecutionWithSource(Execution execution) {
        Optional<FlowWithSource> find = this.findByIdWithSource(
            execution.getTenantId(),
            execution.getFlowId(),
            Optional.of(execution.getFlowRevision())
        );

        if (find.isEmpty()) {
            throw new IllegalStateException(
                "Unable to find flow '" + execution.getFlowId() + "' with revision " + execution.getFlowRevision() + " on execution " +
                    execution.getId()
            );
        } else {
            return find.get();
        }
    }

    default Optional<Flow> findById(String tenantId, String id) {
        return this.findById(tenantId, id, Optional.empty(), false);
    }

    Optional<FlowWithSource> findByIdWithSource(String tenantId, String id, Optional<Integer> revision, Boolean allowDelete);

    default Optional<FlowWithSource> findByIdWithSource(String tenantId, String id, Optional<Integer> revision) {
        return this.findByIdWithSource(tenantId, id, revision, false);
    }

    default Optional<FlowWithSource> findByIdWithSource(String tenantId, String id) {
        return this.findByIdWithSource(tenantId, id, Optional.empty(), false);
    }

    Optional<FlowWithSource> findByIdWithSourceWithoutAcl(String tenantId, String id, Optional<Integer> revision);

    /**
     * Returns the latest non-draft revision of the given flow, or {@link Optional#empty()} if every revision
     * is a draft (or the flow does not exist).
     */
    Optional<Flow> findByIdForExecution(String tenantId, String id);

    Optional<Flow> findByIdForExecutionWithoutAcl(String tenantId, String id);

    Optional<FlowWithSource> findByIdWithSourceForExecution(String tenantId, String id);

    Optional<FlowWithSource> findByIdWithSourceForExecutionWithoutAcl(String tenantId, String id);

    /**
     * Returns the latest non-draft revision of every flow across all tenants.
     */
    List<FlowWithSource> findAllWithSourceForExecutionForAllTenants();

    List<FlowWithSource> findRevisions(String tenantId, String id, Boolean allowDeleted);

    List<FlowWithSource> findRevisions(String tenantId, String id, Boolean allowDeleted, List<Integer> revisions);

    List<FlowWithSource> findRevisionsWithoutAcl(String tenantId, String id, Boolean allowDeleted, List<Integer> revisions);

    Integer lastRevision(String tenantId, String id);

    List<Flow> findAll(String tenantId);

    List<FlowWithSource> findAllWithSource(String tenantId);

    List<FlowWithSource> findAllWithSourceWithNoAcl(String tenantId);

    List<FlowForExecution> findAllExecutable(String tenantId);

    List<Flow> findAllForAllTenants();

    List<FlowWithSource> findAllWithSourceForAllTenants();

    /**
     * Counts the total number of flows.
     */
    int count(@Nullable String tenantId);

    ArrayListTotal<Flow> find(
        Pageable pageable,
        @Nullable String tenantId,
        @Nullable List<QueryFilter> filters);

    ArrayListTotal<Flow> find(
        Pageable pageable,
        @Nullable String tenantId,
        @Nullable Class<? extends org.flow.core.models.triggers.AbstractTrigger> triggerClass);

    ArrayListTotal<FlowWithSource> findWithSource(
        Pageable pageable,
        @Nullable String tenantId,
        @Nullable List<QueryFilter> filters);

    default ArrayListTotal<FlowWithSource> findWithSourceExcludingDrafts(
        Pageable pageable,
        @Nullable String tenantId,
        @Nullable List<QueryFilter> filters) {
        return this.findWithSource(pageable, tenantId, filters);
    }

    ArrayListTotal<SearchResult<Flow>> findSourceCode(Pageable pageable, @Nullable String query, boolean caseSensitive, boolean wholeWord, boolean regex, SourceSearchScope scope, @Nullable String tenantId);

    Flux<Flow> findAsync(String tenantId, List<QueryFilter> filters);

    FlowWithSource create(GenericFlow flow);

    FlowWithSource update(GenericFlow flow, FlowInterface previous) throws ConstraintViolationException;

    FlowWithSource delete(FlowInterface flow);

    FlowWithSource deleteWithoutAcl(FlowInterface flow);

    void deleteRevisions(String tenantId, String id, List<Integer> revisions);

    Boolean existAnyNoAcl(String tenantId);
}
