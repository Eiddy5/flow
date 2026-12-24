package org.flow.core.validations;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.flow.core.models.flows.Flow;
import org.flow.core.models.validations.FlowConstraintViolationException;
import org.flow.core.models.validations.ManualConstraintViolation;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runners.VariableRenderer;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;

/**
 * Flow 纯 Java 统一校验服务（对标 {@code pass-auth} 零污染校验架构）。
 * 本服务不依赖 Hibernate Validator，不向宿主容器注册任何全局 {@code Validator}、
 * {@code ValidatorFactory}、{@code ConstraintValidator} 或 {@code ValueExtractor} Bean，
 * 通过纯 Java 反射与规则链统一完成字段注解校验、{@code Property<T>} 解包与动态表达式跳过、
 * 外部未 {@code @Introspected} 插件校验、结构/跨字段规则检查及宿主 {@link FlowNodeValidator} SPI 扩展校验。
 */
@Singleton
public class FlowValidationService {
    private List<FlowNodeValidator> nodeValidators;
    private FlowGraphWalker graphWalker;

    /**
     * 使用 Micronaut 依赖注入构造流程统一校验服务。
     *
     * @param nodeValidators 宿主按需注册的业务节点校验 SPI 列表，允许为 {@code null} 或空列表
     * @param variableRenderer 可选的变量渲染器，用于静态求值文件输入默认值，允许为 {@code null}
     * @param flowDefinitionRepository 可选的流程定义仓储，用于校验测试套件关联流程存在性，允许为 {@code null}
     * @param clock 可选的可控 UTC 毫秒时钟，用于 Cron 触发器未来执行时间校验；为 {@code null} 时兜底使用 {@link FlowClock#system()}
     */
    @Inject
    public FlowValidationService(
        @Nullable List<FlowNodeValidator> nodeValidators,
        @Nullable VariableRenderer variableRenderer,
        @Nullable FlowDefinitionRepository flowDefinitionRepository,
        @Nullable FlowClock clock) {
        this.nodeValidators = nodeValidators == null ? List.of() : List.copyOf(nodeValidators);
        FlowConstraintEvaluator evaluator = new FlowConstraintEvaluator();
        FlowClock resolvedClock = clock != null ? clock : FlowClock.system();
        FlowStructuralRules structuralRules = new FlowStructuralRules(variableRenderer, flowDefinitionRepository, resolvedClock);
        this.graphWalker = new FlowGraphWalker(evaluator, structuralRules);
    }

    /**
     * 创建不依赖 Micronaut 容器的独立纯内存校验服务实例，适用于单测或离线工具。
     *
     * @param nodeValidators 业务节点校验 SPI 列表，允许为 {@code null} 或空列表
     * @return 新的 {@link FlowValidationService} 实例
     */
    public static FlowValidationService standalone(@Nullable List<FlowNodeValidator> nodeValidators) {
        return standalone(nodeValidators, FlowClock.system());
    }

    /**
     * 创建可显式指定时钟的独立纯内存校验服务实例，适用于确定性时间测试。
     *
     * @param nodeValidators 业务节点校验 SPI 列表，允许为 {@code null} 或空列表
     * @param clock 可控 UTC 毫秒时钟；为 {@code null} 时兜底使用 {@link FlowClock#system()}
     * @return 新的 {@link FlowValidationService} 实例
     */
    public static FlowValidationService standalone(
        @Nullable List<FlowNodeValidator> nodeValidators,
        @Nullable FlowClock clock) {
        return new FlowValidationService(nodeValidators, null, null, clock);
    }

    /**
     * 创建不带业务 SPI 的独立纯内存校验服务实例。
     *
     * @return 新的 {@link FlowValidationService} 实例
     */
    public static FlowValidationService standalone() {
        return standalone(List.of());
    }

    /**
     * 对任意模型对象执行全树校验；存在至少一条违例时抛出 {@link FlowConstraintViolationException}。
     *
     * @param model 待校验的模型对象，不能为 {@code null}
     * @param <T> 模型对象类型
     * @throws ConstraintViolationException 当对象为 {@code null} 或存在至少一条校验违例时抛出
     */
    public <T> void validate(T model) throws ConstraintViolationException {
        Optional<ConstraintViolationException> failure = isValid(model);
        if (failure.isPresent()) {
            throw failure.get();
        }
    }

    /**
     * 对任意模型对象执行全树校验并返回全部约束违例集合，不抛出异常。
     *
     * @param model 待校验的模型对象；为 {@code null} 时返回一条根对象非空违例
     * @param <T> 模型对象类型
     * @return 校验违例集合；全部合法时返回空集合
     */
    @SuppressWarnings("unchecked")
    public <T> Set<ConstraintViolation<T>> validateViolations(T model) {
        if (model == null) {
            Set<ConstraintViolation<T>> nullViolations = new LinkedHashSet<>();
            nullViolations.add(ManualConstraintViolation.of(
                "must not be null",
                null,
                (Class<T>) Object.class,
                null,
                "",
                null
            ));
            return Collections.unmodifiableSet(nullViolations);
        }
        return Collections.unmodifiableSet(graphWalker.walk(model));
    }

    /**
     * 对任意模型对象执行全树校验，并将违例结果包装为可选的 {@link ConstraintViolationException}。
     *
     * @param model 待校验的模型对象
     * @param <T> 模型对象类型
     * @return 存在违例时返回包含 {@link FlowConstraintViolationException} 的 {@link Optional}，否则返回空
     */
    public <T> Optional<ConstraintViolationException> isValid(T model) {
        Set<ConstraintViolation<T>> violations = validateViolations(model);
        if (!violations.isEmpty()) {
            return Optional.of(new FlowConstraintViolationException(violations));
        }
        return Optional.empty();
    }

    /**
     * 对流程定义执行完整的保存/发布前校验管线，包括目标流程 ID 防篡改比对、
     * 全树字段/标量/结构规则检查以及全部宿主 {@link FlowNodeValidator} SPI 扩展校验；
     * 存在任意违例时抛出 {@link FlowConstraintViolationException}。
     *
     * @param flow 待校验的流程定义，不能为 {@code null}
     * @param expectedTargetFlowId 更新场景下期望的目标流程 ID（用于防篡改）；新建或无需比对时传 {@code null}
     * @param tenantId 当前操作所属的租户/企业标识，透传给 {@link FlowNodeValidator}，允许为 {@code null}
     * @throws ConstraintViolationException 当存在防篡改冲突、结构或字段违例、或业务域 SPI 违例时抛出
     */
    public void validateFlow(Flow flow, @Nullable String expectedTargetFlowId, @Nullable String tenantId)
        throws ConstraintViolationException {
        Set<ConstraintViolation<Flow>> violations = validateFlowViolations(flow, expectedTargetFlowId, tenantId);
        if (!violations.isEmpty()) {
            throw new FlowConstraintViolationException(violations);
        }
    }

    /**
     * 对流程定义执行完整的保存/发布前校验管线并返回全部约束违例集合，不抛出业务校验异常。
     *
     * @param flow 待校验的流程定义；为 {@code null} 时返回根对象非空违例
     * @param expectedTargetFlowId 期望的目标流程 ID；非空白时要求与 {@code flow.getId()} 严格一致
     * @param tenantId 当前操作所属的租户/企业标识，允许为 {@code null}
     * @return 校验违例集合；全部合法时返回空集合
     */
    @SuppressWarnings("unchecked")
    public Set<ConstraintViolation<Flow>> validateFlowViolations(
        Flow flow,
        @Nullable String expectedTargetFlowId,
        @Nullable String tenantId) {
        Set<ConstraintViolation<Flow>> violations = new LinkedHashSet<>();
        if (flow == null) {
            violations.add(ManualConstraintViolation.of(
                "Flow must not be null",
                null,
                Flow.class,
                null,
                "",
                null
            ));
            return Collections.unmodifiableSet(violations);
        }

        if (expectedTargetFlowId != null
            && !expectedTargetFlowId.isBlank()
            && !expectedTargetFlowId.equals(flow.getId())) {
            violations.add(ManualConstraintViolation.of(
                "Flow id '" + flow.getId() + "' does not match expected targetFlowId '" + expectedTargetFlowId + "'",
                flow,
                Flow.class,
                flow,
                "id",
                flow.getId()
            ));
        }

        violations.addAll(graphWalker.walk(flow));

        for (FlowNodeValidator validator : nodeValidators) {
            try {
                List<FlowValidationIssue> issues = validator.validate(flow, tenantId);
                if (issues != null) {
                    for (FlowValidationIssue issue : issues) {
                        if (issue != null) {
                            violations.add(ManualConstraintViolation.of(
                                issue.message(),
                                flow,
                                Flow.class,
                                flow,
                                issue.path(),
                                issue.invalidValue()
                            ));
                        }
                    }
                }
            } catch (ConstraintViolationException e) {
                if (e.getConstraintViolations() != null) {
                    for (ConstraintViolation<?> violation : e.getConstraintViolations()) {
                        violations.add((ConstraintViolation<Flow>) violation);
                    }
                } else {
                    violations.add(ManualConstraintViolation.of(
                        e.getMessage() == null ? "Flow node validation failed" : e.getMessage(),
                        flow,
                        Flow.class,
                        flow,
                        "",
                        flow
                    ));
                }
            }
        }

        return Collections.unmodifiableSet(violations);
    }
}
