package org.flow.core.runtime.engine;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.flow.core.models.Label;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.LoopRunMeta;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 状态机请求派生的子执行规格，用于承接 {@code Subflow}、{@code Loop} 迭代子执行、
 * {@code Subflow.restartBehavior=RETRY_FAILED} 原位重启子实例以及
 * {@code CREATE_NEW_EXECUTION} 重试派生新实例的统一创建/恢复参数。
 *
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param executionId 预分配的子执行实例编号（或待原位重启的原失败子实例编号）；不能为 {@code null} 或空白
 * @param flowId 目标流程标识；不能为 {@code null} 或空白
 * @param flowRevision 指定目标版本号；为 {@code null} 时使用最新正式版本
 * @param kind 子执行类型（{@link ExecutionKind#SUBFLOW}/{@link ExecutionKind#LOOP}/{@link ExecutionKind#NORMAL}）；不能为 {@code null}
 * @param parentExecutionId 直接父执行实例编号；不能为 {@code null} 或空白
 * @param originalExecutionId 最初源执行实例编号；允许为 {@code null}
 * @param parentTaskRunId 派生来源的父步骤运行记录标识；允许为 {@code null}
 * @param loopRun 循环子执行祖先栈元数据；仅 {@link ExecutionKind#LOOP} 非空
 * @param inputs 传递给子执行的输入参数映射；防御性复制为不可变映射
 * @param variables 传递给子执行的初始变量映射；防御性复制为不可变映射
 * @param labels 传递给子执行的标签列表；防御性复制为不可变列表
 * @param actorId 触发操作者标识；允许为 {@code null}
 * @param scheduleAtMillis 延迟启动的 UTC 毫秒时间戳；立即启动时为 {@code null}
 * @param executionDepth 子执行相对根实例的嵌套深度（用于最大深度 10 护栏）；不能小于 0
 * @param attemptNumber 新实例的重试尝试序号（用于 {@code CREATE_NEW_EXECUTION}）；必须大于等于 1
 * @param waitForCompletion 父步骤是否同步等待该子执行完成（仅 {@code Subflow} 有效，决定启动失败时是否向父步骤回传失败）
 * @param restartExisting 为 {@code true} 时表示按 {@code Subflow.restartBehavior=RETRY_FAILED} 原位重启已有失败子实例；
 *                        为 {@code false} 时表示创建全新子执行实例
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ChildExecutionSpec(
    String tenantId,
    String executionId,
    String flowId,
    Integer flowRevision,
    ExecutionKind kind,
    String parentExecutionId,
    String originalExecutionId,
    String parentTaskRunId,
    LoopRunMeta loopRun,
    Map<String, Object> inputs,
    Map<String, Object> variables,
    List<Label> labels,
    String actorId,
    Long scheduleAtMillis,
    int executionDepth,
    int attemptNumber,
    boolean waitForCompletion,
    boolean restartExisting
) {
    /**
     * 紧凑构造方法，校验必填标识、深度与尝试序号并对集合和映射做防御性不可变复制。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 子执行编号；不能为 {@code null} 或空白
     * @param flowId 目标流程标识；不能为 {@code null} 或空白
     * @param flowRevision 目标版本号；允许为 {@code null}
     * @param kind 子执行类型；不能为 {@code null}
     * @param parentExecutionId 直接父执行编号；不能为 {@code null} 或空白
     * @param originalExecutionId 最初源执行编号；允许为 {@code null}
     * @param parentTaskRunId 父步骤运行记录标识；允许为 {@code null}
     * @param loopRun 循环祖先栈元数据；允许为 {@code null}
     * @param inputs 输入映射；允许为 {@code null}
     * @param variables 初始变量映射；允许为 {@code null}
     * @param labels 标签列表；允许为 {@code null}
     * @param actorId 操作者标识；允许为 {@code null}
     * @param scheduleAtMillis 延迟启动时间 UTC 毫秒值；允许为 {@code null}
     * @param executionDepth 子执行深度；不能小于 0
     * @param attemptNumber 重试尝试序号；必须大于等于 1
     * @param waitForCompletion 是否同步等待完成
     * @param restartExisting 是否原位重启原失败子实例
     * @throws IllegalArgumentException 当必填标识为空白、{@code executionDepth < 0} 或 {@code attemptNumber < 1} 时抛出
     * @throws NullPointerException 当 {@code kind} 为 {@code null} 时抛出
     */
    public ChildExecutionSpec {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("executionId must not be blank");
        }
        if (flowId == null || flowId.isBlank()) {
            throw new IllegalArgumentException("flowId must not be blank");
        }
        Objects.requireNonNull(kind, "kind must not be null");
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            throw new IllegalArgumentException("parentExecutionId must not be blank");
        }
        if (executionDepth < 0) {
            throw new IllegalArgumentException("executionDepth must be >= 0");
        }
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("attemptNumber must be >= 1");
        }
        inputs = copyNullableValueMap(inputs);
        variables = copyNullableValueMap(variables);
        labels = labels == null ? List.of() : List.copyOf(labels);
    }

    /**
     * 创建包含全部字段的子执行规格实例。外部调用方必须通过本工厂或语义工厂构造，不得直接调用构造方法。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 子执行编号；不能为 {@code null} 或空白
     * @param flowId 目标流程标识；不能为 {@code null} 或空白
     * @param flowRevision 目标版本号；允许为 {@code null}
     * @param kind 子执行类型；不能为 {@code null}
     * @param parentExecutionId 直接父执行编号；不能为 {@code null} 或空白
     * @param originalExecutionId 最初源执行编号；允许为 {@code null}
     * @param parentTaskRunId 父步骤运行记录标识；允许为 {@code null}
     * @param loopRun 循环祖先栈元数据；允许为 {@code null}
     * @param inputs 输入映射；允许为 {@code null}
     * @param variables 初始变量映射；允许为 {@code null}
     * @param labels 标签列表；允许为 {@code null}
     * @param actorId 操作者标识；允许为 {@code null}
     * @param scheduleAtMillis 延迟启动时间 UTC 毫秒值；允许为 {@code null}
     * @param executionDepth 子执行深度；不能小于 0
     * @param attemptNumber 重试尝试序号；必须大于等于 1
     * @param waitForCompletion 是否同步等待完成
     * @param restartExisting 是否原位重启已有失败子实例
     * @return 不可变的 {@link ChildExecutionSpec} 实例
     */
    public static ChildExecutionSpec from(
        String tenantId,
        String executionId,
        String flowId,
        Integer flowRevision,
        ExecutionKind kind,
        String parentExecutionId,
        String originalExecutionId,
        String parentTaskRunId,
        LoopRunMeta loopRun,
        Map<String, Object> inputs,
        Map<String, Object> variables,
        List<Label> labels,
        String actorId,
        Long scheduleAtMillis,
        int executionDepth,
        int attemptNumber,
        boolean waitForCompletion,
        boolean restartExisting
    ) {
        return new ChildExecutionSpec(
            tenantId,
            executionId,
            flowId,
            flowRevision,
            kind,
            parentExecutionId,
            originalExecutionId,
            parentTaskRunId,
            loopRun,
            inputs,
            variables,
            labels,
            actorId,
            scheduleAtMillis,
            executionDepth,
            attemptNumber,
            waitForCompletion,
            restartExisting
        );
    }

    /**
     * 创建新建子执行规格（{@code restartExisting = false}）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 子执行编号；不能为 {@code null} 或空白
     * @param flowId 目标流程标识；不能为 {@code null} 或空白
     * @param flowRevision 目标版本号；允许为 {@code null}
     * @param kind 子执行类型；不能为 {@code null}
     * @param parentExecutionId 直接父执行编号；不能为 {@code null} 或空白
     * @param originalExecutionId 最初源执行编号；允许为 {@code null}
     * @param parentTaskRunId 父步骤运行记录标识；允许为 {@code null}
     * @param loopRun 循环祖先栈元数据；允许为 {@code null}
     * @param inputs 输入映射；允许为 {@code null}
     * @param variables 初始变量映射；允许为 {@code null}
     * @param labels 标签列表；允许为 {@code null}
     * @param actorId 操作者标识；允许为 {@code null}
     * @param scheduleAtMillis 延迟启动时间 UTC 毫秒值；允许为 {@code null}
     * @param executionDepth 子执行深度；不能小于 0
     * @param attemptNumber 重试尝试序号；必须大于等于 1
     * @param waitForCompletion 是否同步等待完成
     * @return 不可变的 {@link ChildExecutionSpec} 实例
     */
    public static ChildExecutionSpec from(
        String tenantId,
        String executionId,
        String flowId,
        Integer flowRevision,
        ExecutionKind kind,
        String parentExecutionId,
        String originalExecutionId,
        String parentTaskRunId,
        LoopRunMeta loopRun,
        Map<String, Object> inputs,
        Map<String, Object> variables,
        List<Label> labels,
        String actorId,
        Long scheduleAtMillis,
        int executionDepth,
        int attemptNumber,
        boolean waitForCompletion
    ) {
        return from(
            tenantId,
            executionId,
            flowId,
            flowRevision,
            kind,
            parentExecutionId,
            originalExecutionId,
            parentTaskRunId,
            loopRun,
            inputs,
            variables,
            labels,
            actorId,
            scheduleAtMillis,
            executionDepth,
            attemptNumber,
            waitForCompletion,
            false
        );
    }

    /**
     * 创建原位重启已有失败子流程实例的规格（{@code Subflow.restartBehavior=RETRY_FAILED}，{@code INT-16}）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param existingChildExecutionId 待原位重启的原失败子流程实例编号；不能为 {@code null} 或空白
     * @param targetFlowId 目标子流程标识；不能为 {@code null} 或空白
     * @param targetRevision 目标子流程版本号；允许为 {@code null}
     * @param parentExecutionId 父执行实例编号；不能为 {@code null} 或空白
     * @param originalExecutionId 最初源执行编号；允许为 {@code null}
     * @param parentTaskRunId 父步骤运行记录标识；不能为 {@code null} 或空白
     * @param actorId 操作者标识；允许为 {@code null}
     * @param executionDepth 子执行深度
     * @return 标记 {@code restartExisting = true} 的子执行规格
     */
    public static ChildExecutionSpec restartSubflow(
        String tenantId,
        String existingChildExecutionId,
        String targetFlowId,
        Integer targetRevision,
        String parentExecutionId,
        String originalExecutionId,
        String parentTaskRunId,
        String actorId,
        int executionDepth
    ) {
        return from(
            tenantId,
            existingChildExecutionId,
            targetFlowId,
            targetRevision,
            ExecutionKind.SUBFLOW,
            parentExecutionId,
            originalExecutionId,
            parentTaskRunId,
            null,
            Collections.emptyMap(),
            Collections.emptyMap(),
            List.of(),
            actorId,
            null,
            executionDepth,
            1,
            true,
            true
        );
    }

    /**
     * 防御性复制允许包含 {@code null} 值的映射为不可变映射。
     *
     * @param source 待复制映射；允许为 {@code null}
     * @return 不可变映射；输入为空时返回空映射
     */
    private static Map<String, Object> copyNullableValueMap(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
