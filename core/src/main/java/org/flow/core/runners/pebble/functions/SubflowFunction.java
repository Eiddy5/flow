package org.flow.core.runners.pebble.functions;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.flow.core.models.Label;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.runtime.engine.ExecutionStartCoordinator;
import org.flow.core.runtime.engine.StartOutcome;
import org.flow.core.runtime.engine.StartRequest;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.persistence.ExecutionCasRepository;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.ports.ExecutionTerminalWaiter;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.paas.common.util.StringUtil;

import io.pebbletemplates.pebble.error.PebbleException;
import io.pebbletemplates.pebble.template.EvaluationContext;
import io.pebbletemplates.pebble.template.PebbleTemplate;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;

/**
 * Pebble 内置函数 {@code subflow(...)}：在表单输入渲染期同步触发子流程并经 {@link ExecutionTerminalWaiter}
 * 等待终态结果返回其流程级输出，受最大嵌套深度与超时时长护栏保护。
 */
@Singleton
@FlowDatasourceEnabled
public class SubflowFunction implements FlowFunction {
    /** 函数注册名。 */
    public static final String NAME = "subflow";

    private static final String ID_ARG = "id";
    private static final String INPUTS_ARG = "inputs";
    private static final String REVISION_ARG = "revision";
    private static final String LABELS_ARG = "labels";
    private static final String TIMEOUT_ARG = "timeout";

    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);

    @Inject
    private SubflowFunctionConfiguration configuration;

    @Inject
    private Provider<FlowDefinitionRepository> flowDefinitionRepository;

    @Inject
    private Provider<ExecutionStartCoordinator> executionStartCoordinator;

    @Inject
    private Provider<ExecutionCasRepository> executionCasRepository;

    @Inject
    private Provider<ExecutionTerminalWaiter> executionTerminalWaiter;

    /**
     * 返回 Pebble 函数声明的参数列表。
     *
     * @return 参数名列表
     */
    @Override
    public List<String> getArgumentNames() {
        return List.of(ID_ARG, INPUTS_ARG, REVISION_ARG, LABELS_ARG, TIMEOUT_ARG);
    }

    /**
     * 返回 Pebble 函数的默认参数示例。
     *
     * @return 参数默认值映射
     */
    @Override
    public Map<String, String> getArgumentDefaults() {
        HashMap<String, String> defaults = new HashMap<>();
        defaults.put(ID_ARG, "'my_subflow'");
        defaults.put(INPUTS_ARG, "{'my_input': 'my_value'}");
        defaults.put(REVISION_ARG, null);
        defaults.put(LABELS_ARG, null);
        defaults.put(TIMEOUT_ARG, null);
        return defaults;
    }

    /**
     * 执行 {@code subflow(...)} 函数：校验调用上下文与递归深度，通过 {@link ExecutionStartCoordinator}
     * 同步启动子流程并经 {@link ExecutionTerminalWaiter} 等待终态返回。
     *
     * @param args 参数映射
     * @param self 当前 Pebble 模板
     * @param context 模板求值上下文
     * @param lineNumber 模板行号
     * @return 包含子流程终态与输出的 {@link Result}
     */
    @SuppressWarnings("unchecked")
    @Override
    public Object execute(Map<String, Object> args, PebbleTemplate self, EvaluationContext context, int lineNumber) {
        if (context.getVariable("taskrun") != null || context.getVariable("trigger") != null) {
            throw new PebbleException(
                null,
                "The 'subflow' function can only be used at flow-input render time; it is not supported inside task or trigger properties.",
                lineNumber,
                self.getName()
            );
        }

        String id = (String) args.get(ID_ARG);
        if (id == null || id.isBlank()) {
            throw new PebbleException(null, "The 'subflow' function expects the argument 'id'.", lineNumber, self.getName());
        }

        Map<String, String> flow = (Map<String, String>) context.getVariable("flow");
        if (flow == null) {
            throw new PebbleException(
                null,
                "The 'subflow' function can only be used in a flow context; the caller flow could not be resolved.",
                lineNumber,
                self.getName()
            );
        }
        String tenantId = flow.get("tenantId");
        Integer revision = args.get(REVISION_ARG) == null ? null : ((Number) args.get(REVISION_ARG)).intValue();
        Map<String, Object> rawInputs = (Map<String, Object>) args.get(INPUTS_ARG);
        Map<String, Object> inputs = rawInputs != null ? rawInputs : Map.of();
        List<Label> labels = buildLabels(args.get(LABELS_ARG), self, lineNumber);
        Duration timeout = resolveTimeout(args.get(TIMEOUT_ARG), self, lineNumber);

        int depth = DEPTH.get();
        if (depth >= configuration.maxDepth()) {
            throw new PebbleException(
                null,
                "The 'subflow' function exceeded the maximum nesting depth of " + configuration.maxDepth() + ".",
                lineNumber,
                self.getName()
            );
        }

        DEPTH.set(depth + 1);
        try {
            FlowWithSource targetFlow = (revision == null
                ? flowDefinitionRepository.get().findLatestPublished(tenantId, id)
                : flowDefinitionRepository.get().findByRevision(tenantId, id, revision))
                .orElseThrow(() -> new PebbleException(
                    null,
                    "Unable to find flow '" + id + "'" + (revision != null ? " with revision " + revision : "") + ".",
                    lineNumber,
                    self.getName()
                ));

            if (targetFlow.isDisabled()) {
                throw new PebbleException(
                    null,
                    "Cannot execute flow '" + id + "': it is disabled.",
                    lineNumber,
                    self.getName()
                );
            }

            String executionId = StringUtil.newId();
            ExecutionTerminalWaiter waiter = executionTerminalWaiter.get();
            CompletableFuture<FlowControlEvent> future = waiter.register(tenantId, executionId);
            try {
                StartRequest request = StartRequest.from(
                    tenantId,
                    id,
                    targetFlow.getRevision(),
                    executionId,
                    false,
                    ExecutionKind.SUBFLOW,
                    null,
                    null,
                    null,
                    null,
                    inputs,
                    null,
                    labels,
                    null,
                    null,
                    true,
                    null,
                    depth + 1,
                    1,
                    null,
                    targetFlow,
                    null
                );
                StartOutcome outcome = executionStartCoordinator.get().startSync(request);
                Execution started = outcome.execution();
                State.Type finalState;
                Map<String, Object> outputs;

                if (started.getState().isTerminated()) {
                    finalState = started.getState().getCurrent();
                    outputs = executionCasRepository.get().getOutputs(tenantId, executionId).orElse(Map.of());
                } else {
                    Optional<ExecutionEnvelope> immediate = executionCasRepository.get().loadEnvelope(tenantId, executionId);
                    if (immediate.isPresent() && immediate.get().execution().getState().isTerminated()) {
                        finalState = immediate.get().execution().getState().getCurrent();
                        outputs = immediate.get().outputs();
                    } else {
                        FlowControlEvent event = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                        finalState = event.finalState();
                        outputs = event.outputs();
                    }
                }

                if (finalState != State.Type.SUCCESS && finalState != State.Type.WARNING) {
                    throw new PebbleException(
                        null,
                        "Subflow '" + id + "' ended in state " + finalState + " (execution " + executionId + ").",
                        lineNumber,
                        self.getName()
                    );
                }

                Execution terminalSnapshot = executionCasRepository.get()
                    .loadEnvelope(tenantId, executionId)
                    .map(ExecutionEnvelope::execution)
                    .orElse(started);
                return Result.from(executionId, finalState.name(), outputs, terminalSnapshot.getLabels());
            } catch (PebbleException e) {
                throw e;
            } catch (Exception e) {
                throw new PebbleException(e, "Failed to run subflow '" + id + "': " + e.getMessage(), lineNumber, self.getName());
            } finally {
                waiter.unregister(tenantId, executionId, future);
            }
        } finally {
            int current = DEPTH.get() - 1;
            if (current <= 0) {
                DEPTH.remove();
            } else {
                DEPTH.set(current);
            }
        }
    }

    /**
     * 解析并校验传入的标签映射，禁止覆盖保留系统标签。
     *
     * @param rawLabels 原始标签参数
     * @param self 当前模板
     * @param lineNumber 模板行号
     * @return 构建完成的标签列表
     */
    @SuppressWarnings("unchecked")
    private List<Label> buildLabels(Object rawLabels, PebbleTemplate self, int lineNumber) {
        List<Label> labels = new ArrayList<>();
        if (rawLabels != null) {
            if (!(rawLabels instanceof Map)) {
                throw new PebbleException(null, "The 'subflow' function 'labels' must be a map of string keys to values.", lineNumber, self.getName());
            }
            for (Map.Entry<String, Object> entry : ((Map<String, Object>) rawLabels).entrySet()) {
                if (entry.getValue() == null) {
                    continue;
                }
                String key = entry.getKey();
                if (key.startsWith(Label.SYSTEM_PREFIX) && !key.equals(Label.CORRELATION_ID)) {
                    throw new PebbleException(
                        null,
                        "The 'subflow' function cannot set the system label '" + key + "'.",
                        lineNumber,
                        self.getName()
                    );
                }
                labels.add(new Label(key, String.valueOf(entry.getValue())));
            }
        }
        labels.add(new Label(Label.FROM, Label.FromLabel.SUBFLOW.value));
        return labels;
    }

    /**
     * 解析并校验等待超时参数，限制不得超过配置最大值。
     *
     * @param rawTimeout 原始超时参数
     * @param self 当前模板
     * @param lineNumber 模板行号
     * @return 规范化后的超时时长
     */
    private Duration resolveTimeout(Object rawTimeout, PebbleTemplate self, int lineNumber) {
        Duration timeout;
        if (rawTimeout == null) {
            timeout = configuration.defaultTimeout();
        } else if (rawTimeout instanceof Duration duration) {
            timeout = duration;
        } else if (rawTimeout instanceof String text) {
            try {
                timeout = Duration.parse(text);
            } catch (DateTimeParseException e) {
                throw new PebbleException(
                    e,
                    "The 'subflow' function 'timeout' must be an ISO-8601 duration (e.g. 'PT30S'), got '" + text + "'.",
                    lineNumber,
                    self.getName()
                );
            }
        } else {
            throw new PebbleException(null, "The 'subflow' function 'timeout' must be an ISO-8601 duration string.", lineNumber, self.getName());
        }

        if (timeout.compareTo(configuration.maxTimeout()) > 0) {
            throw new PebbleException(
                null,
                "The 'subflow' function 'timeout' (" + timeout + ") exceeds the maximum allowed (" + configuration.maxTimeout() + ").",
                lineNumber,
                self.getName()
            );
        }
        return timeout;
    }

    /**
     * 返回给模板的子流程精简终态视图。
     *
     * @param id 子流程执行编号
     * @param state 终态名称
     * @param outputs 子流程流程级输出映射
     * @param labels 子流程执行标签键值映射
     */
    public record Result(String id, String state, Map<String, Object> outputs, Map<String, String> labels) {
        /**
         * 通过执行标识、终态名、输出与标签列表构造子流程函数返回值。
         *
         * @param id 执行实例编号
         * @param state 终态名称
         * @param outputs 输出映射
         * @param labelList 标签列表
         * @return 不可变的 {@link Result} 实例
         */
        public static Result from(String id, String state, Map<String, Object> outputs, List<Label> labelList) {
            Map<String, String> labelMap = new LinkedHashMap<>();
            if (labelList != null) {
                for (Label label : labelList) {
                    labelMap.put(label.key(), label.value());
                }
            }
            Map<String, Object> safeOutputs = outputs == null || outputs.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(outputs));
            return new Result(id, state, safeOutputs, Collections.unmodifiableMap(labelMap));
        }
    }
}
