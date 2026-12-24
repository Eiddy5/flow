package org.flow.core.runtime.engine;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.flow.core.models.Label;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.ExecutionTrigger;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.LoopRunMeta;

/**
 * 统一执行实例启动请求，供手动启动、指定步骤重放、子流程派生、循环子执行、定时触发、
 * 上游完成触发与外部回调触发共用一条输入解析、启动前检查与流程级并发限流链路。
 *
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param flowId 目标流程标识；不能为 {@code null} 或空白
 * @param flowRevision 显式指定的流程版本号；为 {@code null} 时自动选取最新非草稿正式版本
 * @param executionId 预指定的执行实例编号；为 {@code null} 时由协调器通过 {@code StringUtil.newId()} 生成
 * @param idempotentExecutionId 为 {@code true} 表示幂等触发 ID（同企业重复时返回 {@code duplicatedIgnored=true}）；
 *                              为 {@code false} 表示自定义编号（同企业重复时同步抛 {@code FlowConflictException}）
 * @param kind 执行实例类型（{@code NORMAL}/{@code SUBFLOW}/{@code LOOP}）；为 {@code null} 时归一化为 {@code NORMAL}
 * @param parentExecutionId 直接父执行或重放来源执行编号；顶层实例为 {@code null}
 * @param originalExecutionId 最初源执行编号；顶层实例为 {@code null}（入库时自动对齐自身 {@code executionId}）
 * @param parentTaskRunId 派生来源的父步骤运行记录标识；顶层实例为 {@code null}
 * @param loopRun 循环子执行祖先栈元数据；非循环子执行为 {@code null}
 * @param inputs 启动传入的原始输入参数映射；防御性复制为不可变映射
 * @param initialVariables 额外注入的初始变量映射（合并到流程默认变量之上）；防御性复制为不可变映射
 * @param labels 调用方附加的标签列表；防御性复制为不可变列表
 * @param trigger 触发来源元数据（定时/上游/外部回调）；手动启动时为 {@code null}
 * @param actorId 启动操作者标识；后台自动触发时为 {@code null}
 * @param awaitingCaller 是否存在同步等待终态的回调方（为 {@code true} 时终态广播 {@code EXECUTION_TERMINATED}）
 * @param scheduleAtMillis 延迟启动目标 UTC 毫秒时间戳；立即启动时为 {@code null}
 * @param executionDepth 嵌套深度（根执行为 0，子流程每跳加 1）；不能小于 0
 * @param attemptNumber 流程级尝试序号（默认 1，{@code CREATE_NEW_EXECUTION} 重试时递增）；必须大于等于 1
 * @param concurrencyOverride 可选显式覆盖的流程并发限流策略；为 {@code null} 时从流程定义解析
 * @param preloadedFlow 可选预加载流程定义；非空时跳过仓储回查（用于纯内存校验或重放已加载目标版本）
 * @param prebuiltExecution 可选预构建执行对象（用于重放场景保留未受影响步骤快照）；常规启动时为 {@code null}
 */
public record StartRequest(
    String tenantId,
    String flowId,
    Integer flowRevision,
    String executionId,
    boolean idempotentExecutionId,
    ExecutionKind kind,
    String parentExecutionId,
    String originalExecutionId,
    String parentTaskRunId,
    LoopRunMeta loopRun,
    Map<String, Object> inputs,
    Map<String, Object> initialVariables,
    List<Label> labels,
    ExecutionTrigger trigger,
    String actorId,
    boolean awaitingCaller,
    Long scheduleAtMillis,
    int executionDepth,
    int attemptNumber,
    ConcurrencyPolicy concurrencyOverride,
    FlowWithSource preloadedFlow,
    Execution prebuiltExecution
) {
    /**
     * 紧凑构造方法，校验必填企业与流程标识、深度与尝试序号并对集合与映射做防御性不可变复制。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param flowRevision 指定版本号；允许为 {@code null}，非空时必须大于等于 1
     * @param executionId 指定实例编号；允许为 {@code null}
     * @param idempotentExecutionId 是否为幂等触发编号
     * @param kind 执行类型；为 {@code null} 时归一化为 {@link ExecutionKind#NORMAL}
     * @param parentExecutionId 直接父执行编号；允许为 {@code null}
     * @param originalExecutionId 最初源执行编号；允许为 {@code null}
     * @param parentTaskRunId 父步骤运行记录标识；允许为 {@code null}
     * @param loopRun 循环祖先栈元数据；允许为 {@code null}
     * @param inputs 输入映射；允许为 {@code null}
     * @param initialVariables 初始变量映射；允许为 {@code null}
     * @param labels 标签列表；允许为 {@code null}
     * @param trigger 触发来源元数据；允许为 {@code null}
     * @param actorId 操作者标识；允许为 {@code null}
     * @param awaitingCaller 同步回调等待标记
     * @param scheduleAtMillis 延迟启动时间 UTC 毫秒值；允许为 {@code null}
     * @param executionDepth 嵌套深度；必须大于等于 0
     * @param attemptNumber 尝试序号；必须大于等于 1
     * @param concurrencyOverride 并发限流策略覆盖；允许为 {@code null}
     * @param preloadedFlow 预加载流程定义；允许为 {@code null}
     * @param prebuiltExecution 预构建执行快照；允许为 {@code null}
     * @throws IllegalArgumentException 当必填标识为空白、版本号非法、深度小于 0 或尝试序号小于 1 时抛出
     */
    public StartRequest {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (flowId == null || flowId.isBlank()) {
            throw new IllegalArgumentException("flowId must not be blank");
        }
        if (flowRevision != null && flowRevision < 1) {
            throw new IllegalArgumentException("flowRevision must be >= 1");
        }
        if (executionId != null && executionId.isBlank()) {
            throw new IllegalArgumentException("executionId must not be blank when provided");
        }
        if (executionDepth < 0) {
            throw new IllegalArgumentException("executionDepth must be >= 0");
        }
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("attemptNumber must be >= 1");
        }
        kind = kind == null ? ExecutionKind.NORMAL : kind;
        inputs = copyNullableValueMap(inputs);
        initialVariables = copyNullableValueMap(initialVariables);
        labels = labels == null ? List.of() : List.copyOf(labels);
    }

    /**
     * 创建完整的启动请求。外部调用方必须通过本工厂或语义工厂构造，不得直接调用构造方法。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param flowRevision 指定版本号；允许为 {@code null}
     * @param executionId 指定实例编号；允许为 {@code null}
     * @param idempotentExecutionId 是否为幂等触发编号
     * @param kind 执行类型；允许为 {@code null}
     * @param parentExecutionId 直接父执行编号；允许为 {@code null}
     * @param originalExecutionId 最初源执行编号；允许为 {@code null}
     * @param parentTaskRunId 父步骤运行记录标识；允许为 {@code null}
     * @param loopRun 循环祖先栈元数据；允许为 {@code null}
     * @param inputs 输入映射；允许为 {@code null}
     * @param initialVariables 初始变量映射；允许为 {@code null}
     * @param labels 标签列表；允许为 {@code null}
     * @param trigger 触发来源；允许为 {@code null}
     * @param actorId 操作者标识；允许为 {@code null}
     * @param awaitingCaller 同步回调等待标记
     * @param scheduleAtMillis 延迟启动时间 UTC 毫秒值；允许为 {@code null}
     * @param executionDepth 嵌套深度；必须大于等于 0
     * @param attemptNumber 尝试序号；必须大于等于 1
     * @param concurrencyOverride 并发限流策略覆盖；允许为 {@code null}
     * @param preloadedFlow 预加载流程定义；允许为 {@code null}
     * @param prebuiltExecution 预构建执行快照；允许为 {@code null}
     * @return 不可变的 {@link StartRequest} 实例
     */
    public static StartRequest from(
        String tenantId,
        String flowId,
        Integer flowRevision,
        String executionId,
        boolean idempotentExecutionId,
        ExecutionKind kind,
        String parentExecutionId,
        String originalExecutionId,
        String parentTaskRunId,
        LoopRunMeta loopRun,
        Map<String, Object> inputs,
        Map<String, Object> initialVariables,
        List<Label> labels,
        ExecutionTrigger trigger,
        String actorId,
        boolean awaitingCaller,
        Long scheduleAtMillis,
        int executionDepth,
        int attemptNumber,
        ConcurrencyPolicy concurrencyOverride,
        FlowWithSource preloadedFlow,
        Execution prebuiltExecution
    ) {
        return new StartRequest(
            tenantId,
            flowId,
            flowRevision,
            executionId,
            idempotentExecutionId,
            kind,
            parentExecutionId,
            originalExecutionId,
            parentTaskRunId,
            loopRun,
            inputs,
            initialVariables,
            labels,
            trigger,
            actorId,
            awaitingCaller,
            scheduleAtMillis,
            executionDepth,
            attemptNumber,
            concurrencyOverride,
            preloadedFlow,
            prebuiltExecution
        );
    }

    /**
     * 创建手动启动执行实例的常规请求。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param flowRevision 指定版本号；为 {@code null} 时使用最新正式版
     * @param customExecutionId 自定义实例编号；为 {@code null} 时自动生成
     * @param inputs 启动输入键值映射；允许为 {@code null}
     * @param labels 标签列表；允许为 {@code null}
     * @param actorId 启动操作者标识；允许为 {@code null}
     * @return 常规手动启动 {@link StartRequest}
     */
    public static StartRequest manual(
        String tenantId,
        String flowId,
        Integer flowRevision,
        String customExecutionId,
        Map<String, Object> inputs,
        List<Label> labels,
        String actorId
    ) {
        return from(
            tenantId,
            flowId,
            flowRevision,
            customExecutionId,
            false,
            ExecutionKind.NORMAL,
            null,
            null,
            null,
            null,
            inputs,
            null,
            labels,
            null,
            actorId,
            false,
            null,
            0,
            1,
            null,
            null,
            null
        );
    }

    /**
     * 从状态机产出的 {@link ChildExecutionSpec} 构造子执行启动请求。
     *
     * @param spec 子执行派生规格；不能为 {@code null}
     * @return 对应的子执行 {@link StartRequest}
     * @throws NullPointerException 当 {@code spec} 为 {@code null} 时抛出
     */
    public static StartRequest fromChildSpec(ChildExecutionSpec spec) {
        Objects.requireNonNull(spec, "spec must not be null");
        return from(
            spec.tenantId(),
            spec.flowId(),
            spec.flowRevision(),
            spec.executionId(),
            true,
            spec.kind(),
            spec.parentExecutionId(),
            spec.originalExecutionId(),
            spec.parentTaskRunId(),
            spec.loopRun(),
            spec.inputs(),
            spec.variables(),
            spec.labels(),
            null,
            spec.actorId(),
            false,
            spec.scheduleAtMillis(),
            spec.executionDepth(),
            spec.attemptNumber(),
            null,
            null,
            null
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
