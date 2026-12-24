package org.flow.core.runners;

import java.time.ZonedDateTime;
import java.util.*;

import org.apache.commons.lang3.stream.Streams;

import com.google.common.collect.ImmutableMap;

import org.flow.core.exceptions.FlowNotFoundException;
import org.flow.core.exceptions.InternalException;
import org.flow.core.models.Label;
import org.flow.core.models.executions.*;
import org.flow.core.models.flows.*;
import org.flow.core.models.property.Property;
import org.flow.core.models.tasks.ExecutableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.runners.configuration.ExecutionDepthConfiguration;
import org.flow.core.trace.propagation.ExecutionTextMapSetter;
import org.flow.core.utils.ListUtils;
import org.flow.core.utils.MapUtils;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapPropagator;
import lombok.extern.slf4j.Slf4j;

import static org.flow.core.trace.Tracer.throwCallable;
import static org.flow.core.utils.Rethrow.throwConsumer;

@Slf4j
public final class ExecutableUtils {

    public static final String SUBFLOW_TRIGGER_TYPE = "org.flow.plugin.core.flow.Subflow";

    private ExecutableUtils() {
        // prevent initialization
    }

    public static State.Type guessState(Execution execution, boolean transmitFailed, boolean allowedFailure, boolean allowWarning) {
        if (
            transmitFailed &&
                (execution.getState().isFailed() || execution.getState().isPaused() || execution.getState().getCurrent() == State.Type.KILLED
                    || execution.getState().getCurrent() == State.Type.WARNING)
        ) {
            State.Type finalState = (allowedFailure && execution.getState().isFailed()) ? State.Type.WARNING : execution.getState().getCurrent();
            return finalState.equals(State.Type.WARNING) && allowWarning ? State.Type.SUCCESS : finalState;
        } else {
            return State.Type.SUCCESS;
        }
    }

    public static SubflowExecutionResult subflowExecutionResult(TaskRun parentTaskrun, Map<String, Object> outputs, Execution execution) {
        return SubflowExecutionResult.builder()
            .executionId(execution.getId())
            .state(parentTaskrun.getState().getCurrent())
            .parentTaskRun(parentTaskrun.addAttempt(TaskRunAttempt.builder().state(parentTaskrun.getState()).build()))
            .outputs(outputs)
            .build();
    }

    public static <T extends Task & ExecutableTask<?>> Optional<SubflowExecution<?>> subflowExecution(
        RunContext runContext,
        FlowMetaStoreInterface flowMetaStore,
        Execution currentExecution,
        FlowInterface currentFlow,
        T currentTask,
        TaskRun currentTaskRun,
        Map<String, Object> inputs,
        List<Label> labels,
        boolean inheritLabels,
        Property<ZonedDateTime> scheduleDate) throws InternalException {

        // extract a trace context for propagation
        final Optional<TextMapPropagator> propagator = ((DefaultRunContext) runContext).services().tracerFactory()
            .getOpenTelemetry()
            .map(OpenTelemetry::getPropagators)
            .map(ContextPropagators::getTextMapPropagator);

        var tracerFactory = ((DefaultRunContext) runContext).services().tracerFactory();
        var tracer = tracerFactory.getTracer(currentTask.getClass(), "EXECUTOR");

        return tracer.inNewContext(
            currentExecution,
            currentTask.getType(),
            throwCallable(() ->
            {
                String subflowId = runContext.render(currentTask.subflowId().flowId());
                Optional<Integer> subflowRevision = currentTask.subflowId().revision();

                FlowInterface flow = flowMetaStore.findByIdFromTaskForRuntime(
                    currentExecution.getTenantId(),
                    subflowId,
                    subflowRevision,
                    currentExecution.getTenantId(),
                    currentFlow.getId()
                )
                    .orElseThrow(() ->
                    {
                        String msg = "Unable to find flow '" + subflowId + "' with revision '" + subflowRevision.orElse(0) + "'";
                        runContext.logger().error(msg);
                        return new IllegalStateException(msg);
                    });

                if (flow.isDisabled()) {
                    String msg = "Cannot execute flow '%s': it is disabled.".formatted(subflowId);
                    runContext.logger().error(msg);
                    throw new IllegalStateException(msg);
                }

                if (flow instanceof FlowWithException fwe) {
                    // The flow could not be resolved for runtime, either because it is invalid or because
                    // governance blocks it. Which one it was is in the carried message, so state neither here.
                    String msg = "Cannot execute flow '%s': %s".formatted(subflowId, fwe.getException());
                    runContext.logger().error(msg);
                    throw new IllegalStateException(msg);
                }

                int executionDepth = currentExecution.getMetadata().executionDepthOrZero() + 1;
                int maxDepth = ((DefaultRunContext) runContext).services().additionalService(ExecutionDepthConfiguration.class).maxDepth();
                if (executionDepth > maxDepth) {
                    // Backstop against a cross-flow execution cycle that save-time validation cannot see.
                    String msg = "Cannot execute flow '%s': the execution chain exceeded the maximum depth of %d. You can increase this limit via the `flow.execution.depth.max-depth` configuration property."
                        .formatted(subflowId, maxDepth);
                    runContext.logger().error(msg);
                    throw new IllegalStateException(msg);
                }

                List<Label> newLabels = inheritLabels ? new ArrayList<>(filterLabels(currentExecution.getLabels(), flow)) : new ArrayList<>(systemLabels(currentExecution));
                if (labels != null) {
                    labels.forEach(throwConsumer(label -> newLabels.add(new Label(runContext.render(label.key()), runContext.render(label.value())))));
                }

                var variables = ImmutableMap.<String, Object> builder().putAll(
                    Map.of(
                        "executionId", currentExecution.getId(),
                        "flowId", currentFlow.getId(),
                        "flowRevision", currentFlow.getRevision(),
                        "taskRunId", currentTaskRun.getId(),
                        "taskId", currentTaskRun.getTaskId()
                    )
                );
                if (currentTaskRun.getValue() != null) {
                    variables.put("taskRunValue", currentTaskRun.getValue());
                }
                if (currentTaskRun.getIteration() != null) {
                    variables.put("taskRunIteration", currentTaskRun.getIteration());
                }
                if (currentExecution.getLoopRun() != null) {
                    // Store stable loop iteration identifiers so that restarted executions can find this
                    // subflow even after the loopExecution is recreated with a new ID.
                    variables.put("loopTaskRunId", currentExecution.getLoopRun().taskRunId());
                    variables.put("loopIndex", currentExecution.getLoopRun().index());
                }

                // Subflow executions are independent executions — never LOOP kind
                // (LOOP is only for virtual loop-iteration executions, not subflow children)
                ExecutionKind subflowKind = currentExecution.getKind() == ExecutionKind.LOOP ? currentExecution.getLoopRun().parent().getKind() : currentExecution.getKind();
                Execution execution = Execution
                    .newExecution(
                        flow,
                        (f, e) -> runContext.inputAndOutput().readInputs(f, e, inputs),
                        newLabels,
                        runContext.render(scheduleDate).as(ZonedDateTime.class),
                        subflowKind
                    )
                    .withTrigger(
                        ExecutionTrigger.builder()
                            .id(currentTask.getId())
                            .type(currentTask.getType())
                            .variables(variables.build())
                            .build()
                    );
                execution = execution.withMetadata(execution.getMetadata().withExecutionDepth(executionDepth));
                final Execution executionWithDepth = execution;

                if (execution.getInputs().size() < inputs.size()) {
                    Map<String, Object> resolvedInputs = execution.getInputs();
                    for (var inputKey : inputs.keySet()) {
                        if (!resolvedInputs.containsKey(inputKey)) {
                            runContext.logger().warn(
                                "Input {} was provided by parent execution {} for subflow {} but isn't declared at the subflow inputs",
                                inputKey,
                                currentExecution.getId(),
                                currentTask.subflowId().flowId()
                            );
                        }
                    }
                }

                // inject the traceparent into the new execution
                propagator.ifPresent(pg -> pg.inject(Context.current(), executionWithDepth, ExecutionTextMapSetter.INSTANCE));

                return Optional.of(
                    SubflowExecution.builder()
                        .parentTask(currentTask)
                        .parentTaskRun(currentTaskRun.withState(State.Type.RUNNING))
                        .execution(executionWithDepth)
                        .build()
                );
            })
        );
    }

    private static List<Label> filterLabels(List<Label> labels, FlowInterface flow) {
        if (ListUtils.isEmpty(flow.getLabels())) {
            return labels;
        }

        return labels.stream()
            .filter(label -> flow.getLabels().stream().noneMatch(flowLabel -> flowLabel.key().equals(label.key())))
            .toList();
    }

    private static List<Label> systemLabels(Execution execution) {
        return Streams.of(execution.getLabels())
            .filter(label -> label.key().startsWith(Label.SYSTEM_PREFIX))
            .toList();
    }

    public static SubflowExecutionResult subflowExecutionResultFromChildExecution(RunContext runContext, FlowInterface flow, Execution execution, ExecutableTask<?> executableTask,
        TaskRun taskRun) {
        try {
            return executableTask
                .createSubflowExecutionResult(runContext, taskRun, flow, execution, null)
                .orElse(null);
        } catch (Exception e) {
            log.error("Unable to create the Subflow Execution Result", e);
            // we return a fail subflow execution result to end the flow
            return SubflowExecutionResult.builder()
                .executionId(execution.getId())
                .state(State.Type.FAILED)
                .parentTaskRun(taskRun.withState(State.Type.FAILED).withAttempts(List.of(TaskRunAttempt.builder().state(new State().withState(State.Type.FAILED)).build())))
                .build();
        }
    }

    public static boolean isSubflow(Execution execution) {
        return execution.getTrigger() != null && SUBFLOW_TRIGGER_TYPE.equals(execution.getTrigger().getType());
    }
}
