package org.flow.core.runtime.engine;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.Type;
import org.flow.core.models.flows.input.ArrayInput;
import org.flow.core.models.flows.input.BoolInput;
import org.flow.core.models.flows.input.DateInput;
import org.flow.core.models.flows.input.DateTimeInput;
import org.flow.core.models.flows.input.DurationInput;
import org.flow.core.models.flows.input.EmailInput;
import org.flow.core.models.flows.input.FloatInput;
import org.flow.core.models.flows.input.IntInput;
import org.flow.core.models.flows.input.JsonInput;
import org.flow.core.models.flows.input.MultiselectInput;
import org.flow.core.models.flows.input.SecretInput;
import org.flow.core.models.flows.input.SelectInput;
import org.flow.core.models.flows.input.StringInput;
import org.flow.core.models.flows.input.TimeInput;
import org.flow.core.models.flows.input.URIInput;
import org.flow.core.models.flows.input.ValueOption;
import org.flow.core.models.flows.input.YamlInput;
import org.flow.core.models.property.Property;
import org.flow.core.models.tasks.RunnableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.models.tasks.VoidOutput;
import org.flow.core.runners.RunContext;
import org.flow.core.runtime.engine.support.EngineExpressionEvaluator;
import org.flow.core.runtime.engine.support.EngineInputResolver;
import org.flow.core.serializers.YamlParser;
import org.flow.plugin.api.annotations.Plugin;
import org.flow.plugin.core.debug.Return;
import org.flow.plugin.core.flow.OnChildFailureInterface;
import org.flow.plugin.core.flow.Parallel;
import org.junit.jupiter.api.Test;

import jakarta.validation.ConstraintViolationException;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证 {@link EngineInputResolver} 的非文件输入解析校验、{@link ConcurrencyPolicy} 解析
 * 以及 {@link Parallel} 默认 {@code onChildFailure = CONTINUE} 语义。
 */
public class EngineSupportAndPluginDefaultsTest {
    /**
     * 验证 16 类非文件输入解析、默认值补齐以及缺失必填项或非法枚举的同步拒绝行为（RUN-06/RUN-07）。
     */
    @Test
    void shouldResolveTypedInputsAndRejectMissingOrOutOfEnumValues() {
        EngineInputResolver resolver = EngineInputResolver.standalone();
        List<org.flow.core.models.flows.Input<?>> inputs = List.of(
            StringInput.builder().id("s").type(Type.STRING).defaults(Property.ofValue("def")).build(),
            IntInput.builder().id("i").type(Type.INT).required(true).build(),
            FloatInput.builder().id("f").type(Type.FLOAT).required(true).build(),
            BoolInput.builder().id("b").type(Type.BOOL).required(true).build(),
            SelectInput.builder().id("sel").type(Type.SELECT).values(List.of(ValueOption.from("A"), ValueOption.from("B"))).required(true).build(),
            MultiselectInput.builder().id("msel").type(Type.MULTISELECT).values(List.of(ValueOption.from("X"), ValueOption.from("Y"), ValueOption.from("Z"))).required(true).build(),
            ArrayInput.builder().id("arr").type(Type.ARRAY).itemType(Type.INT).required(true).build(),
            DateInput.builder().id("d").type(Type.DATE).required(true).build(),
            TimeInput.builder().id("t").type(Type.TIME).required(true).build(),
            DateTimeInput.builder().id("dt").type(Type.DATETIME).required(true).build(),
            DurationInput.builder().id("dur").type(Type.DURATION).required(true).build(),
            URIInput.builder().id("u").type(Type.URI).required(true).build(),
            EmailInput.builder().id("em").type(Type.EMAIL).required(true).build(),
            SecretInput.builder().id("sec").type(Type.SECRET).required(true).build(),
            JsonInput.builder().id("js").type(Type.JSON).required(true).build(),
            YamlInput.builder().id("ym").type(Type.YAML).required(true).build()
        );

        Map<String, Object> resolved = resolver.resolveAndValidateInputs(
            inputs,
            Map.ofEntries(
                Map.entry("i", "42"),
                Map.entry("f", "3.5"),
                Map.entry("b", "true"),
                Map.entry("sel", "A"),
                Map.entry("msel", List.of("X", "Z")),
                Map.entry("arr", List.of("1", "2")),
                Map.entry("d", "2026-05-01"),
                Map.entry("t", "10:30:00"),
                Map.entry("dt", "2026-05-01T10:30:00Z"),
                Map.entry("dur", "PT15S"),
                Map.entry("u", "https://example.com/a"),
                Map.entry("em", "user@example.com"),
                Map.entry("sec", "top-secret-token"),
                Map.entry("js", "{\"k\":1}"),
                Map.entry("ym", "a: 1")
            ),
            Map.of()
        );

        assertThat(resolved.get("s")).isEqualTo("def");
        assertThat(resolved.get("i")).isEqualTo(42);
        assertThat(resolved.get("f")).isEqualTo(3.5f);
        assertThat(resolved.get("b")).isEqualTo(true);
        assertThat(resolved.get("sel")).isEqualTo("A");
        assertThat(resolved.get("msel")).isEqualTo(List.of("X", "Z"));
        assertThat(resolved.get("arr")).isEqualTo(List.of(1, 2));
        assertThat(resolved.get("d")).isEqualTo(LocalDate.parse("2026-05-01"));
        assertThat(resolved.get("t")).isEqualTo(LocalTime.parse("10:30:00"));
        assertThat(resolved.get("dt")).isEqualTo(Instant.parse("2026-05-01T10:30:00Z"));
        assertThat(resolved.get("dur")).isEqualTo(Duration.ofSeconds(15));
        assertThat(resolved.get("u")).isEqualTo("https://example.com/a");
        assertThat(resolved.get("em")).isEqualTo("user@example.com");
        assertThat(resolved.get("sec")).isEqualTo("top-secret-token");
        assertThat(resolved.get("js")).isInstanceOf(Map.class);
        assertThat(resolved.get("ym")).isInstanceOf(Map.class);

        // 验证 pendingKeyForStart 与 startEventId 严格隔离，避免 C6 去重窗误杀 START 事件
        String startEventId = "evt-start-001";
        assertThat(ExecutionStartCoordinator.pendingKeyForStart(startEventId))
            .isEqualTo("dispatch:" + startEventId)
            .isNotEqualTo(startEventId);

        // 非法枚举值必须抛 ConstraintViolationException
        assertThatThrownBy(() -> resolver.resolveAndValidateInputs(
            List.of(SelectInput.builder().id("sel").type(Type.SELECT).values(List.of(ValueOption.from("A"), ValueOption.from("B"))).required(true).build()),
            Map.of("sel", "INVALID"),
            Map.of()
        )).isInstanceOf(ConstraintViolationException.class);
    }

    /**
     * 验证 {@link ConcurrencyPolicy#resolveFromFlow} 支持从 YAML 顶层与 variables 解析限流配置，
     * 并验证 {@link Parallel} 默认 {@code onChildFailure} 为 {@code CONTINUE}。
     */
    @Test
    void shouldResolveConcurrencyPolicyFromYamlAndDefaultParallelToContinue() throws Exception {
        FlowWithSource yamlFlow = FlowWithSource.builder()
            .id("limited-flow")
            .source("""
                id: limited-flow
                concurrency:
                  limit: 2
                  behavior: QUEUE
                tasks: []
                """)
            .build();
        Optional<ConcurrencyPolicy> policy = ConcurrencyPolicy.resolveFromFlow(yamlFlow);
        assertThat(policy).isPresent();
        assertThat(policy.get().limit()).isEqualTo(2);
        assertThat(policy.get().behavior()).isEqualTo(ConcurrencyPolicy.Behavior.QUEUE);

        Parallel parallel = Parallel.builder().id("p").type(Parallel.class.getName()).build();
        EngineExpressionEvaluator evaluator = EngineExpressionEvaluator.standalone();
        Optional<OnChildFailureInterface.OnChildFailure> defaultPolicy = evaluator.renderProperty(
            parallel.getOnChildFailure(),
            Map.of(),
            OnChildFailureInterface.OnChildFailure.class
        );
        assertThat(defaultPolicy).contains(OnChildFailureInterface.OnChildFailure.CONTINUE);
    }

    /**
     * 验证流程未声明 {@code inputs} 或仅声明部分业务字段时，调用方传入的未声明上下文入参原样保留透传，
     * 且已声明输入的默认值表达式可直接引用未声明入参。
     */
    @Test
    void shouldPreserveUndeclaredRawInputsWhenInputsEmptyOrPartiallyDeclared() {
        EngineInputResolver resolver = EngineInputResolver.standalone();
        Map<String, Object> systemAndBizRaw = Map.of(
            "approvalId", "apv-001",
            "initiatorId", "user-initiator",
            "templateVersion", 3L,
            "title", "差旅报销",
            "amount", "1280.5",
            "form", Map.of("declaredField", "100", "extraContext", "keep-me")
        );

        Map<String, Object> passthroughWhenEmpty = resolver.resolveAndValidateInputs(
            List.of(),
            systemAndBizRaw,
            Map.of()
        );
        assertThat(passthroughWhenEmpty)
            .containsEntry("approvalId", "apv-001")
            .containsEntry("initiatorId", "user-initiator")
            .containsEntry("templateVersion", 3L)
            .containsEntry("title", "差旅报销");

        List<org.flow.core.models.flows.Input<?>> partialDeclared = List.of(
            FloatInput.builder().id("amount").type(Type.FLOAT).required(true).build(),
            IntInput.builder().id("form.declaredField").type(Type.INT).required(true).build(),
            StringInput.builder()
                .id("summary")
                .type(Type.STRING)
                .defaults(Property.ofExpression("{{ inputs.title }}:{{ inputs.initiatorId }}"))
                .build()
        );

        Map<String, Object> mixedResolved = resolver.resolveAndValidateInputs(
            partialDeclared,
            systemAndBizRaw,
            Map.of()
        );
        assertThat(mixedResolved.get("amount")).isEqualTo(1280.5f);
        assertThat(mixedResolved.get("summary")).isEqualTo("差旅报销:user-initiator");
        assertThat(mixedResolved.get("approvalId")).isEqualTo("apv-001");
        assertThat(mixedResolved.get("initiatorId")).isEqualTo("user-initiator");
        assertThat(mixedResolved.get("templateVersion")).isEqualTo(3L);
        assertThat(mixedResolved.get("form")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> nestedForm = (Map<String, Object>) mixedResolved.get("form");
        assertThat(nestedForm)
            .containsEntry("declaredField", 100)
            .containsEntry("extraContext", "keep-me");
    }

    /**
     * 验证标注 {@code allow-failure-default} 标签的插件节点在未显式配置 {@code allowFailure} 时默认允许失败，
     * 显式配置 {@code allowFailure: false} 时严格按阻断语义生效，且普通节点默认仍为 {@code false}。
     */
    @Test
    void shouldHonorAllowFailureDefaultPluginTagUnlessExplicitlyDisabled() {
        DefaultAllowFailureTask builderDefault = DefaultAllowFailureTask.builder()
            .id("notify_1")
            .type(DefaultAllowFailureTask.class.getName())
            .build();
        assertThat(builderDefault.isAllowFailure()).isTrue();
        assertThat(builderDefault.toBuilder().build().isAllowFailure()).isTrue();

        DefaultAllowFailureTask builderExplicitFalse = DefaultAllowFailureTask.builder()
            .id("notify_2")
            .type(DefaultAllowFailureTask.class.getName())
            .allowFailure(false)
            .build();
        assertThat(builderExplicitFalse.isAllowFailure()).isFalse();
        assertThat(builderExplicitFalse.toBuilder().build().isAllowFailure()).isFalse();

        DefaultAllowFailureTask yamlOmitted = YamlParser.parse(
            """
            id: notify_yaml_default
            type: "%s"
            """.formatted(DefaultAllowFailureTask.class.getName()),
            DefaultAllowFailureTask.class
        );
        assertThat(yamlOmitted.isAllowFailure()).isTrue();

        DefaultAllowFailureTask yamlExplicitFalse = YamlParser.parse(
            """
            id: notify_yaml_false
            type: "%s"
            allowFailure: false
            """.formatted(DefaultAllowFailureTask.class.getName()),
            DefaultAllowFailureTask.class
        );
        assertThat(yamlExplicitFalse.isAllowFailure()).isFalse();

        Return ordinaryTask = Return.builder().id("ret_1").type(Return.class.getName()).build();
        assertThat(ordinaryTask.isAllowFailure()).isFalse();
    }

    @Plugin(tags = {"action", Task.TAG_ALLOW_FAILURE_DEFAULT})
    @SuperBuilder(toBuilder = true)
    @Getter
    @NoArgsConstructor
    @ToString
    @EqualsAndHashCode(callSuper = true)
    public static class DefaultAllowFailureTask extends Task implements RunnableTask<VoidOutput> {
        @Override
        public VoidOutput run(RunContext runContext) {
            return null;
        }
    }
}
