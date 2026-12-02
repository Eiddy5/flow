package org.flow.plugin.core.flow;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.flow.core.exceptions.ValidationErrorException;
import org.flow.plugin.api.annotations.Example;
import org.flow.plugin.api.annotations.Plugin;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.property.Property;
import org.flow.core.models.tasks.RunnableTask;
import org.flow.core.models.tasks.SystemTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.repositories.FlowRepositoryInterface;
import org.flow.core.runners.DefaultRunContext;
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
public class PurgeFlows extends Task implements RunnableTask<PurgeFlows.Output>, SystemTask {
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
        AtomicLong count = new AtomicLong();
        Version renderedBehavior = runContext.render(behavior).as(Version.class).orElseThrow();
        String tenantId = runContext.flowInfo().tenantId();
        FlowRepositoryInterface flowRepository = ((DefaultRunContext) runContext).services().additionalService(FlowRepositoryInterface.class);
        String renderedFlowId = runContext.render(this.flowId).as(String.class).orElse(null);

        List<FlowWithSource> flows = findFlows(flowRepository, tenantId, renderedFlowId);
        runContext.logger().info("purging old revisions from {} flows", flows.size());

        for (FlowWithSource flow : flows) {
            List<Integer> revisions = renderedBehavior.revisionsToPurge(tenantId, flow.getId(), flowRepository).stream()
                .map(FlowWithSource::getRevision)
                .toList();
            if (!revisions.isEmpty()) {
                flowRepository.deleteRevisions(tenantId, flow.getId(), revisions);
                count.addAndGet(revisions.size());
            }
        }

        runContext.logger().info("purged {} flow revisions", count.get());

        return Output.builder()
            .size(count.get())
            .build();
    }

    private List<FlowWithSource> findFlows(
        FlowRepositoryInterface flowRepository,
        String tenantId,
        String renderedFlowId
    ) {
        if (renderedFlowId != null) {
            return flowRepository.findByIdWithSource(tenantId, renderedFlowId)
                .map(List::of)
                .orElseGet(List::of);
        }

        return flowRepository.findAllWithSource(tenantId);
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
