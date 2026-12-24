package org.flow.core.runtime.ports;

import java.util.Optional;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.core.models.property.Property;

/**
 * 业务节点运行上下文接口，向宿主自定义节点提供租户身份、尝试级幂等键、防缓存串值渲染与宿主会话访问能力。
 */
public interface FlowNodeContext {
    /**
     * 返回当前执行所属的企业标识。
     *
     * @return 非空企业标识
     */
    String tenantId();

    /**
     * 返回当前执行或恢复的操作者标识。
     *
     * @return 操作者标识；定时或系统触发时可能为 {@code null}
     */
    String actorId();

    /**
     * 返回当前执行实例编号。
     *
     * @return 非空执行实例编号
     */
    String executionId();

    /**
     * 返回当前步骤运行记录标识。
     *
     * @return 非空步骤运行记录标识
     */
    String taskRunId();

    /**
     * 返回当前步骤执行的尝试序号（从 1 开始）。
     *
     * @return 大于等于 1 的尝试序号
     */
    int attempt();

    /**
     * 生成与当前执行、步骤运行记录及业务动作绑定的稳定幂等键，用于下游外部写操作防重。
     *
     * @param action 业务动作标识；不能为 {@code null} 或空白
     * @return 稳定的幂等键字符串
     */
    String idempotencyKey(String action);

    /**
     * 在当前上下文变量作用域内渲染 {@link Property}，自动跳过属性实例内缓存以避免并发或循环串值。
     *
     * @param property 待渲染的属性对象；允许为 {@code null}（返回 {@code null}）
     * @param <T> 属性期望结果类型
     * @return 渲染并转换后的值；输入为 {@code null} 时返回 {@code null}
     * @throws IllegalVariableEvaluationException 当表达式求值或类型转换失败时抛出
     */
    <T> T render(Property<T> property) throws IllegalVariableEvaluationException;

    /**
     * 在当前上下文变量作用域内将 {@link Property} 渲染并显式转换为目标类型，自动跳过属性实例内缓存。
     *
     * @param property 待渲染的属性对象；允许为 {@code null}（返回 {@code null}）
     * @param targetType 目标转换类型；不能为 {@code null}
     * @param <T> 属性期望结果类型
     * @return 渲染并转换后的值；输入为 {@code null} 时返回 {@code null}
     * @throws IllegalVariableEvaluationException 当表达式求值或类型转换失败时抛出
     */
    <T> T render(Property<T> property, Class<T> targetType) throws IllegalVariableEvaluationException;

    /**
     * 返回由宿主 {@link FlowSessionResolver} 解析得到的会话对象。
     *
     * @return 宿主会话对象；未配置解析器或无法解析时返回 {@link Optional#empty()}
     */
    Optional<Object> hostSession();
}
