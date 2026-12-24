package org.flow.core.runners;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.flow.core.models.HasUID;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.State;

import jakarta.annotation.Nullable;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class SubflowExecutionResult implements HasUID {
    @NotNull
    private TaskRun parentTaskRun;

    @NotNull
    private String executionId;

    @NotNull
    private State.Type state;

    @Nullable
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private Map<String, Object> outputs;

    public String key() {
        return executionId;
    }

    @Override
    public String uid() {
        return executionId;
    }
}
