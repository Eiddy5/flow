package org.flow.core.validations;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import org.flow.core.models.Label;
import org.flow.core.models.flows.DependsOn;
import org.flow.core.models.flows.Flow;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.Type;
import org.flow.core.models.flows.input.ArrayInput;
import org.flow.core.models.flows.input.IntInput;
import org.flow.core.models.flows.input.StringInput;
import org.flow.core.models.flows.quota.Quota;
import org.flow.core.models.property.Property;
import org.flow.core.models.tasks.Task;
import org.flow.core.models.tasks.WorkerQueueFallback;
import org.flow.core.models.tasks.WorkerSelector;
import org.flow.core.models.triggers.TimeWindow;
import org.flow.core.models.triggers.Window;
import org.flow.core.models.triggers.multipleflows.MultipleCondition;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.test.TestSuite;
import org.flow.core.test.flow.UnitTest;
import org.flow.plugin.core.flow.Dag;
import org.flow.plugin.core.flow.Pause;
import org.flow.plugin.core.flow.Sequential;
import org.flow.plugin.core.flow.Sleep;
import org.flow.plugin.core.flow.Subflow;
import org.flow.plugin.core.flow.Switch;
import org.flow.plugin.core.flow.WorkingDirectory;
import org.flow.plugin.core.log.Log;
import org.flow.plugin.core.trigger.Schedule;
import org.flow.plugin.core.trigger.Webhook;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FlowValidationServiceTest {

    private FlowValidationService service = FlowValidationService.standalone();

    /**
     * 验证 12 个标准 Jakarta 字段约束注解与 {@code @Valid} 嵌套对象级联在纯 Java 校验管线中全部生效。
     */
    @Test
    void shouldValidateAllStandardJakartaConstraintsAndNestedValid() {
        StandardBean valid = new StandardBean(
            "non-null",
            "abc",
            List.of("x"),
            10,
            100,
            1,
            0,
            "abcd",
            "abc-123",
            new BigDecimal("12.34"),
            true,
            null,
            new NestedChild("ok")
        );
        assertThat(service.validateViolations(valid)).isEmpty();

        StandardBean invalid = new StandardBean(
            null,
            "   ",
            List.of(),
            5,
            101,
            0,
            -1,
            "a",
            "INVALID!",
            new BigDecimal("123.456"),
            false,
            "must-be-null",
            new NestedChild(" ")
        );
        Set<ConstraintViolation<StandardBean>> violations = service.validateViolations(invalid);
        assertThat(violations).hasSize(13);
        assertThat(violations)
            .extracting(v -> v.getPropertyPath().toString())
            .contains(
                "notNullField",
                "notBlankField",
                "notEmptyList",
                "minField",
                "maxField",
                "positiveField",
                "positiveOrZeroField",
                "sizeField",
                "patternField",
                "digitsField",
                "assertTrueField",
                "nullField",
                "child.code"
            );
    }

    /**
     * 验证 {@link Property} 静态值解包与动态表达式跳过逻辑，包括 {@code Property<@DurationMin>}
     * 与 {@code Property<List<@Valid ...>>}。
     */
    @Test
    void shouldUnwrapStaticPropertyAndSkipDynamicExpression() {
        Sleep zeroSleep = Sleep.builder()
            .id("sleep_zero")
            .type(Sleep.class.getName())
            .duration(Property.ofValue(Duration.ZERO))
            .build();
        assertThat(service.validateViolations(zeroSleep))
            .anyMatch(v -> v.getMessage().contains("must be a positive duration"));

        Sleep dynamicSleep = Sleep.builder()
            .id("sleep_expr")
            .type(Sleep.class.getName())
            .duration(Property.ofExpression("{{ inputs.sleepDuration }}"))
            .build();
        assertThat(service.validateViolations(dynamicSleep)).isEmpty();

        Pause validPause = Pause.builder()
            .id("pause_ok")
            .type(Pause.class.getName())
            .pauseDuration(Property.ofValue(Duration.ofMillis(1)))
            .build();
        assertThat(service.validateViolations(validPause)).isEmpty();
    }

    /**
     * 验证全部 Flow 标量注解（含精确边界 {@code @DurationMin}、{@code @DurationMax}、{@code @TimezoneId}、
     * {@code @Regex}、{@code @SafeRegexValidation}、{@code @Rfc1123Label}、{@code @JsonString}、
     * {@code @DateFormat}、{@code @NoSystemLabelValidation}、{@code @WindowValidation}）。
     */
    @Test
    void shouldValidateAllFlowScalarAnnotations() {
        ScalarShowcase valid = new ScalarShowcase(
            Duration.ofMinutes(1),
            Duration.ofDays(10),
            "Asia/Shanghai",
            "^[a-z]+$",
            "^[a-z0-9]+$",
            "worker-pool-1",
            "{\"ok\":true}",
            "yyyy-MM-dd",
            new Label("env", "prod"),
            Window.builder().from(LocalTime.of(8, 0)).to(LocalTime.of(12, 0)).build()
        );
        assertThat(service.validateViolations(valid)).isEmpty();

        ScalarShowcase invalid = new ScalarShowcase(
            Duration.ofSeconds(59),
            Duration.ofDays(3651),
            "Mars/Olympus",
            "[unclosed",
            "(a+)+$",
            "Invalid_Label",
            "{not-json",
            "invalid-date-format-QQQQQ-xyz",
            new Label("system.secret", "forbidden"),
            Window.builder().from(LocalTime.of(8, 0)).build()
        );
        Set<ConstraintViolation<ScalarShowcase>> violations = service.validateViolations(invalid);
        assertThat(violations).hasSize(10);

        // 验证 TimeWindow.windowAdvance 允许 PT0S 但拒绝负数
        TimeWindow zeroAdvance = TimeWindow.builder()
            .type(TimeWindow.Type.DURATION_WINDOW)
            .window(Duration.ofMinutes(5))
            .windowAdvance(Duration.ZERO)
            .build();
        assertThat(service.validateViolations(zeroAdvance)).isEmpty();

        TimeWindow negativeAdvance = TimeWindow.builder()
            .type(TimeWindow.Type.DURATION_WINDOW)
            .window(Duration.ofMinutes(5))
            .windowAdvance(Duration.ofSeconds(-1))
            .build();
        assertThat(service.validateViolations(negativeAdvance))
            .anyMatch(v -> v.getMessage().contains("must not be negative"));

        // 验证 Quota 的 @DurationMin(min = "PT1M") 精确边界无参数退化
        Quota belowOneMinute = Quota.builder()
            .duration(Duration.ofSeconds(59))
            .limit(10L)
            .behavior(Quota.Behavior.FAIL)
            .build();
        assertThat(service.validateViolations(belowOneMinute)).isNotEmpty();
    }

    /**
     * 验证 {@link Dag} 循环依赖与孤立依赖检测规则。
     */
    @Test
    void shouldRejectCyclicAndMissingDagDependencies() {
        Log taskA = Log.builder().id("a").type(Log.class.getName()).message("a").build();
        Log taskB = Log.builder().id("b").type(Log.class.getName()).message("b").build();

        Dag cyclicDag = Dag.builder()
            .id("dag_cycle")
            .type(Dag.class.getName())
            .tasks(List.of(
                Dag.DagTask.builder().task(taskA).dependsOn(List.of("b")).build(),
                Dag.DagTask.builder().task(taskB).dependsOn(List.of("a")).build()
            ))
            .build();
        assertThat(service.validateViolations(cyclicDag))
            .anyMatch(v -> v.getMessage().contains("Cyclic dependency detected"));

        Dag missingDepDag = Dag.builder()
            .id("dag_missing")
            .type(Dag.class.getName())
            .tasks(List.of(
                Dag.DagTask.builder().task(taskA).dependsOn(List.of("ghost")).build()
            ))
            .build();
        assertThat(service.validateViolations(missingDepDag))
            .anyMatch(v -> v.getMessage().contains("Not existing task id in dependency"));
    }

    /**
     * 验证 {@link Flow} 重名步骤、禁止自递归、输入依赖成环与声明默认值类型校验规则。
     */
    @Test
    void shouldRejectDuplicateTaskIdsSelfRecursionInputCycleAndInvalidDefault() {
        Log dup1 = Log.builder().id("same_id").type(Log.class.getName()).message("1").build();
        Log dup2 = Log.builder().id("same_id").type(Log.class.getName()).message("2").build();

        Flow duplicateFlow = Flow.builder()
            .id("dup_flow")
            .tasks(List.of(dup1, dup2))
            .build();
        assertThat(service.validateViolations(duplicateFlow))
            .anyMatch(v -> v.getMessage().contains("Duplicate task id with name [same_id]"));

        Subflow recursiveSubflow = Subflow.builder()
            .id("call_self")
            .type(Subflow.class.getName())
            .flowId("self_flow")
            .build();
        Flow recursiveFlow = Flow.builder()
            .id("self_flow")
            .tasks(List.of(recursiveSubflow))
            .build();
        assertThat(service.validateViolations(recursiveFlow))
            .anyMatch(v -> v.getMessage().contains("Recursive call to flow [self_flow]"));

        StringInput inputA = StringInput.builder()
            .id("input_a")
            .type(Type.STRING)
            .dependsOn(new DependsOn(List.of("input_b"), null))
            .build();
        StringInput inputB = StringInput.builder()
            .id("input_b")
            .type(Type.STRING)
            .dependsOn(new DependsOn(List.of("input_a"), null))
            .build();
        IntInput invalidIntDefault = IntInput.builder()
            .id("count")
            .type(Type.INT)
            .min(10)
            .defaults(Property.ofValue(5))
            .build();
        Flow invalidInputsFlow = Flow.builder()
            .id("input_cycle_flow")
            .inputs(List.of(inputA, inputB, invalidIntDefault))
            .tasks(List.of(Log.builder().id("t1").type(Log.class.getName()).message("ok").build()))
            .build();
        Set<ConstraintViolation<Flow>> inputFlowViolations = service.validateViolations(invalidInputsFlow);
        assertThat(inputFlowViolations)
            .anyMatch(v -> v.getMessage().contains("Cycle dependency detected"))
            .anyMatch(v -> v.getMessage().contains("Invalid default for input 'count'"));
    }

    /**
     * 验证 {@link Switch}、{@link Schedule}、{@link org.flow.plugin.core.trigger.Flow}、
     * {@link Webhook}、{@link ArrayInput} 与 {@link WorkingDirectory} 等其余结构规则。
     */
    @Test
    void shouldValidateOtherStructuralRules() {
        Switch emptySwitch = Switch.builder()
            .id("sw")
            .type(Switch.class.getName())
            .value(Property.ofValue("a"))
            .build();
        assertThat(service.validateViolations(emptySwitch))
            .anyMatch(v -> v.getMessage().contains("neither cases or default have any tasks"));

        Schedule invalidCron = Schedule.builder()
            .id("sch")
            .type(Schedule.class.getName())
            .cron("not a valid cron")
            .build();
        assertThat(service.validateViolations(invalidCron))
            .anyMatch(v -> v.getMessage().contains("invalid cron expression"));

        org.flow.plugin.core.trigger.Flow invalidFlowTrigger = org.flow.plugin.core.trigger.Flow.builder()
            .id("ft")
            .type(org.flow.plugin.core.trigger.Flow.class.getName())
            .mode(MultipleCondition.Mode.AT_LEAST)
            .build();
        assertThat(service.validateViolations(invalidFlowTrigger))
            .anyMatch(v -> v.getMessage().contains("minSatisfied"));

        Webhook invalidWebhook = Webhook.builder()
            .id("wh")
            .type(Webhook.class.getName())
            .key("secret")
            .responseContentType("application/xml")
            .build();
        assertThat(service.validateViolations(invalidWebhook))
            .anyMatch(v -> v.getMessage().contains("responseContentType"));

        ArrayInput invalidArrayInput = ArrayInput.builder()
            .id("arr")
            .type(Type.ARRAY)
            .itemType(Type.SECRET)
            .build();
        assertThat(service.validateViolations(invalidArrayInput))
            .anyMatch(v -> v.getMessage().contains("itemType"));

        Task nonRunnableChild = Sequential.builder()
            .id("seq_child")
            .type(Sequential.class.getName())
            .tasks(List.of(Log.builder().id("inner").type(Log.class.getName()).message("hi").build()))
            .build();
        WorkingDirectory invalidWd = WorkingDirectory.builder()
            .id("wd")
            .type(WorkingDirectory.class.getName())
            .tasks(List.of(nonRunnableChild))
            .build();
        assertThat(service.validateViolations(invalidWd))
            .anyMatch(v -> v.getMessage().contains("Only runnable tasks"));

        Log childWithSelector = Log.builder()
            .id("child_sel")
            .type(Log.class.getName())
            .message("hi")
            .workerSelector(new WorkerSelector(List.of("gpu"), WorkerQueueFallback.WAIT))
            .build();
        WorkingDirectory selectorWd = WorkingDirectory.builder()
            .id("wd_sel")
            .type(WorkingDirectory.class.getName())
            .tasks(List.of(childWithSelector))
            .build();
        assertThat(service.validateViolations(selectorWd))
            .anyMatch(v -> v.getMessage().contains("workerSelector"));
    }

    /**
     * 验证 {@link FlowValidationService#validateFlow(Flow, String, String)} 的目标流程 ID 防篡改校验
     * 与宿主 {@link FlowNodeValidator} SPI 扩展校验汇总能力。
     */
    @Test
    void shouldEnforceTargetFlowIdGuardAndInvokeFlowNodeValidatorSpi() {
        FlowNodeValidator hostSpi = (flow, tenantId) -> {
            if ("tenant-a".equals(tenantId)) {
                return List.of(FlowValidationIssue.from("tasks[0].targetBizId", "business node does not exist", "biz-404"));
            }
            return List.of();
        };
        FlowValidationService serviceWithSpi = FlowValidationService.standalone(List.of(hostSpi));

        Flow validFlow = Flow.builder()
            .id("actual_flow")
            .tasks(List.of(Log.builder().id("step1").type(Log.class.getName()).message("hello").build()))
            .build();

        // 目标 ID 与流程声明 ID 不一致 -> 防篡改拒绝
        assertThatThrownBy(() -> serviceWithSpi.validateFlow(validFlow, "expected_flow", "tenant-b"))
            .isInstanceOf(ConstraintViolationException.class)
            .hasMessageContaining("does not match expected targetFlowId");

        // 命中宿主 SPI 违例 -> 抛出聚合违例异常
        assertThatThrownBy(() -> serviceWithSpi.validateFlow(validFlow, "actual_flow", "tenant-a"))
            .isInstanceOf(ConstraintViolationException.class)
            .hasMessageContaining("business node does not exist");

        // 均合法 -> 通过不抛异常
        serviceWithSpi.validateFlow(validFlow, "actual_flow", "tenant-b");
    }

    /**
     * 验证未标注 {@code @Introspected} 的外部第三方插件类也能被纯 Java 反射管线完整校验。
     */
    @Test
    void shouldValidateExternalNonIntrospectedPluginClass() {
        ExternalPluginTask invalidExternal = new ExternalPluginTask(
            " ",
            Property.ofValue(Duration.ZERO),
            Map.of("bad", new ExternalEndpoint(""))
        );
        Set<ConstraintViolation<ExternalPluginTask>> violations = service.validateViolations(invalidExternal);
        assertThat(violations).hasSize(3);
        assertThat(violations)
            .extracting(v -> v.getPropertyPath().toString())
            .containsExactlyInAnyOrder("endpointName", "timeout", "endpoints[bad].url");

        ExternalPluginTask validExternal = new ExternalPluginTask(
            "erp-sync",
            Property.ofValue(Duration.ofSeconds(5)),
            Map.of("primary", new ExternalEndpoint("https://erp.example.com"))
        );
        assertThat(service.validateViolations(validExternal)).isEmpty();
    }

    /**
     * 验证 {@link Schedule} Cron 校验使用显式注入的 {@link FlowClock}，不依赖隐式系统时钟。
     */
    @Test
    void shouldValidateScheduleWithInjectedFlowClock() {
        FlowClock fixedClock = FlowClock.fixed(Instant.parse("2026-01-01T00:00:00Z").toEpochMilli());
        FlowValidationService clockService = FlowValidationService.standalone(List.of(), fixedClock);

        Schedule validSchedule = Schedule.builder()
            .id("daily_job")
            .type(Schedule.class.getName())
            .cron("0 9 * * *")
            .timezone("UTC")
            .build();
        assertThat(clockService.validateViolations(validSchedule)).isEmpty();

        Schedule unreachableSchedule = Schedule.builder()
            .id("impossible_job")
            .type(Schedule.class.getName())
            .cron("0 0 31 2 *")
            .timezone("UTC")
            .build();
        assertThat(clockService.validateViolations(unreachableSchedule))
            .anyMatch(v -> v.getMessage().contains("no valid execution date exists"));
    }

    /**
     * 验证 {@link TestSuite} 校验通过 {@link FlowDefinitionRepository} 检查所属租户目标流程的存在性。
     */
    @Test
    void shouldValidateTestSuiteAgainstFlowDefinitionRepository() {
        FlowDefinitionRepository repository = mock(FlowDefinitionRepository.class);
        FlowWithSource existingFlow = FlowWithSource.builder()
            .tenantId("tenant-1")
            .id("flow-exists")
            .tasks(List.of(Log.builder().id("step1").type(Log.class.getName()).message("ok").build()))
            .build();
        when(repository.findLatest("tenant-1", "flow-exists")).thenReturn(Optional.of(existingFlow));
        when(repository.findLatest("tenant-1", "flow-missing")).thenReturn(Optional.empty());

        FlowValidationService repoService = new FlowValidationService(
            List.of(),
            null,
            repository,
            FlowClock.fixed(Instant.parse("2026-01-01T00:00:00Z").toEpochMilli())
        );

        UnitTest unitTest = UnitTest.builder()
            .id("case-1")
            .type("io.flow.test")
            .assertions(List.of())
            .build();

        TestSuite validSuite = TestSuite.builder()
            .id("suite-ok")
            .tenantId("tenant-1")
            .flowId("flow-exists")
            .testCases(List.of(unitTest))
            .build();
        assertThat(repoService.validateViolations(validSuite)).isEmpty();

        TestSuite missingSuite = TestSuite.builder()
            .id("suite-missing")
            .tenantId("tenant-1")
            .flowId("flow-missing")
            .testCases(List.of(unitTest))
            .build();
        assertThat(repoService.validateViolations(missingSuite))
            .anyMatch(v -> v.getMessage().contains("Flow with id: 'flow-missing' does not exist."));
    }

    /**
     * 覆盖全部 12 个标准 Jakarta 注解的测试载体类（无 {@code @Introspected}）。
     */
    static class StandardBean {
        @NotNull
        private String notNullField;
        @NotBlank
        private String notBlankField;
        @NotEmpty
        private List<String> notEmptyList;
        @Min(10)
        private Integer minField;
        @Max(100)
        private Integer maxField;
        @Positive
        private Integer positiveField;
        @PositiveOrZero
        private Integer positiveOrZeroField;
        @Size(min = 2, max = 6)
        private String sizeField;
        @Pattern(regexp = "^[a-z]+-[0-9]+$")
        private String patternField;
        @Digits(integer = 2, fraction = 2)
        private BigDecimal digitsField;
        @AssertTrue
        private Boolean assertTrueField;
        @Null
        private String nullField;
        @Valid
        private NestedChild child;

        /**
         * 构造标准注解测试载体实例。
         *
         * @param notNullField 非空测试字段
         * @param notBlankField 非空白测试字段
         * @param notEmptyList 非空集合测试字段
         * @param minField 最小值测试字段
         * @param maxField 最大值测试字段
         * @param positiveField 正数测试字段
         * @param positiveOrZeroField 非负数测试字段
         * @param sizeField 长度范围测试字段
         * @param patternField 正则测试字段
         * @param digitsField 位数测试字段
         * @param assertTrueField 布尔真值测试字段
         * @param nullField 必须为空测试字段
         * @param child 级联子对象
         */
        StandardBean(
            String notNullField,
            String notBlankField,
            List<String> notEmptyList,
            Integer minField,
            Integer maxField,
            Integer positiveField,
            Integer positiveOrZeroField,
            String sizeField,
            String patternField,
            BigDecimal digitsField,
            Boolean assertTrueField,
            String nullField,
            NestedChild child) {
            this.notNullField = notNullField;
            this.notBlankField = notBlankField;
            this.notEmptyList = notEmptyList;
            this.minField = minField;
            this.maxField = maxField;
            this.positiveField = positiveField;
            this.positiveOrZeroField = positiveOrZeroField;
            this.sizeField = sizeField;
            this.patternField = patternField;
            this.digitsField = digitsField;
            this.assertTrueField = assertTrueField;
            this.nullField = nullField;
            this.child = child;
        }
    }

    /**
     * 嵌套子对象测试载体。
     */
    static class NestedChild {
        @NotBlank
        private String code;

        /**
         * 构造嵌套子对象。
         *
         * @param code 编码值
         */
        NestedChild(String code) {
            this.code = code;
        }
    }

    /**
     * 覆盖全部 Flow 标量约束注解的测试载体。
     */
    static class ScalarShowcase {
        @DurationMin(min = "PT1M")
        private Duration minDuration;
        @DurationMax(max = "P3650D")
        private Duration maxDuration;
        @TimezoneId
        private String timezone;
        @Regex
        private String regex;
        @SafeRegexValidation
        private String safeRegex;
        @Rfc1123Label
        private String rfcLabel;
        @JsonString
        private String json;
        @DateFormat
        private String dateFormat;
        @NoSystemLabelValidation
        private Label label;
        @Valid
        private Window window;

        /**
         * 构造 Flow 标量注解测试载体。
         *
         * @param minDuration 最小时长测试值
         * @param maxDuration 最大时长测试值
         * @param timezone 时区测试值
         * @param regex 正则语法测试值
         * @param safeRegex 安全正则测试值
         * @param rfcLabel RFC 1123 标签测试值
         * @param json JSON 文本测试值
         * @param dateFormat 日期格式测试值
         * @param label 标签对象测试值
         * @param window 窗口对象测试值
         */
        ScalarShowcase(
            Duration minDuration,
            Duration maxDuration,
            String timezone,
            String regex,
            String safeRegex,
            String rfcLabel,
            String json,
            String dateFormat,
            Label label,
            Window window) {
            this.minDuration = minDuration;
            this.maxDuration = maxDuration;
            this.timezone = timezone;
            this.regex = regex;
            this.safeRegex = safeRegex;
            this.rfcLabel = rfcLabel;
            this.json = json;
            this.dateFormat = dateFormat;
            this.label = label;
            this.window = window;
        }
    }

    /**
     * 模拟未标注 {@code @Introspected} 的第三方插件 JAR 任务类。
     */
    static class ExternalPluginTask {
        @NotBlank
        private String endpointName;
        private Property<@DurationMin(min = "PT1S") Duration> timeout;
        @Valid
        private Map<String, ExternalEndpoint> endpoints;

        /**
         * 构造模拟外部插件任务。
         *
         * @param endpointName 端点名称
         * @param timeout 超时时长属性
         * @param endpoints 端点映射表
         */
        ExternalPluginTask(
            String endpointName,
            Property<Duration> timeout,
            Map<String, ExternalEndpoint> endpoints) {
            this.endpointName = endpointName;
            this.timeout = timeout;
            this.endpoints = endpoints;
        }
    }

    /**
     * 模拟第三方插件嵌套配置类。
     */
    static class ExternalEndpoint {
        @NotBlank
        private String url;

        /**
         * 构造外部端点配置。
         *
         * @param url 端点地址
         */
        ExternalEndpoint(String url) {
            this.url = url;
        }
    }
}
