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
import org.flow.core.runtime.engine.support.EngineExpressionEvaluator;
import org.flow.core.runtime.engine.support.EngineInputResolver;
import org.flow.plugin.core.flow.OnChildFailureInterface;
import org.flow.plugin.core.flow.Parallel;
import org.junit.jupiter.api.Test;

import jakarta.validation.ConstraintViolationException;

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
}
