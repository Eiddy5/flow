package org.flow.core.runtime.model;

/**
 * 运行时执行实例类型，映射 {@code executions.kind} 物理列。
 */
public enum ExecutionKind {
    /** 普通顶层执行或重放实例。 */
    NORMAL,
    /** 由 {@code Subflow} 派生的子流程实例。 */
    SUBFLOW,
    /** 由 {@code Loop} 派生的循环子执行实例。 */
    LOOP;

    /**
     * 将持久化字符串解析为执行实例类型；为空或空白时默认返回 {@link #NORMAL}。
     *
     * @param value 数据库列或协议中的类型字符串；允许为 {@code null} 或空白
     * @return 对应的 {@link ExecutionKind} 枚举值
     * @throws IllegalArgumentException 当 {@code value} 非空且无法匹配任何枚举常量时抛出
     */
    public static ExecutionKind fromValue(String value) {
        if (value == null || value.isBlank()) {
            return NORMAL;
        }
        return ExecutionKind.valueOf(value.trim().toUpperCase());
    }
}
