package org.flow.plugin.core.flow;

import java.time.Duration;

import org.hibernate.validator.constraints.time.DurationMin;
import java.time.LocalDateTime;
import java.util.*;

import com.fasterxml.jackson.annotation.JsonProperty;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.plugin.api.annotations.Example;
import org.flow.plugin.api.annotations.Plugin;
import org.flow.plugin.api.annotations.PluginProperty;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.NextTaskRun;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.Input;
import org.flow.core.models.flows.State;
import org.flow.core.models.hierarchies.AbstractGraph;
import org.flow.core.models.hierarchies.GraphCluster;
import org.flow.core.models.hierarchies.GraphTask;
import org.flow.core.models.hierarchies.RelationType;
import org.flow.core.models.property.Property;
import org.flow.core.models.tasks.FlowableTask;
import org.flow.core.models.tasks.ResolvedTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.runners.FlowableUtils;
import org.flow.core.runners.RunContext;
import org.flow.core.serializers.JacksonMapper;
import org.flow.core.utils.GraphUtils;
import org.flow.core.utils.ListUtils;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.annotation.Nullable;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Pause the flow until it is resumed.",
    description = """
        Stops downstream task scheduling and moves the execution to PAUSED. Resume manually from the UI, via the `/executions/{id}/resume` API, or automatically after `pauseDuration` if set.

        You can declare `onResume` inputs to collect human/automation feedback before continuing."""
)
@Plugin(
    examples = {
        @Example(
            title = "Pause the execution and wait for a manual approval.",
            full = true,
            code = """
                id: human_in_the_loop
                namespace: company.team

                tasks:
                  - id: before_approval
                    type: org.flow.plugin.core.debug.Return
                    format: Output data that needs to be validated by a human

                  - id: pause
                    type: org.flow.plugin.core.flow.Pause

                  - id: run_post_approval
                    type: org.flow.plugin.scripts.shell.Commands
                    taskRunner:
                      type: org.flow.plugin.core.runner.Process
                    commands:
                      - echo "Manual approval received! Continuing the execution..."

                  - id: post_resume
                    type: org.flow.plugin.core.debug.Return
                    format: "{{ task.id }} started on {{ taskrun.startDate }} after the Pause"
                """
        ),
        @Example(
            title = "Vacation approval process pausing the execution for approval and waiting for input from a human to approve or reject the request.",
            full = true,
            code = """
                id: vacation_approval_process
                namespace: company.team

                inputs:
                  - id: request.name
                    type: STRING
                    defaults: Rick Astley

                  - id: request.start_date
                    type: DATE
                    defaults: 2042-07-01

                  - id: request.end_date
                    type: DATE
                    defaults: 2042-07-07

                  - id: slack_webhook_uri
                    type: URI
                    defaults: https://reqres.in/api/slack

                tasks:
                  - id: send_approval_request
                    type: org.flow.plugin.slack.notifications.SlackIncomingWebhook
                    url: "{{ inputs.slack_webhook_uri }}"
                    payload: |
                      {
                        "channel": "#vacation",
                        "text": "Validate holiday request for {{ inputs.request.name }}. To approve the request, click on the `Resume` button here http://localhost:28080/ui/executions/{{flow.namespace}}/{{flow.id}}/{{execution.id}}"
                      }

                  - id: wait_for_approval
                    type: org.flow.plugin.core.flow.Pause
                    onResume:
                      - id: approved
                        description: Whether to approve the request
                        type: BOOL
                        defaults: true
                      - id: reason
                        description: Reason for approval or rejection
                        type: STRING
                        defaults: Well-deserved vacation

                  - id: approve
                    type: org.flow.plugin.core.http.Request
                    uri: https://reqres.in/api/products
                    method: POST
                    contentType: application/json
                    body: "{{ inputs.request }}"

                  - id: log
                    type: org.flow.plugin.core.log.Log
                    message: Status is {{ outputs.wait_for_approval.onResume.reason }}. Process finished with {{ outputs.approve.body }}
                """
        ),
        @Example(
            title = "Pause the execution and set the execution to WARNING if it has not been resumed after 5 minutes.",
            full = true,
            code = """
                id: pause_warn
                namespace: company.team

                tasks:
                  - id: pause
                    type: org.flow.plugin.core.flow.Pause
                    pauseDuration: PT5M
                    behavior: WARN

                  - id: post_resume
                    type: org.flow.plugin.core.debug.Return
                    format: "{{ task.id }} started on {{ taskrun.startDate }} after the Pause"
                """
        )
    }
)
public class Pause extends Task implements FlowableTask<Pause.Output> {
    @Schema(
        title = "Duration of the pause - if not set, the task will wait forever to be manually resumed except if a timeout is set, in this case, the timeout will be honored.",
        description = "The duration is a string in [ISO 8601 Duration](https://en.wikipedia.org/wiki/ISO_8601#Durations) format, e.g. `PT1H` for 1 hour, `PT30M` for 30 minutes, `PT10S` for 10 seconds, `P1D` for 1 day, etc. If no pauseDuration and no timeout are configured, the execution will never end until it's manually resumed from the UI or API.",
        implementation = Duration.class
    )
    private Property<@DurationMin(millis = 1, message = "must be a positive duration") Duration> pauseDuration;

    @Schema(
        title = "Pause behavior, by default set to RESUME. This property controls happens when a pause task reach its duration.",
        description = """
            Tasks that are resumed before the duration (for example, from the UI) will not use the behavior property but will always succeed.
            Possible values are:
            - RESUME: continues with the execution
            - WARN: ends the Pause task in WARNING and continues with the execution
            - FAIL: fails the Pause task
            - CANCEL: cancels the execution"""
    )
    @NotNull
    @Builder.Default
    protected Property<Behavior> behavior = Property.ofValue(Behavior.RESUME);

    @Valid
    @Schema(
        title = "A runnable task that will be executed when it's paused"
    )
    @PluginProperty
    private Task onPause;

    @Valid
    @Schema(
        title = "Inputs to be passed to the execution when it's resumed",
        description = "Before resuming the execution, the user will be prompted to fill in these inputs. The inputs can be used to pass additional data to the execution, which is useful for human-in-the-loop scenarios. The `onResume` inputs work the same way as regular flow inputs — they can be of any type and can have default values. You can access those values in downstream tasks using the `onResume` output of the Pause task."
    )
    @PluginProperty
    private List<Input<?>> onResume;

    @Valid
    protected List<Task> errors;

    @Valid
    @JsonProperty("finally")
    @Getter(AccessLevel.NONE)
    protected List<Task> _finally;

    public List<Task> getFinally() {
        return this._finally;
    }

    @Override
    public AbstractGraph tasksTree(Execution execution, TaskRun taskRun, List<String> parentValues) throws IllegalVariableEvaluationException {
        if (ListUtils.isEmpty(errors) && ListUtils.isEmpty(_finally)) {
            return new GraphTask(this, taskRun, parentValues, RelationType.SEQUENTIAL);
        }

        GraphCluster subGraph = new GraphCluster(this, taskRun, parentValues, RelationType.SEQUENTIAL);

        GraphUtils.sequential(
            subGraph,
            this.getOnPause() != null ? List.of(this.getOnPause()) : Collections.emptyList(),
            this.errors,
            this._finally,
            taskRun,
            execution
        );

        return subGraph;
    }

    @Override
    public List<Task> allChildTasks() {
        return ListUtils.concat(
            this.getOnPause() != null ? List.of(this.getOnPause()) : null,
            this.getErrors(),
            this.getFinally()
        );
    }

    @Override
    public List<ResolvedTask> childTasks(RunContext runContext, TaskRun parentTaskRun) throws IllegalVariableEvaluationException {
        if (onPause != null) {
            return FlowableUtils.resolveTasks(List.of(onPause), parentTaskRun);
        }
        return Collections.emptyList();
    }

    @Override
    public List<NextTaskRun> resolveNexts(RunContext runContext, Execution execution, TaskRun parentTaskRun) throws IllegalVariableEvaluationException {
        if (this.needPause(parentTaskRun) || (parentTaskRun.getState().getCurrent() == State.Type.PAUSED)) {
            return Collections.emptyList();
        }

        // get back the original state of the Pause task
        State.Type terminalState = findTerminalState(runContext);
        return FlowableUtils.resolveSequentialNexts(
            execution,
            this.childTasks(runContext, parentTaskRun),
            FlowableUtils.resolveTasks(this.errors, parentTaskRun),
            FlowableUtils.resolveTasks(this._finally, parentTaskRun),
            parentTaskRun,
            terminalState
        );
    }

    @SuppressWarnings("unchecked")
    private static State.Type findTerminalState(RunContext runContext) {
        Map<String, Object> outputs = runContext.currentOutput();
        Map<String, Object> resumed = (Map<String, Object>) outputs.get("resumed");
        return resumed.isEmpty() || !resumed.containsKey("to") ? State.Type.SUCCESS : State.Type.valueOf((String) resumed.get("to"));
    }

    private boolean needPause(TaskRun parentTaskRun) {
        return parentTaskRun.getState().getCurrent() == State.Type.RUNNING &&
            parentTaskRun.getState().getHistories().stream().noneMatch(history -> history.getState() == State.Type.PAUSED);
    }

    /**
     * 解析 {@link Pause} 任务当前应流转的目标状态；执行已处于 {@link State.Type#KILLING} 时不再转入
     * {@link State.Type#PAUSED}，返回空结果交由执行器终止链路收敛。
     *
     * @param runContext 当前任务的运行上下文，不能为 {@code null}
     * @param execution 所属执行实例，不能为 {@code null}
     * @param parentTaskRun 当前 {@link Pause} 对应的任务运行记录，不能为 {@code null}
     * @return 解析出的目标状态；尚无状态变更或处于终止阶段时返回空 {@link Optional}
     * @throws IllegalVariableEvaluationException 渲染相关属性或读取上下文变量失败时抛出
     */
    @Override
    public Optional<State.Type> resolveState(RunContext runContext, Execution execution, TaskRun parentTaskRun) throws IllegalVariableEvaluationException {
        if (execution.getState().getCurrent() == State.Type.KILLING) {
            return Optional.empty();
        }
        if (this.needPause(parentTaskRun)) {
            return Optional.of(State.Type.PAUSED);
        }

        // get back the original state of the Pause task
        State.Type terminalState = findTerminalState(runContext);
        return FlowableUtils.resolveState(
            execution,
            this.childTasks(runContext, parentTaskRun),
            FlowableUtils.resolveTasks(this.getErrors(), parentTaskRun),
            FlowableUtils.resolveTasks(this.getFinally(), parentTaskRun),
            parentTaskRun,
            runContext,
            isAllowFailure(),
            isAllowWarning(),
            terminalState
        );
    }

    public Map<String, Object> generateOutputs(Map<String, Object> inputs, Resumed resumed) {
        Output build = Output.builder()
            .onResume(inputs)
            .resumed(resumed)
            .build();

        return JacksonMapper.toMap(build);
    }

    @Builder
    @Getter
    public static class Output implements org.flow.core.models.tasks.Output {
        private Map<String, Object> onResume;

        @Schema(title = "Resumed information: when and by who the execution was resumed")
        private Resumed resumed;
    }

    public record Resumed(@Nullable String by, LocalDateTime on, State.Type to) {
        public static Resumed now() {
            return new Resumed(null, LocalDateTime.now(), State.Type.SUCCESS);
        }

        public static Resumed now(State.Type to) {
            return new Resumed(null, LocalDateTime.now(), to);
        }

        public static Resumed now(String by) {
            return new Resumed(by, LocalDateTime.now(), State.Type.SUCCESS);
        }

        public static Resumed now(String by, State.Type to) {
            return new Resumed(by, LocalDateTime.now(), to);
        }
    }

    public enum Behavior {
        RESUME(State.Type.RUNNING),
        WARN(State.Type.WARNING),
        CANCEL(State.Type.CANCELLED),
        FAIL(State.Type.FAILED);

        private final State.Type executionState;

        Behavior(State.Type executionState) {
            this.executionState = executionState;
        }

        public State.Type mapToState() {
            return this.executionState;
        }
    }
}
