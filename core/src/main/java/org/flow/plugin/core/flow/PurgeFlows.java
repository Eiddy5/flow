package org.flow.plugin.core.flow;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.flow.core.exceptions.ValidationErrorException;
import org.flow.plugin.api.annotations.Example;
import org.flow.plugin.api.annotations.Plugin;
import org.flow.core.models.property.Property;
import org.flow.core.models.tasks.RunnableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.runners.RunContext;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@SuperBuilder(toBuilder = true)
@Getter
@NoArgsConstructor
@Schema(
    title = "Purge old flow revisions.",
    description = """
        Deletes old flow revisions using a purge `behavior` (default keeps 1 latest revision), with optional flow ID filter.

        The latest revision of each flow is always kept."""
)
@Plugin(
    examples = {
        @Example(
            title = "Purge old flow revisions.",
            full = true,
            code = """
                id: purge_flow_revisions

                tasks:
                  - id: purge_flows
                    type: org.flow.plugin.core.flow.PurgeFlows
                    behavior:
                      keepAmount: 2
                """
        )
    }
)
public class PurgeFlows extends Task implements RunnableTask<PurgeFlows.Output> {
    @Schema(
        title = "The flow ID whose old revisions should be purged"
    )
    private Property<String> flowId;

    @Schema(
        title = "Purge behavior",
        description = "Defines how old flow revisions are purged."
    )
    @Builder.Default
    @Valid
    @NotNull
    private Property<Version> behavior = Property.ofValue(Version.builder().keepAmount(1).build());

    @Override
    public Output run(RunContext runContext) throws Exception {
        throw new UnsupportedOperationException(
            "PurgeFlows is retired in v3; flow revision retention is managed by database archival policy"
        );
    }

    @Builder
    @Getter
    public static class Output implements org.flow.core.models.tasks.Output {
        @Schema(
            title = "The number of purged flow revisions"
        )
        private Long size;
    }
}
