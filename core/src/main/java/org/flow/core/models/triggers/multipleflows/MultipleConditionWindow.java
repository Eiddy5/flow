package org.flow.core.models.triggers.multipleflows;

import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;

import org.flow.core.models.HasUID;
import org.flow.core.models.flows.FlowId;
import org.flow.core.utils.IdUtils;

import lombok.Builder;
import lombok.Value;

@Value
@Builder
public class MultipleConditionWindow implements HasUID {
    String tenantId;

    String flowId;

    String conditionId;

    ZonedDateTime start;

    ZonedDateTime end;

    Map<String, Boolean> results;

    Map<String, Object> outputs;

    /** {@inheritDoc} **/
    @Override
    @JsonIgnore
    public String uid() {
        return IdUtils.fromParts(
            this.tenantId,
            this.flowId,
            this.conditionId
        );
    }

    public static String uid(FlowId flow, String conditionId) {
        return IdUtils.fromParts(
            flow.getTenantId(),
            flow.getId(),
            conditionId
        );
    }

    public boolean isValid(ZonedDateTime now) {
        return now.isAfter(this.getStart()) && now.isBefore(this.getEnd());
    }

    public MultipleConditionWindow with(Map<String, Boolean> newResult) {
        Map<String, Boolean> finalResults = new HashMap<>();

        if (results != null) {
            finalResults.putAll(results);
        }

        newResult
            .entrySet()
            .stream()
            .filter(Map.Entry::getValue)
            .forEach(e -> finalResults.put(e.getKey(), true));

        return new MultipleConditionWindow(
            this.tenantId,
            this.flowId,
            this.conditionId,
            this.start,
            this.end,
            finalResults,
            this.outputs
        );
    }

    /**
     * Stores the outputs of an execution that satisfied a condition of this window, under its flow ID,
     * replacing the ones of a previous execution of the same flow.
     */
    public MultipleConditionWindow withOutputs(String executionFlowId, Map<String, Object> executionOutputs) {
        if (executionOutputs == null || executionOutputs.isEmpty()) {
            return this;
        }

        Map<String, Object> finalOutputs = new HashMap<>();
        if (outputs != null) {
            finalOutputs.putAll(outputs);
        }

        finalOutputs.put(executionFlowId, executionOutputs);

        return new MultipleConditionWindow(
            this.tenantId,
            this.flowId,
            this.conditionId,
            this.start,
            this.end,
            this.results,
            finalOutputs
        );
    }
}
