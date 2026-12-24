package org.flow.core.runtime.engine;

import java.util.List;
import java.util.Objects;

import org.flow.core.runtime.events.OutboundAction;
import org.flow.core.runtime.model.ExecutionEnvelope;

/**
 * 无锁状态机单次推进或控制指令执行的纯内存计算结果。
 *
 * @param envelope 推进后的最新执行实例信封；不能为 {@code null}
 * @param outboundActions 本次状态变迁产生的待发外部动作列表；防御性复制为不可变列表
 * @param childExecutions 本次状态变迁请求派生的子执行规格列表（{@code Subflow}/{@code Loop}/新实例重试）；防御性复制为不可变列表
 * @param changed 本次推进是否实际修改了执行状态（为 {@code false} 时表示幂等忽略迟到事件或重复终止）
 * @param terminalReached 本次推进是否使执行实例首次到达终态（用于触发出队、上游触发、父回流与同步回调唤醒）
 */
public record AdvanceResult(
    ExecutionEnvelope envelope,
    List<OutboundAction> outboundActions,
    List<ChildExecutionSpec> childExecutions,
    boolean changed,
    boolean terminalReached
) {
    /**
     * 紧凑构造方法，校验最新信封非空并对动作与子执行列表做不可变复制。
     *
     * @param envelope 最新执行信封；不能为 {@code null}
     * @param outboundActions 待发外部动作列表；允许为 {@code null}
     * @param childExecutions 派生子执行规格列表；允许为 {@code null}
     * @param changed 状态是否发生变化
     * @param terminalReached 本次推进是否首次进入终态
     * @throws NullPointerException 当 {@code envelope} 为 {@code null} 时抛出
     */
    public AdvanceResult {
        Objects.requireNonNull(envelope, "envelope must not be null");
        outboundActions = outboundActions == null ? List.of() : List.copyOf(outboundActions);
        childExecutions = childExecutions == null ? List.of() : List.copyOf(childExecutions);
    }

    /**
     * 创建状态机推进结果实例。外部调用方必须通过本工厂或语义工厂构造，不得直接调用构造方法。
     *
     * @param envelope 最新执行信封；不能为 {@code null}
     * @param outboundActions 待发外部动作列表；允许为 {@code null}
     * @param childExecutions 派生子执行规格列表；允许为 {@code null}
     * @param changed 状态是否发生变化
     * @param terminalReached 本次推进是否首次进入终态
     * @return 不可变的 {@link AdvanceResult} 实例
     */
    public static AdvanceResult from(
        ExecutionEnvelope envelope,
        List<OutboundAction> outboundActions,
        List<ChildExecutionSpec> childExecutions,
        boolean changed,
        boolean terminalReached
    ) {
        return new AdvanceResult(envelope, outboundActions, childExecutions, changed, terminalReached);
    }

    /**
     * 创建无任何状态变化的幂等丢弃结果（如终态迟到事件、过期定时器或终态重复终止）。
     *
     * @param envelope 原封不动的执行信封；不能为 {@code null}
     * @return {@code changed = false}、无外部动作的 {@link AdvanceResult}
     */
    public static AdvanceResult unchanged(ExecutionEnvelope envelope) {
        return from(envelope, List.of(), List.of(), false, false);
    }
}
