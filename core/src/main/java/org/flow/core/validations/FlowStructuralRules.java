package org.flow.core.validations;

import java.lang.reflect.Field;
import java.net.URI;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.cronutils.model.Cron;
import com.cronutils.model.time.ExecutionTime;

import org.flow.core.models.Label;
import org.flow.core.models.flows.Data;
import org.flow.core.models.flows.Flow;
import org.flow.core.models.flows.Input;
import org.flow.core.models.flows.input.ArrayInput;
import org.flow.core.models.flows.input.EeOnly;
import org.flow.core.models.flows.input.FileInput;
import org.flow.core.models.flows.input.FormInput;
import org.flow.core.models.flows.input.MultiselectInput;
import org.flow.core.models.property.Property;
import org.flow.core.models.property.PropertyContext;
import org.flow.core.models.tasks.ExecutableTask;
import org.flow.core.models.tasks.RunnableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.models.triggers.AbstractTrigger;
import org.flow.core.models.triggers.TimeWindow;
import org.flow.core.models.triggers.Window;
import org.flow.core.models.triggers.multipleflows.MultipleCondition;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runners.FlowInputOutput;
import org.flow.core.runners.LocalPath;
import org.flow.core.runners.VariableRenderer;
import org.flow.core.test.TestSuite;
import org.flow.core.test.flow.Assertion;
import org.flow.core.utils.ListUtils;
import org.flow.core.utils.PebbleUtil;
import org.flow.plugin.core.flow.Dag;
import org.flow.plugin.core.flow.Switch;
import org.flow.plugin.core.flow.WorkingDirectory;
import org.flow.plugin.core.trigger.AbstractWebhookTrigger;
import org.flow.plugin.core.trigger.Schedule;
import org.flow.plugin.core.trigger.Webhook;

import io.micronaut.http.MediaType;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;

import static org.flow.core.models.Label.READ_ONLY;
import static org.flow.core.models.Label.SYSTEM_PREFIX;

/**
 * 纯 Java 结构与跨字段校验规则链，完整承接原 14 类结构级与跨字段业务模型校验。
 * 本类不注册为 Micronaut Bean，也不实现任何 {@code ConstraintValidator} 接口。
 */
class FlowStructuralRules {
    private static Set<String> allowedWebhookContentTypes = Set.of(
        MediaType.APPLICATION_JSON,
        MediaType.TEXT_PLAIN
    );

    private VariableRenderer variableRenderer;
    private FlowDefinitionRepository flowDefinitionRepository;
    private FlowClock clock;

    /**
     * 构造结构校验规则链实例。
     *
     * @param variableRenderer 可选的变量渲染器，用于静态求值 {@link FileInput} 默认值，可为 {@code null}
     * @param flowDefinitionRepository 可选的流程定义仓储，用于校验 {@link TestSuite} 引用的流程存在性，可为 {@code null}
     * @param clock 可选的可控 UTC 毫秒时钟，用于校验 {@link Schedule} 下一次触发时间；为 {@code null} 时兜底使用 {@link FlowClock#system()}
     */
    FlowStructuralRules(
        VariableRenderer variableRenderer,
        FlowDefinitionRepository flowDefinitionRepository,
        FlowClock clock) {
        this.variableRenderer = variableRenderer;
        this.flowDefinitionRepository = flowDefinitionRepository;
        this.clock = clock != null ? clock : FlowClock.system();
    }

    /**
     * 针对单个对象按其运行时类型执行所有适用的结构与跨字段校验规则，并将违例消息列表返回给调用方。
     *
     * @param target 待校验的对象实例，为 {@code null} 时返回空列表
     * @return 校验违例消息列表；全部合法时返回空列表
     */
    List<String> validate(Object target) {
        List<String> violations = new ArrayList<>();
        if (target == null) {
            return violations;
        }
        if (target instanceof Flow flow) {
            validateFlow(flow, violations);
        }
        if (target instanceof Dag dag) {
            validateDag(dag, violations);
        }
        if (target instanceof Switch switchTask) {
            validateSwitch(switchTask, violations);
        }
        if (target instanceof WorkingDirectory workingDirectory) {
            validateWorkingDirectory(workingDirectory, violations);
        }
        if (target instanceof Schedule schedule) {
            validateSchedule(schedule, violations);
        }
        if (target instanceof org.flow.plugin.core.trigger.Flow flowTrigger) {
            validateFlowTrigger(flowTrigger, violations);
        }
        if (target instanceof Webhook webhook) {
            validateWebhook(webhook, violations);
        }
        if (target instanceof TimeWindow timeWindow) {
            validateTimeWindow(timeWindow, violations);
        }
        if (target instanceof Window window) {
            validateWindow(window, violations);
        }
        if (target instanceof ArrayInput arrayInput) {
            validateArrayInput(arrayInput, violations);
        }
        if (target instanceof MultiselectInput multiselectInput) {
            validateMultiselectInput(multiselectInput, violations);
        }
        if (target instanceof FileInput fileInput) {
            validateFileInput(fileInput, violations);
        }
        if (target instanceof Input<?> input) {
            validateInput(input, violations);
        }
        if (target instanceof Assertion assertion) {
            validateAssertion(assertion, violations);
        }
        if (target instanceof TestSuite testSuite) {
            validateTestSuite(testSuite, violations);
        }
        return violations;
    }

    /**
     * 执行 {@link Flow} 顶层跨字段结构校验，包括重名步骤/触发器/输入/输出、自递归、
     * 输入依赖图、声明默认值类型、系统标签、连字符表达式与企业版专属特性检查。
     *
     * @param value 待校验的流程对象，不能为 {@code null}
     * @param outViolations 违例消息输出列表
     */
    private void validateFlow(Flow value, List<String> outViolations) {
        List<String> violations = new ArrayList<>();
        List<Task> allTasks = value.allTasksWithChilds();

        List<String> taskIds = allTasks.stream()
            .map(Task::getId)
            .filter(id -> id != null)
            .toList();
        List<String> duplicateTaskIds = getDuplicates(taskIds);
        if (!duplicateTaskIds.isEmpty()) {
            violations.add("Duplicate task id with name [" + String.join(", ", duplicateTaskIds) + "]");
        }

        List<String> duplicateTriggerIds = getDuplicates(value.allTriggerIds());
        if (!duplicateTriggerIds.isEmpty()) {
            violations.add("Duplicate trigger id with name [" + String.join(", ", duplicateTriggerIds) + "]");
        }

        if (value.getId() != null) {
            allTasks.stream()
                .filter(task -> task instanceof ExecutableTask<?> executableTask
                    && executableTask.subflowId() != null
                    && value.getId().equals(executableTask.subflowId().flowId()))
                .forEach(task -> violations.add("Recursive call to flow [" + value.getId() + "]"));
        }

        List<String> duplicateInputIds = getDuplicates(
            ListUtils.emptyOnNull(value.getInputs()).stream()
                .filter(input -> input != null && input.getId() != null)
                .map(Data::getId)
                .toList()
        );
        if (!duplicateInputIds.isEmpty()) {
            violations.add("Duplicate input with name [" + String.join(", ", duplicateInputIds) + "]");
        }

        List<String> expandedPaths = Input.collectExpandedPaths(value.getInputs());
        List<String> duplicatePaths = getDuplicates(expandedPaths).stream()
            .filter(path -> path.contains("."))
            .toList();
        if (!duplicatePaths.isEmpty()) {
            violations.add("Duplicate input path [" + String.join(", ", duplicatePaths) + "]");
        }
        for (String ancestor : expandedPaths) {
            for (String descendant : expandedPaths) {
                if (!ancestor.equals(descendant) && descendant.startsWith(ancestor + ".")) {
                    violations.add(String.format(
                        "Input path '%s' conflicts with '%s'; one cannot be nested under the other.",
                        ancestor,
                        descendant
                    ));
                }
            }
        }

        checkFlowInputsDependencyGraph(value, violations);
        collectEeOnlyInputs(value.getInputs(), violations);

        List<String> duplicateOutputIds = getDuplicates(
            ListUtils.emptyOnNull(value.getOutputs()).stream()
                .filter(output -> output != null && output.getId() != null)
                .map(Data::getId)
                .toList()
        );
        if (!duplicateOutputIds.isEmpty()) {
            violations.add("Duplicate output with name [" + String.join(", ", duplicateOutputIds) + "]");
        }

        findMissingInputsForTriggers(value).forEach(violations::add);
        validateDeclaredInputValues(value, violations);

        ListUtils.emptyOnNull(value.getLabels()).stream()
            .filter(label -> label != null
                && label.key() != null
                && label.key().startsWith(SYSTEM_PREFIX)
                && !label.key().equals(READ_ONLY))
            .forEach(label -> violations.add(
                "System labels can only be set by Flow itself, offending label: " + label.key() + "=" + label.value()
            ));

        List<Pattern> inputsWithMinusPatterns = ListUtils.emptyOnNull(value.getInputs()).stream()
            .filter(input -> input != null && input.getId() != null && input.getId().contains("-"))
            .map(input -> Pattern.compile("\\{\\{\\s*inputs\\." + Pattern.quote(input.getId()) + "\\s*\\}\\}"))
            .toList();
        if (!inputsWithMinusPatterns.isEmpty()) {
            List<String> invalidInputRefTasks = allTasks.stream()
                .filter(task -> checkObjectFieldsWithPatterns(task, inputsWithMinusPatterns))
                .map(Task::getId)
                .toList();
            if (!invalidInputRefTasks.isEmpty()) {
                violations.add(
                    "Invalid input reference: use inputs[key-name] instead of inputs.key-name — keys with dashes require bracket notation, offending tasks: ["
                        + String.join(", ", invalidInputRefTasks) + "]"
                );
            }
        }

        List<Pattern> outputsWithMinusPatterns = allTasks.stream()
            .filter(task -> task.getId() != null && task.getId().contains("-"))
            .map(task -> Pattern.compile("\\{\\{\\s*outputs\\." + Pattern.quote(task.getId()) + "\\.[^}]+\\s*\\}\\}"))
            .toList();

        collectEnterpriseOnlyViolations(value, violations);

        if (!outputsWithMinusPatterns.isEmpty()) {
            List<String> invalidOutputRefTasks = allTasks.stream()
                .filter(task -> checkObjectFieldsWithPatterns(task, outputsWithMinusPatterns))
                .map(Task::getId)
                .toList();
            if (!invalidOutputRefTasks.isEmpty()) {
                violations.add(
                    "Invalid output reference: use outputs[key-name] instead of outputs.key-name — keys with dashes require bracket notation, offending tasks: ["
                        + String.join(", ", invalidOutputRefTasks) + "]"
                );
            }

            List<String> invalidOutputRefOutputs = ListUtils.emptyOnNull(value.getOutputs()).stream()
                .filter(output -> checkObjectFieldsWithPatterns(output, outputsWithMinusPatterns))
                .map(Data::getId)
                .toList();
            if (!invalidOutputRefOutputs.isEmpty()) {
                violations.add(
                    "Invalid output reference: use outputs[key-name] instead of outputs.key-name — keys with dashes require bracket notation, offending outputs: ["
                        + String.join(", ", invalidOutputRefOutputs) + "]"
                );
            }
        }

        if (!violations.isEmpty()) {
            outViolations.add("Invalid Flow: " + String.join(", ", violations));
        }
    }

    /**
     * 检查仅企业版支持的任务 {@code assets} 与流程 {@code quotas} 配置。
     *
     * @param flow 待校验流程
     * @param violations 违例消息收集列表
     */
    private void collectEnterpriseOnlyViolations(Flow flow, List<String> violations) {
        flow.allTasks()
            .filter(task -> task != null && task.getAssets() != null)
            .map(task -> "Task '" + task.getId()
                + "' can't have any `assets` because assets are only available in Enterprise Edition.")
            .forEach(violations::add);

        if (!ListUtils.isEmpty(flow.getQuotas())) {
            violations.add("Quotas are only available in Enterprise Edition.");
        }
    }

    /**
     * 递归检查标注 {@link EeOnly} 的企业版专属输入类型。
     *
     * @param inputs 输入列表，允许为 {@code null}
     * @param violations 违例消息收集列表
     */
    private void collectEeOnlyInputs(List<Input<?>> inputs, List<String> violations) {
        for (Input<?> input : ListUtils.emptyOnNull(inputs)) {
            if (input == null) {
                continue;
            }
            if (input.getClass().isAnnotationPresent(EeOnly.class)) {
                violations.add(
                    "Input '" + input.getId() + "' of type " + input.getType()
                        + " is only available in Enterprise Edition."
                );
            }
            if (input instanceof FormInput form) {
                collectEeOnlyInputs(form.getInputs(), violations);
            }
        }
    }

    /**
     * 校验流程输入声明的 {@code dependsOn} 依赖图是否存在缺失引用或循环依赖。
     *
     * @param flow 待校验流程
     * @param violations 违例消息收集列表
     */
    private void checkFlowInputsDependencyGraph(Flow flow, List<String> violations) {
        if (ListUtils.isEmpty(flow.getInputs())) {
            return;
        }
        Map<String, List<String>> graph = new HashMap<>();
        for (Input<?> input : flow.resolvableInputs()) {
            if (input == null || input.getId() == null) {
                continue;
            }
            graph.putIfAbsent(input.getId(), new ArrayList<>());
            if (input.getDependsOn() != null && !ListUtils.isEmpty(input.getDependsOn().inputs())) {
                graph.get(input.getId()).addAll(input.getDependsOn().inputs());
            }
        }

        graph.forEach((key, dependencies) -> {
            for (String depId : dependencies) {
                if (graph.get(depId) == null) {
                    violations.add(String.format("Input with id '%s' depends on a non-existent input '%s'.", key, depId));
                }
            }
            findCycle(key, graph, new HashSet<>(), new HashSet<>(), new ArrayList<>())
                .ifPresent(cycle -> violations.add(String.format(
                    "Cycle dependency detected for input with id '%s': %s",
                    key,
                    cycle
                )));
        });
    }

    /**
     * 深度优先查找输入依赖图中的首个有向环路径。
     *
     * @param id 当前访问的节点 ID
     * @param graph 邻接表
     * @param visiting 当前递归栈中的节点集合
     * @param visited 已确认无环的节点集合
     * @param path 当前遍历路径
     * @return 发现环时返回环路节点列表，否则返回空 {@link Optional}
     */
    private Optional<List<String>> findCycle(
        String id,
        Map<String, List<String>> graph,
        Set<String> visiting,
        Set<String> visited,
        List<String> path) {
        if (visiting.contains(id)) {
            int cycleStartIndex = path.indexOf(id);
            return Optional.of(new ArrayList<>(path.subList(cycleStartIndex, path.size())));
        }
        if (visited.contains(id)) {
            return Optional.empty();
        }
        visiting.add(id);
        path.add(id);
        List<String> dependencies = graph.get(id);
        if (dependencies != null) {
            for (String dependency : dependencies) {
                Optional<List<String>> cycle = findCycle(dependency, graph, visiting, visited, path);
                if (cycle.isPresent()) {
                    return cycle;
                }
            }
        }
        visiting.remove(id);
        visited.add(id);
        path.removeLast();
        return Optional.empty();
    }

    /**
     * 检查流程中支持传入输入的触发器是否遗漏了必填且无默认值的流程输入。
     *
     * @param value 待校验流程
     * @return 缺失输入的违例消息流
     */
    private Stream<String> findMissingInputsForTriggers(Flow value) {
        if (ListUtils.emptyOnNull(value.getTriggers()).isEmpty() || ListUtils.emptyOnNull(value.getInputs()).isEmpty()) {
            return Stream.empty();
        }
        Set<String> inputsNeedingTriggerValue = value.resolvableInputs().stream()
            .filter(input -> input != null && input.getDefaults() == null && !Boolean.FALSE.equals(input.getRequired()))
            .map(Data::getId)
            .collect(Collectors.toCollection(LinkedHashSet::new));
        if (inputsNeedingTriggerValue.isEmpty()) {
            return Stream.empty();
        }

        return value.getTriggers().stream()
            .filter(trigger -> trigger != null)
            .flatMap(trigger -> inputsSuppliedBy(trigger).stream()
                .flatMap(triggerInputs -> {
                    String missingInputs = inputsNeedingTriggerValue.stream()
                        .filter(inputId -> !triggerInputs.supplied().containsKey(inputId))
                        .collect(Collectors.joining(" | "));
                    if (missingInputs.isEmpty()) {
                        return Stream.empty();
                    }
                    return Stream.of("Missing inputs for %s Trigger '%s', missing inputs: '%s'"
                        .formatted(triggerInputs.kind(), trigger.getId(), missingInputs));
                }));
    }

    /**
     * 校验流程中声明的输入默认值及触发器静态传入值是否符合目标输入的类型与约束。
     *
     * @param value 待校验流程
     * @param violations 违例消息收集列表
     */
    private void validateDeclaredInputValues(Flow value, List<String> violations) {
        List<Input<?>> inputs = value.resolvableInputs();
        if (inputs.isEmpty()) {
            return;
        }
        for (Input<?> input : inputs) {
            if (input != null && input.getDefaults() != null) {
                literalValueViolation(input, input.getDefaults().toString())
                    .ifPresent(message -> violations.add(
                        "Invalid default for input '%s': %s".formatted(input.getId(), message)
                    ));
            }
        }
        if (ListUtils.emptyOnNull(value.getTriggers()).isEmpty()) {
            return;
        }

        Map<String, Input<?>> inputsById = inputs.stream()
            .filter(input -> input != null && input.getId() != null)
            .collect(Collectors.toMap(Data::getId, input -> input, (first, second) -> first));
        for (AbstractTrigger trigger : value.getTriggers()) {
            if (trigger == null) {
                continue;
            }
            inputsSuppliedBy(trigger).ifPresent(triggerInputs ->
                triggerInputs.supplied().forEach((inputId, suppliedValue) -> {
                    Input<?> input = inputsById.get(inputId);
                    if (input != null) {
                        literalValueViolation(input, suppliedValue)
                            .ifPresent(message -> violations.add(
                                "Invalid value for input '%s' supplied by %s Trigger '%s': %s"
                                    .formatted(inputId, triggerInputs.kind(), trigger.getId(), message)
                            ));
                    }
                }));
        }
    }

    /**
     * 校验单个字面量值是否满足指定 {@link Input} 的标量类型及约束规则；动态表达式直接跳过。
     *
     * @param input 目标输入定义
     * @param rawValue 字面量原始值
     * @return 校验失败时的错误消息；通过、为表达式或非标量类型时返回空 {@link Optional}
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    private Optional<String> literalValueViolation(Input<?> input, Object rawValue) {
        if (rawValue == null) {
            return Optional.empty();
        }
        String asString = rawValue.toString();
        if (PebbleUtil.containsOpeningBlockDelimiter(asString)) {
            return Optional.empty();
        }
        Object typed;
        try {
            typed = FlowInputOutput.parseScalarInputValue(input.getType(), rawValue).orElse(null);
        } catch (Exception e) {
            return Optional.of("`%s` is not a valid %s value".formatted(asString, input.getType()));
        }
        if (typed == null) {
            return Optional.empty();
        }
        try {
            ((Input) input).validate(typed);
        } catch (ConstraintViolationException e) {
            String message = e.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage)
                .collect(Collectors.joining(", "));
            return Optional.of(message.isEmpty() ? "invalid value" : message);
        }
        return Optional.empty();
    }

    /**
     * 提取触发器静态提供的输入映射。
     *
     * @param trigger 触发器实例
     * @return 支持静态输入的触发器输入描述，否则返回空 {@link Optional}
     */
    private Optional<TriggerInputs> inputsSuppliedBy(AbstractTrigger trigger) {
        if (trigger instanceof Schedule schedule) {
            return Optional.of(TriggerInputs.from(
                "Schedule",
                schedule.getInputs() == null ? Map.of() : schedule.getInputs()
            ));
        }
        if (trigger instanceof AbstractWebhookTrigger webhook) {
            return Optional.of(TriggerInputs.from(
                "Webhook",
                webhook.getInputs() == null ? Map.of() : webhook.getInputs()
            ));
        }
        return Optional.empty();
    }

    /**
     * 检查目标对象声明字段的字符串形式是否命中任一非法连字符表达式模式。
     *
     * @param object 待扫描对象
     * @param patterns 正则模式列表
     * @return 任一字段值匹配任一模式时返回 {@code true}，否则返回 {@code false}
     */
    private boolean checkObjectFieldsWithPatterns(Object object, List<Pattern> patterns) {
        if (object == null || patterns.isEmpty()) {
            return false;
        }
        for (Field field : object.getClass().getDeclaredFields()) {
            try {
                field.setAccessible(true);
                Object fieldValue = field.get(object);
                if (fieldValue == null) {
                    continue;
                }
                String text = fieldValue.toString();
                for (Pattern pattern : patterns) {
                    if (pattern.matcher(text).find()) {
                        return true;
                    }
                }
            } catch (IllegalAccessException e) {
                throw new RuntimeException(e);
            }
        }
        return false;
    }

    /**
     * 返回字符串列表中出现次数超过 1 次的去重元素列表。
     *
     * @param items 待检测元素列表
     * @return 重复元素列表
     */
    private List<String> getDuplicates(List<String> items) {
        return items.stream()
            .distinct()
            .filter(entry -> Collections.frequency(items, entry) > 1)
            .toList();
    }

    /**
     * 校验 {@link Dag} 任务的非空、依赖存在性与无环约束。
     *
     * @param value 待校验的 DAG 任务
     * @param violations 违例消息收集列表
     */
    private void validateDag(Dag value, List<String> violations) {
        if (value.getTasks() == null || value.getTasks().isEmpty()) {
            violations.add("No task defined");
            return;
        }
        List<Dag.DagTask> taskDepends = value.getTasks();
        List<String> invalidDependencyIds = value.dagCheckNotExistTask(taskDepends);
        if (!invalidDependencyIds.isEmpty()) {
            violations.add("Not existing task id in dependency: " + String.join(", ", invalidDependencyIds));
            return;
        }
        ArrayList<String> cyclicDependency = value.dagCheckCyclicDependencies(taskDepends);
        if (!cyclicDependency.isEmpty()) {
            violations.add("Cyclic dependency detected: " + String.join(", ", cyclicDependency));
        }
    }

    /**
     * 校验 {@link Switch} 任务至少在 {@code cases} 或 {@code defaults} 中定义一个子任务。
     *
     * @param value 待校验的 Switch 任务
     * @param violations 违例消息收集列表
     */
    private void validateSwitch(Switch value, List<String> violations) {
        if ((value.getCases() == null || value.getCases().isEmpty())
            && (value.getDefaults() == null || value.getDefaults().isEmpty())) {
            violations.add("No task defined, neither cases or default have any tasks");
        }
    }

    /**
     * 校验 {@link WorkingDirectory} 任务子列表非空、仅含 {@link RunnableTask} 且子任务未设置 {@code workerSelector}。
     *
     * @param value 待校验的 WorkingDirectory 任务
     * @param violations 违例消息收集列表
     */
    private void validateWorkingDirectory(WorkingDirectory value, List<String> violations) {
        if (value.getTasks() == null || value.getTasks().isEmpty()) {
            violations.add("The 'tasks' property cannot be empty");
            return;
        }
        if (value.getTasks().stream().anyMatch(task -> !(task instanceof RunnableTask<?>))) {
            violations.add("Only runnable tasks are allowed as children of a WorkingDirectory task");
            return;
        }
        if (value.getTasks().stream().anyMatch(task -> task.getWorkerSelector() != null)) {
            violations.add("Cannot set routing requirements (workerSelector) on WorkingDirectory sub-tasks, only the WorkingDirectory itself can carry them");
        }
    }

    /**
     * 校验 {@link Schedule} 触发器的 Cron 表达式语法与未来执行时间可达性。
     *
     * @param value 待校验的定时触发器
     * @param violations 违例消息收集列表
     */
    private void validateSchedule(Schedule value, List<String> violations) {
        if (value.getCron() == null) {
            return;
        }
        try {
            Cron parsed = value.parseCron();
            ZonedDateTime referenceDate = Instant.ofEpochMilli(clock.nowMillis()).atZone(ZoneId.systemDefault());
            if (value.getTimezone() != null) {
                try {
                    referenceDate = referenceDate.withZoneSameInstant(ZoneId.of(value.getTimezone()));
                } catch (DateTimeException ignored) {
                    return;
                }
            }
            if (ExecutionTime.forCron(parsed).nextExecution(referenceDate).isEmpty()) {
                violations.add("invalid cron expression '%s': no valid execution date exists".formatted(value.getCron()));
            }
        } catch (IllegalArgumentException e) {
            violations.add("invalid cron expression '" + value.getCron() + "': " + e.getMessage());
        }
    }

    /**
     * 校验 {@link org.flow.plugin.core.trigger.Flow} 上游流程触发器的 {@code AT_LEAST} 与 {@code minSatisfied} 约束。
     *
     * @param value 待校验的上游触发器
     * @param violations 违例消息收集列表
     */
    private void validateFlowTrigger(org.flow.plugin.core.trigger.Flow value, List<String> violations) {
        if (MultipleCondition.Mode.AT_LEAST == value.getMode() && value.getMinSatisfied() == null) {
            violations.add("`minSatisfied` must be set when mode is AT_LEAST");
            return;
        }
        if (value.getMinSatisfied() != null
            && value.getMinSatisfied() > ListUtils.emptyOnNull(value.getDependsOn()).size()) {
            violations.add("`minSatisfied` must be lower than or equal to the number of `dependsOn`");
        }
    }

    /**
     * 校验 {@link Webhook} 触发器的 {@code responseContentType} 仅允许受支持的媒体类型。
     *
     * @param value 待校验的 Webhook 触发器
     * @param violations 违例消息收集列表
     */
    private void validateWebhook(Webhook value, List<String> violations) {
        if (value.getResponseContentType() != null
            && !allowedWebhookContentTypes.contains(value.getResponseContentType())) {
            violations.add("invalid webhook: responseContentType must be either 'application/json' or 'text/plain'");
        }
    }

    /**
     * 校验 {@link TimeWindow} 各窗口类型的必填与互斥字段组合。
     *
     * @param value 待校验的时间窗口配置
     * @param violations 违例消息收集列表
     */
    private void validateTimeWindow(TimeWindow value, List<String> violations) {
        TimeWindow.Type type = value.getType() != null ? value.getType() : TimeWindow.Type.DURATION_WINDOW;
        switch (type) {
            case DAILY_TIME_DEADLINE -> {
                if (value.getWindow() != null) {
                    violations.add("Time window of type `DAILY_TIME_DEADLINE` cannot have a window.");
                }
                if (value.getWindowAdvance() != null) {
                    violations.add("Time window of type `DAILY_TIME_DEADLINE` cannot have a window advance.");
                }
                if (value.getStartTime() != null) {
                    violations.add("Time window of type `DAILY_TIME_DEADLINE` cannot have a start time.");
                }
                if (value.getEndTime() != null) {
                    violations.add("Time window of type `DAILY_TIME_DEADLINE` cannot have an end time.");
                }
                if (violations.isEmpty() && value.getDeadline() == null) {
                    violations.add("Time window of type `DAILY_TIME_DEADLINE` must have a deadline.");
                }
            }
            case DAILY_TIME_WINDOW -> {
                boolean hasForbidden = false;
                if (value.getWindow() != null) {
                    violations.add("Time window of type `DAILY_TIME_WINDOW` cannot have a window.");
                    hasForbidden = true;
                }
                if (value.getWindowAdvance() != null) {
                    violations.add("Time window of type `DAILY_TIME_WINDOW` cannot have a window advance.");
                    hasForbidden = true;
                }
                if (value.getDeadline() != null) {
                    violations.add("Time window of type `DAILY_TIME_WINDOW` cannot have a deadline.");
                    hasForbidden = true;
                }
                if (!hasForbidden) {
                    if (value.getStartTime() == null) {
                        violations.add("Time window of type `DAILY_TIME_WINDOW` must have a start time.");
                    }
                    if (value.getEndTime() == null) {
                        violations.add("Time window of type `DAILY_TIME_WINDOW` must have an end time.");
                    }
                }
            }
            case DURATION_WINDOW -> {
                if (value.getDeadline() != null) {
                    violations.add("Time window of type `DURATION_WINDOW` cannot have a deadline.");
                }
                if (value.getStartTime() != null) {
                    violations.add("Time window of type `DURATION_WINDOW` cannot have a start time.");
                }
                if (value.getEndTime() != null) {
                    violations.add("Time window of type `DURATION_WINDOW` cannot have an end time.");
                }
            }
            case SLIDING_WINDOW -> {
                if (value.getDeadline() != null) {
                    violations.add("Time window of type `SLIDING_WINDOW` cannot have a deadline.");
                }
                if (value.getStartTime() != null) {
                    violations.add("Time window of type `SLIDING_WINDOW` cannot have a start time.");
                }
                if (value.getEndTime() != null) {
                    violations.add("Time window of type `SLIDING_WINDOW` cannot have an end time.");
                }
                if (value.getWindowAdvance() != null) {
                    violations.add("Time window of type `SLIDING_WINDOW` cannot have a window advance.");
                }
            }
        }
    }

    /**
     * 校验 {@link Window} 简写窗口配置各模式的必填与互斥字段组合。
     *
     * @param value 待校验的窗口配置
     * @param violations 违例消息收集列表
     */
    private void validateWindow(Window value, List<String> violations) {
        if (value.getDeadline() != null) {
            if (value.getEvery() != null) {
                violations.add("Window of type `DAILY_TIME_DEADLINE` cannot have an every duration.");
            }
            if (value.getOffset() != null) {
                violations.add("Window of type `DAILY_TIME_DEADLINE` cannot have an offset.");
            }
            if (value.getFrom() != null) {
                violations.add("Window of type `DAILY_TIME_DEADLINE` cannot have a from time.");
            }
            if (value.getTo() != null) {
                violations.add("Window of type `DAILY_TIME_DEADLINE` cannot have a to time.");
            }
            if (value.getLookback() != null) {
                violations.add("Window of type `DAILY_TIME_DEADLINE` cannot have a lookback duration.");
            }
            return;
        }
        if (value.getFrom() != null && value.getTo() != null) {
            if (value.getEvery() != null) {
                violations.add("Window of type `DAILY_TIME_WINDOW` cannot have an every duration.");
            }
            if (value.getOffset() != null) {
                violations.add("Window of type `DAILY_TIME_WINDOW` cannot have an offset.");
            }
            if (value.getLookback() != null) {
                violations.add("Window of type `DAILY_TIME_WINDOW` cannot have a lookback duration.");
            }
            return;
        }
        if (value.getFrom() != null || value.getTo() != null) {
            if (value.getFrom() == null) {
                violations.add("Window of type `DAILY_TIME_WINDOW` must have a from time.");
            } else {
                violations.add("Window of type `DAILY_TIME_WINDOW` must have a to time.");
            }
            return;
        }
        if (value.getLookback() != null) {
            if (value.getOffset() != null) {
                violations.add("Window of type `SLIDING_WINDOW` cannot have an offset.");
            }
            if (value.getEvery() != null) {
                violations.add("Window of type `SLIDING_WINDOW` cannot have an every duration.");
            }
        }
    }

    /**
     * 校验 {@link ArrayInput} 的 {@code itemType} 不允许为嵌套复合类型或受限类型。
     *
     * @param value 待校验的数组输入定义
     * @param violations 违例消息收集列表
     */
    private void validateArrayInput(ArrayInput value, List<String> violations) {
        if (value.getItemType() == org.flow.core.models.flows.Type.ARRAY
            || value.getItemType() == org.flow.core.models.flows.Type.SECRET
            || value.getItemType() == org.flow.core.models.flows.Type.MULTISELECT
            || value.getItemType() == org.flow.core.models.flows.Type.SELECT) {
            violations.add("`itemType` cannot be " + value.getItemType());
        }
    }

    /**
     * 校验 {@link MultiselectInput} 的 {@code itemType} 不允许为嵌套复合类型或受限类型。
     *
     * @param value 待校验的多选输入定义
     * @param violations 违例消息收集列表
     */
    private void validateMultiselectInput(MultiselectInput value, List<String> violations) {
        if (value.getItemType() == org.flow.core.models.flows.Type.ARRAY
            || value.getItemType() == org.flow.core.models.flows.Type.SECRET
            || value.getItemType() == org.flow.core.models.flows.Type.MULTISELECT
            || value.getItemType() == org.flow.core.models.flows.Type.SELECT) {
            violations.add("`itemType` cannot be " + value.getItemType());
        }
    }

    /**
     * 校验 {@link FileInput} 默认值仅支持可立即求值的本地 {@code file://} URI。
     *
     * @param value 待校验的文件输入定义
     * @param violations 违例消息收集列表
     */
    private void validateFileInput(FileInput value, List<String> violations) {
        if (value.getDefaults() == null) {
            return;
        }
        try {
            URI uri;
            if (variableRenderer != null) {
                PropertyContext propertyContext = PropertyContext.create(variableRenderer);
                uri = Property.as(value.getDefaults(), propertyContext, URI.class);
            } else {
                String raw = value.getDefaults().toString();
                if (PebbleUtil.containsOpeningBlockDelimiter(raw)) {
                    throw new IllegalArgumentException("unrendered expression");
                }
                uri = URI.create(raw);
            }
            if (uri != null && !LocalPath.FILE_SCHEME.equals(uri.getScheme())) {
                violations.add("inputs of type 'FILE' only support `defaults` as local files using a file URI");
            }
        } catch (Exception ignore) {
            violations.add("inputs of type 'FILE' only support `defaults` with expression that can be rendered immediately");
        }
    }

    /**
     * 校验通用 {@link Input} 的分组嵌套限制、默认值与必填/预填互斥规则。
     *
     * @param value 待校验的输入定义
     * @param violations 违例消息收集列表
     */
    private void validateInput(Input<?> value, List<String> violations) {
        if (value instanceof FormInput form) {
            if (value.getDefaults() != null || value.getPrefill() != null) {
                violations.add("A FORM input groups other inputs and cannot declare a default value or a prefill.");
                return;
            }
            if (form.getInputs() != null && form.getInputs().stream().anyMatch(child -> child instanceof FormInput)) {
                violations.add("A FORM input cannot contain another FORM input; grouping is limited to a single level.");
                return;
            }
        }
        if (value.getDefaults() != null && Boolean.FALSE.equals(value.getRequired())) {
            violations.add("Inputs with a default value must be required, since the default is always applied.");
            return;
        }
        if (value.getDefaults() != null && value.getPrefill() != null) {
            violations.add("Inputs with a default value cannot also have a prefill.");
        }
    }

    /**
     * 校验测试套件 {@link Assertion} 至少配置了一条实际断言条件。
     *
     * @param value 待校验的断言定义
     * @param violations 违例消息收集列表
     */
    private void validateAssertion(Assertion value, List<String> violations) {
        if (!value.hasAtLeastOneAssertion()) {
            violations.add("Invalid TestSuite Assertion: at least one actual assertion is required (equalTo, greaterThan..)");
        }
    }

    /**
     * 校验 {@link TestSuite} 引用的流程在所属租户中存在（仅当配置了流程定义仓储时执行）。
     *
     * @param value 待校验的测试套件
     * @param violations 违例消息收集列表
     */
    private void validateTestSuite(TestSuite value, List<String> violations) {
        if (flowDefinitionRepository == null) {
            return;
        }
        String tenantId = value.getTenantId();
        String flowId = value.getFlowId();
        if (tenantId == null || tenantId.isBlank() || flowId == null || flowId.isBlank()
            || flowDefinitionRepository.findLatest(tenantId, flowId).isEmpty()) {
            violations.add("Invalid TestSuite: Flow with id: '%s' does not exist.".formatted(flowId));
        }
    }

    /**
     * 触发器静态输入载体记录。
     *
     * @param kind 触发器类型名称
     * @param supplied 静态提供的输入键值对
     */
    private record TriggerInputs(String kind, Map<String, Object> supplied) {
        /**
         * 构造触发器静态输入载体。
         *
         * @param kind 触发器类型名称
         * @param supplied 静态提供的输入映射
         * @return 新的 {@link TriggerInputs} 实例
         */
        static TriggerInputs from(String kind, Map<String, Object> supplied) {
            return new TriggerInputs(kind, supplied == null ? Map.of() : Map.copyOf(supplied));
        }
    }
}
