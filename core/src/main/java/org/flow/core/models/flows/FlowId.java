package org.flow.core.models.flows;

import java.util.Optional;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.triggers.TriggerId;
import org.flow.core.utils.IdUtils;

import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;

/**
 * Represents a unique and global identifier for a flow within a tenant (company).
 */
public interface FlowId {

    String getId();

    Integer getRevision();

    String getTenantId();

    default FlowId toFlowId() {
        return new Default(this.getTenantId(), this.getId(), this.getRevision());
    }

    static String uid(FlowId flow) {
        return uid(flow.getTenantId(), flow.getId(), Optional.ofNullable(flow.getRevision()));
    }

    static String uid(String tenantId, String id, Optional<Integer> revision) {
        return of(tenantId, id, revision.orElse(-1)).toString();
    }

    static String uidWithoutRevision(FlowId flow) {
        return of(flow.getTenantId(), flow.getId(), null).toString();
    }

    static String uidWithoutRevision(String tenantId, String id) {
        return of(tenantId, id, null).toString();
    }

    static String uid(TriggerId trigger) {
        return of(trigger.getTenantId(), trigger.getFlowId(), null).toString();
    }

    static String uidWithoutRevision(Execution execution) {
        return of(execution.getTenantId(), execution.getFlowId(), null).toString();
    }

    /**
     * Static helper method for constructing a new {@link FlowId}.
     *
     * @return a new {@link FlowId}.
     */
    static FlowId of(String tenantId, String id, Integer revision) {
        return new Default(tenantId, id, revision);
    }

    /**
     * Static helper method for constructing a new {@link FlowId} from a {@link TriggerId}.
     *
     * @return a new {@link FlowId}.
     */
    static FlowId of(TriggerId triggerId) {
        return new Default(triggerId.getTenantId(), triggerId.getFlowId(), null);
    }

    @Getter
    @AllArgsConstructor
    @EqualsAndHashCode
    class Default implements FlowId {
        private final String tenantId;
        private final String id;
        private final Integer revision;

        @Override
        public String toString() {
            return IdUtils.fromParts(tenantId, id, Optional.ofNullable(revision).map(String::valueOf).orElse(null));
        }
    }
}
