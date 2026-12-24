package org.flow.core.runtime.model;

import java.util.Objects;

import org.flow.core.models.flows.State;

/**
 * 执行实例窄列列表投影，服务于按流程分页查询列表并避免读取大体积 {@code outputs} 与 {@code value} JSONB 列。
 *
 * @param tenantId 企业标识；不能为 {@code null} 或空白
 * @param id 执行实例编号；不能为 {@code null} 或空白
 * @param flowId 所属流程标识；不能为 {@code null} 或空白
 * @param flowRevision 所属流程版本号
 * @param kind 执行实例类型；不能为 {@code null}
 * @param stateCurrent 当前状态；不能为 {@code null}
 * @param parentExecutionId 直接父或重放来源执行编号；无父实例时为 {@code null}
 * @param originalExecutionId 最初源执行编号；无血缘来源时可为 {@code null}
 * @param parentTaskRunId 父步骤运行记录标识；无父步骤时为 {@code null}
 * @param queuedSeq 排队序号；非排队态为 {@code null}
 * @param awaitingCaller 是否存在同步回调等待方
 * @param startDate 开始时间 UTC 毫秒值
 * @param endDate 结束时间 UTC 毫秒值；未终结时为 {@code null}
 * @param updatedAt 最近更新 UTC 毫秒值
 * @param deleted 软删除标记
 */
public record ExecutionSummary(
    String tenantId,
    String id,
    String flowId,
    int flowRevision,
    ExecutionKind kind,
    State.Type stateCurrent,
    String parentExecutionId,
    String originalExecutionId,
    String parentTaskRunId,
    Long queuedSeq,
    boolean awaitingCaller,
    long startDate,
    Long endDate,
    long updatedAt,
    boolean deleted
) {
    /**
     * 紧凑构造方法，校验必填标识与状态枚举非空。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param id 执行实例编号；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param flowRevision 流程版本号
     * @param kind 执行类型；不能为 {@code null}
     * @param stateCurrent 当前状态；不能为 {@code null}
     * @param parentExecutionId 直接父执行编号；允许为 {@code null}
     * @param originalExecutionId 最初源执行编号；允许为 {@code null}
     * @param parentTaskRunId 父步骤运行记录标识；允许为 {@code null}
     * @param queuedSeq 排队序号；允许为 {@code null}
     * @param awaitingCaller 同步回调等待标记
     * @param startDate 开始时间 UTC 毫秒值
     * @param endDate 结束时间 UTC 毫秒值；允许为 {@code null}
     * @param updatedAt 更新时间 UTC 毫秒值
     * @param deleted 软删除标记
     * @throws IllegalArgumentException 当必填标识为空白时抛出
     * @throws NullPointerException 当 {@code kind} 或 {@code stateCurrent} 为 {@code null} 时抛出
     */
    public ExecutionSummary {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("id must not be blank");
        }
        if (flowId == null || flowId.isBlank()) {
            throw new IllegalArgumentException("flowId must not be blank");
        }
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(stateCurrent, "stateCurrent must not be null");
    }

    /**
     * 创建执行实例窄列投影对象。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param id 执行实例编号；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param flowRevision 流程版本号
     * @param kind 执行类型；不能为 {@code null}
     * @param stateCurrent 当前状态；不能为 {@code null}
     * @param parentExecutionId 直接父执行编号；允许为 {@code null}
     * @param originalExecutionId 最初源执行编号；允许为 {@code null}
     * @param parentTaskRunId 父步骤运行记录标识；允许为 {@code null}
     * @param queuedSeq 排队序号；允许为 {@code null}
     * @param awaitingCaller 同步回调等待标记
     * @param startDate 开始时间 UTC 毫秒值
     * @param endDate 结束时间 UTC 毫秒值；允许为 {@code null}
     * @param updatedAt 更新时间 UTC 毫秒值
     * @param deleted 软删除标记
     * @return 不可变的 {@link ExecutionSummary} 实例
     */
    public static ExecutionSummary from(
        String tenantId,
        String id,
        String flowId,
        int flowRevision,
        ExecutionKind kind,
        State.Type stateCurrent,
        String parentExecutionId,
        String originalExecutionId,
        String parentTaskRunId,
        Long queuedSeq,
        boolean awaitingCaller,
        long startDate,
        Long endDate,
        long updatedAt,
        boolean deleted
    ) {
        return new ExecutionSummary(
            tenantId,
            id,
            flowId,
            flowRevision,
            kind,
            stateCurrent,
            parentExecutionId,
            originalExecutionId,
            parentTaskRunId,
            queuedSeq,
            awaitingCaller,
            startDate,
            endDate,
            updatedAt,
            deleted
        );
    }
}
