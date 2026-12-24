package org.flow.plugin.core.flow;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.flow.core.models.property.Property;
import org.apache.commons.lang3.tuple.Pair;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.plugin.api.annotations.Example;
import org.flow.plugin.api.annotations.Plugin;
import org.flow.plugin.api.annotations.PluginProperty;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.ExecutionKind;
import org.flow.core.models.executions.NextTaskRun;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.State;
import org.flow.core.models.hierarchies.GraphCluster;
import org.flow.core.models.hierarchies.RelationType;
import org.flow.core.models.property.URIFetcher;
import org.flow.core.models.tasks.ResolvedTask;
import org.flow.core.runners.FlowableUtils;
import org.flow.core.runners.RunContext;
import org.flow.core.runners.InputAndOutput;
import org.flow.core.serializers.JacksonMapper;
import org.flow.core.utils.Either;
import org.flow.core.utils.GraphUtils;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.*;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Execute child tasks for each value in a list.",
    description = """
        Renders `values` (list, map, map, URI, or expression) and runs the child task group once per item.
        The current item is available as `item.value`; `item.index` exposes the index; if the values was a map, the key is available as `item.key`.
        It values was an internal storage URI, the loop will perform one iteration per line.

        Control parallelism with `concurrencyLimit` (0 = unlimited, 1 = fully serialized, N = up to N concurrent task groups). To run tasks inside each group in parallel, wrap them in a `Parallel` task.

        Each loop iteration will execute in an isolated context, to access any loop iteration task outputs outside of the loop, you need to define `outputs`."""
)
@Plugin(
    examples = {
        @Example(
            full = true,
            title = """
                The `{{ item.value }}` from the `loop` task is available to all tasks of the loop, even nested.""",
            code = """
                id: for_loop_example
                namespace: company.team

                tasks:
                  - id: loop
                    type: org.flow.plugin.core.flow.Loop
                    values: ["value 1", "value 2", "value 3"]
                    tasks:
                      - id: before_if
                        type: org.flow.plugin.core.debug.Return
                        format: "Before if {{ item.value }}"
                      - id: if
                        type: org.flow.plugin.core.flow.If
                        condition: '{{ item.value == "value 2" }}'
                        then:
                          - id: after_if
                            type: org.flow.plugin.core.debug.Return
                            format: "After if {{ item.value }}"
                """
        ),
        @Example(
            full = true,
            title = """
                This flow uses YAML-style array for `values`. The task `loop` iterates over a list of values \
                and executes the `return` child task for each value. The `concurrencyLimit` property is set to 2, \
                so the `return` task will run concurrently for the first two values in the list at first. \
                The `return` task will run for the next two values only after the task runs for the first two values \
                have completed.""",
            code = """
                id: for_each_value
                namespace: company.team

                tasks:
                  - id: for_each
                    type: org.flow.plugin.core.flow.Loop
                    values:
                      - value 1
                      - value 2
                      - value 3
                      - value 4
                    concurrencyLimit: 2
                    tasks:
                      - id: return
                        type: org.flow.plugin.core.debug.Return
                        format: "{{ task.id }} with value {{ item.value }}"
                """
        ),
        @Example(
            full = true,
            title = """
                This example shows how to run tasks in parallel for each value in the list. \
                All child tasks of the `parallel` task will run in parallel. \
                However, due to the `concurrencyLimit` property set to 2, \
                only two `parallel` task groups will run at any given time.""",
            code = """
                id: parallel_tasks_example
                namespace: company.team

                tasks:
                  - id: for_each
                    type: org.flow.plugin.core.flow.Loop
                    values: [1, 2, 3, 4, 5, 6, 7, 8, 9, 10]
                    concurrencyLimit: 2
                    tasks:
                      - id: parallel
                        type: org.flow.plugin.core.flow.Parallel
                        tasks:
                        - id: log
                          type: org.flow.plugin.core.log.Log
                          message: Processing {{ item.value }}
                        - id: shell
                          type: org.flow.plugin.scripts.shell.Commands
                          commands:
                            - sleep {{ item.value }}
                """
        ),
        @Example(
            full = true,
            title = """
                This example demonstrates processing data across nested loops of S3 buckets, years, and months. \
                It generates structured identifiers (e.g., `bucket1_2025_March`) by combining values from each loop level, \
                while accessing parent loop values like years and buckets, which can be useful for partitioned \
                storage paths or time-based datasets. The flow uses dynamic expressions referencing parent context.""",
            code = """
                id: loop_multiple_times
                namespace: company.team

                inputs:
                  - id: s3_buckets
                    type: ARRAY
                    itemType: STRING
                    defaults:
                      - bucket1
                      - bucket2

                  - id: years
                    type: ARRAY
                    itemType: INT
                    defaults:
                      - 2025
                      - 2026

                  - id: months
                    type: ARRAY
                    itemType: STRING
                    defaults:
                      - March
                      - April

                tasks:
                  - id: buckets
                    type: org.flow.plugin.core.flow.Loop
                    values: "{{inputs.s3_buckets}}"
                    tasks:
                      - id: year
                        type: org.flow.plugin.core.flow.Loop
                        values: "{{inputs.years}}"
                        tasks:
                          - id: month
                            type: org.flow.plugin.core.flow.Loop
                            values: "{{inputs.months}}"
                            tasks:
                              - id: full_table_name
                                type: org.flow.plugin.core.log.Log
                                message: |
                                  Full table name: {{item.parents[1].value }}_{{item.parent.value}}_{{item.value}}
                                  Direct/current loop (months): {{item.value}}
                                  Value of loop one higher up (years): {{item.parents[0].value}}
                                  Further up (table types): {{item.parents[1].value}}
                """
        ),
    }
)
public class Loop extends AbstractBranch<Loop.Output> {
    public static final String ITERATION_COUNT_OUTPUT = "iterationCount";
    public static final String RUNNING_ITERATIONS_OUTPUT = "runningIterations";
    public static final String TERMINATED_ITERATIONS_OUTPUT = "terminatedIterations";
    public static final String NEXT_OFFSET_OUTPUT = "nextOffset";
    public static final String OUTPUTS_OUTPUT = "outputs";

    private static final ObjectMapper ION_MAPPER = JacksonMapper.ofIon();
    private static final ObjectMapper JSON_MAPPER = JacksonMapper.ofJson(true);
    private static final TypeReference<List<Object>> LIST_TYPE_REFERENCE = new TypeReference<>() {
    };

    @NotNull
    @PluginProperty(dynamic = true)
    @Schema(
        title = "The list of values for which Flow will execute a group of tasks",
        description = """
            Values can be defined as:
            - A list of objects, individual objects will be coalesced to strings
            - A string which will be deserialized as a JSON array
            - An ION file URI, each line will be deserialized as an ION object then coalesced to a string""",
        oneOf = { String.class, Object[].class }
    )
    private Object values;

    @PositiveOrZero
    @NotNull
    @Builder.Default
    @Schema(
        title = "The number of concurrent task groups for each value in the `values` array",
        description = """
            A `concurrencyLimit` of 0 means no limit — all task groups run in parallel.

            A `concurrencyLimit` of 1 means full serialization — only one task group runs at a time, in order.

            A `concurrencyLimit` greater than 1 allows up to the specified number of task groups to run in parallel.
            """
    )
    @PluginProperty
    private Integer concurrencyLimit = 0;

    @Builder.Default
    @Schema(
        title = "Flag specifying whether to fail the current task if any loop iteration fails or is killed."
    )
    @PluginProperty
    private Boolean transmitFailed = true;

    @Schema(
        title = "Output values available and exposed outside the loop.",
        description = "They can be fetched from the execution context using the `outputs` output of the loop task run."
    )
    @PluginProperty(dynamic = true)
    @Valid
    private List<org.flow.core.models.flows.Output> outputs;

    @Schema(
        title = "Specifies how to fetch outputs from loop iterations",
        description = """
            AUTO: check the values, if it comes from an internal storage URI, will resolves to STORE, otherwise, will resolved to FETCH
            FETCH: fetch outputs from loop iterations and make them directly accessible from the execution context
            STORE: store outputs in the internal storage from loop iterations
            """
    )
    @Builder.Default
    @NotNull
    @PluginProperty
    private Loop.FetchType fetchType = FetchType.AUTO;

    @Schema(
        title = "A condition that determines whether the Loop should break its processing.",
        description = """
    A Pebble expression evaluated after each loop iteration. The loop will break and stop processing new iteration only when the expression evaluates to a truthy value (`true`, a non-empty string, a non-zero number).
    Special variables are available:
    - item: the current iteration item variables
    - iteration.executionId: the current iteration execution id
    - iteration.state: the current iteration execution state
    - iteration.outputs: the current iteration execution outputs"""
    )
    private Property<String> breakWhen;

    @Override
    public GraphCluster tasksTree(Execution execution, TaskRun taskRun, List<String> parentValues) throws IllegalVariableEvaluationException {
        GraphCluster subGraph = new GraphCluster(this, taskRun, parentValues, RelationType.DYNAMIC);

        // Loop executes task groups concurrently, not the task inside the group concurrently,
        // so the topology should display it as a sequential.
        GraphUtils.sequential(
            subGraph,
            this.getTasks(),
            this.getErrors(),
            this.getFinally(),
            taskRun,
            execution
        );

        return subGraph;
    }

    @Override
    public Optional<State.Type> resolveState(RunContext runContext, Execution execution, TaskRun parentTaskRun) throws IllegalVariableEvaluationException {
        if (!isMySubExecution(execution, parentTaskRun)) {
            // Not in this loop's own sub-execution — state is managed by the LoopExecutionEventMessageHandler.
            return Optional.empty();
        }

        List<ResolvedTask> childTasks = this.childTasks(runContext, parentTaskRun);

        return FlowableUtils.resolveSequentialState(
            execution,
            childTasks,
            FlowableUtils.resolveTasks(this.getErrors(), parentTaskRun),
            FlowableUtils.resolveTasks(this.getFinally(), parentTaskRun),
            parentTaskRun,
            runContext,
            this.isAllowFailure(),
            this.isAllowWarning()
        );
    }

    @Override
    public List<NextTaskRun> resolveNexts(RunContext runContext, Execution execution, TaskRun parentTaskRun) throws IllegalVariableEvaluationException {
        if (!isMySubExecution(execution, parentTaskRun)) {
            // We are not in this loop's own sub-execution (either we're in the main execution,
            // or in a parent loop's sub-execution), so we don't resolve any next tasks to
            // avoid executing subtasks outside of the dedicated loop iteration execution.
            return Collections.emptyList();
        }

        return FlowableUtils.resolveSequentialNexts(
            execution,
            this.childTasks(runContext, parentTaskRun),
            FlowableUtils.resolveTasks(this.errors, parentTaskRun),
            FlowableUtils.resolveTasks(this._finally, parentTaskRun),
            parentTaskRun
        );
    }

    /**
     * Used by the Executor to compute a loop iteration's output.
     */
    public Map<String, Object> computeIterationOutput(RunContext runContext, Execution execution) throws IllegalVariableEvaluationException, IOException {
        InputAndOutput inputAndOutput = runContext.inputAndOutput();
        Map<String, Object> iterationOutputs = inputAndOutput.renderOutputs(this.getOutputs());
        iterationOutputs = inputAndOutput.typedOutputs(this.getOutputs(), execution, iterationOutputs);

        FetchType finalOutputMode = this.getFetchType() == FetchType.AUTO ? guessOutputMode(runContext) : this.getFetchType();
        if (finalOutputMode == FetchType.STORE) {
            // store the output and replace it by a URI
            byte[] content = ION_MAPPER.writeValueAsBytes(iterationOutputs);
            Path outputFile = runContext.workingDir().createTempFile(content, ".ion");
            URI outputUri = runContext.storage().putFile(outputFile.toFile());
            return Map.of("uri", outputUri.toString());
        }

        return iterationOutputs;
    }

    private FetchType guessOutputMode(RunContext runContext) throws IllegalVariableEvaluationException {
        if (values instanceof String str) {
            String rendered = runContext.render(str);
            return URIFetcher.supports(rendered) ? FetchType.STORE : FetchType.FETCH;
        }
        return FetchType.FETCH;
    }

    // NOTE: this is to document outputs, they are always computed by the executor itself
    @Builder
    @Getter
    public static class Output implements org.flow.core.models.tasks.Output {
        @Schema(title = "The total number of iterations")
        private Integer iterationCount;

        @Schema(title = "The count of running iterations")
        private Integer runningIterations;

        @Schema(title = "The count of terminated iterations per terminal state")
        private Map<State.Type, Integer> terminatedIterations;

        @Schema(
            title = "The list of loop iteration (task runs) outputs, accessible outside of the loop for subsequent tasks",
            description = "Outputs must first be defined using the `outputs` property."
        )
        private List<LoopOutput> outputs;
    }

    @Builder
    @Getter
    public static class LoopOutput {
        @Schema(title = "The task run item information")
        private LoopItem item;

        @Schema(title = "The task run outputs")
        private Map<String, Object> outputs;
    }

    @Builder
    @Getter
    public static class LoopItem {
        @Schema(title = "The task run value")
        private String value;

        @Schema(title = "The task run iteration number")
        private Integer iteration;

        @Schema(title = "The task run key, if applicable")
        private String key;
    }

    public boolean isMySubExecution(Execution execution, TaskRun parentTaskRun) {
        return execution.getKind() == ExecutionKind.LOOP &&
            execution.getLoopRun() != null && execution.getLoopRun().taskRunId().equals(parentTaskRun.getId());
    }

    /**
     * Computes initialization data for URI-backed Loop values (ION file mode).
     * Reads the first batch of values and counts the total in a single file pass.
     *
     * @param runContext the run context
     * @param valuesUri the rendered URI pointing to the ION file
     * @return a {@link UriInit} holding totalCount, active limit, first batch of values, and next byte offset
     */
    public UriInit initFromUri(RunContext runContext, String valuesUri) throws IOException, IllegalVariableEvaluationException {
        int rawLimit = this.concurrencyLimit == 0 ? Integer.MAX_VALUE : this.concurrencyLimit;
        FlowableUtils.LoopInitialValuesFromUri init = FlowableUtils.readAndCountLoopValuesFromUri(runContext, valuesUri, rawLimit);
        int size = init.totalCount();
        int limit = Math.min(this.concurrencyLimit == 0 ? size : this.concurrencyLimit, size);
        return new UriInit(size, limit, init.values(), init.nextOffset());
    }

    /**
     * 计算内存集合（列表或键值映射）循环初始化数据；严格保留列表中的重复元素与原始顺序，不做隐式去重。
     *
     * @param runContext 当前运行上下文；不能为 {@code null}
     * @return 包含总轮次数、并发上限与解析后元素集合的 {@link ValuesInit}
     * @throws IllegalVariableEvaluationException 当集合渲染失败、类型不受支持或包含 {@code null} 元素时抛出
     */
    public ValuesInit initFromValues(RunContext runContext) throws IllegalVariableEvaluationException {
        Either<List<String>, List<Pair<String, String>>> either = resolveValuesPreservingDuplicates(runContext, this.values);
        int size = either.isLeft() ? either.getLeft().size() : either.getRight().size();
        int limit = this.concurrencyLimit == 0 ? size : Math.min(this.concurrencyLimit, size);
        return new ValuesInit(size, limit, either);
    }

    /**
     * 解析集合循环的 {@code values}（支持 JSON 数组/对象字符串、List 或 Map），
     * 严格保留列表重复元素与原始遍历顺序。
     *
     * @param runContext 当前运行上下文；不能为 {@code null}
     * @param rawValues 待解析的集合定义对象；不能为 {@code null}
     * @return 列表形式返回左值 {@code List<String>}，映射形式返回右值 {@code List<Pair<String, String>>}
     * @throws IllegalVariableEvaluationException 当值无法解析为列表或映射，或包含 {@code null} 元素时抛出
     */
    @SuppressWarnings("unchecked")
    public static Either<List<String>, List<Pair<String, String>>> resolveValuesPreservingDuplicates(
        RunContext runContext,
        Object rawValues
    ) throws IllegalVariableEvaluationException {
        if (rawValues instanceof String stringValue) {
            String rendered = runContext.render(stringValue);
            try {
                JsonNode valuesNode = JSON_MAPPER.readTree(rendered);
                if (valuesNode.isArray()) {
                    List<Object> rawList = JSON_MAPPER.convertValue(valuesNode, LIST_TYPE_REFERENCE);
                    List<String> resolved = new java.util.ArrayList<>(rawList.size());
                    for (Object element : rawList) {
                        if (element == null) {
                            throw new IllegalVariableEvaluationException("Found a null value inside the iteration values=" + serializeValue(rawValues));
                        }
                        if (element instanceof String s) {
                            resolved.add(s);
                        } else {
                            resolved.add(serializeValue(element));
                        }
                    }
                    return Either.left(List.copyOf(resolved));
                }
                if (valuesNode.isObject()) {
                    Map<String, Object> mapValues = JSON_MAPPER.convertValue(valuesNode, JacksonMapper.MAP_TYPE_REFERENCE);
                    List<Pair<String, String>> resolved = new java.util.ArrayList<>(mapValues.size());
                    for (Map.Entry<String, Object> entry : mapValues.entrySet()) {
                        resolved.add(Pair.of(entry.getKey(), renderLoopElement(runContext, rawValues, entry.getValue())));
                    }
                    return Either.right(List.copyOf(resolved));
                }
                throw new IllegalVariableEvaluationException(
                    "The `values` must be a list, a map, or an expression that renders to one, but got: '" + rendered + "'."
                );
            } catch (JsonProcessingException e) {
                throw new IllegalVariableEvaluationException(
                    "The `values` must be a list, a map, or an expression that renders to one, but got: '" + rendered + "'.",
                    e
                );
            }
        }
        if (rawValues instanceof List<?> listValue) {
            List<String> resolved = new java.util.ArrayList<>(listValue.size());
            for (Object element : listValue) {
                resolved.add(renderLoopElement(runContext, rawValues, element));
            }
            return Either.left(List.copyOf(resolved));
        }
        if (rawValues instanceof Map<?, ?> mapValue) {
            Map<String, Object> typedMap = (Map<String, Object>) mapValue;
            List<Pair<String, String>> resolved = new java.util.ArrayList<>(typedMap.size());
            for (Map.Entry<String, Object> entry : typedMap.entrySet()) {
                resolved.add(Pair.of(entry.getKey(), renderLoopElement(runContext, rawValues, entry.getValue())));
            }
            return Either.right(List.copyOf(resolved));
        }
        throw new IllegalVariableEvaluationException("Unknown value type: " + (rawValues == null ? "null" : rawValues.getClass()));
    }

    /**
     * 将循环集合中的单个元素渲染并归一化为字符串表示。
     *
     * @param runContext 当前运行上下文
     * @param rawValues 原始集合（用于构造错误信息）
     * @param element 单个元素值
     * @return 渲染后的字符串值
     * @throws IllegalVariableEvaluationException 当元素为 {@code null} 或渲染失败时抛出
     */
    @SuppressWarnings("unchecked")
    private static String renderLoopElement(
        RunContext runContext,
        Object rawValues,
        Object element
    ) throws IllegalVariableEvaluationException {
        if (element == null) {
            throw new IllegalVariableEvaluationException("Found a null value inside the iteration values=" + serializeValue(rawValues));
        }
        if (element instanceof String stringObj) {
            return runContext.render(stringObj);
        }
        if (element instanceof Number number) {
            return runContext.render(number.toString());
        }
        if (element instanceof Boolean boolValue) {
            return String.valueOf(boolValue);
        }
        if (element instanceof Map<?, ?> mapObj) {
            return serializeValue(runContext.render((Map<String, Object>) mapObj));
        }
        if (element instanceof List<?> listObj) {
            return serializeValue(listObj);
        }
        throw new IllegalVariableEvaluationException("Unknown value element type: " + element.getClass());
    }

    /**
     * 将对象序列化为 JSON 字符串。
     *
     * @param value 待序列化对象
     * @return JSON 字符串
     * @throws IllegalVariableEvaluationException 当序列化失败时抛出
     */
    private static String serializeValue(Object value) throws IllegalVariableEvaluationException {
        try {
            return JSON_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalVariableEvaluationException(e);
        }
    }

    /** Holds initialization data computed from a URI-backed ION file. */
    public record UriInit(int totalCount, int limit, List<String> values, long nextOffset) {
    }

    /** Holds initialization data computed from in-memory (list or map) values. */
    public record ValuesInit(int totalCount, int limit, Either<List<String>, List<Pair<String, String>>> values) {
    }

    public enum FetchType {
        AUTO,
        FETCH,
        STORE
    }
}
