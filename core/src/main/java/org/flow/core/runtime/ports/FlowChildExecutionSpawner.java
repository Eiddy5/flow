package org.flow.core.runtime.ports;

/**
 * 子执行实例派生端口，用于将 {@code Subflow}、{@code Loop} 及 {@code CREATE_NEW_EXECUTION} 重试子实例的创建
 * 纳入 {@code executions.pending_actions} 持久化与 C2/C4 崩溃恢复闭环。
 * 实现类（通常由引擎启动协调器承担）必须保证基于载荷内确定性/预设实例编号的幂等性，
 * 重复调用时不得创建重复子执行实例。
 */
public interface FlowChildExecutionSpawner {
    /**
     * 按持久化于 {@code OutboundAction.payloadJson} 的 JSON 载荷幂等派生子执行实例。
     *
     * @param payloadJson 序列化后的子执行启动请求 JSON 字符串；不能为 {@code null} 或空白
     * @throws IllegalArgumentException 当载荷为空白或反序列化格式非法时抛出
     */
    void spawnFromPayload(String payloadJson);
}
