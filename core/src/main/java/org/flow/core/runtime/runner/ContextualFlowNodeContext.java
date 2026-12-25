package org.flow.core.runtime.runner;

import java.util.Optional;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.core.models.property.Property;
import org.flow.core.runtime.ports.FlowNodeContext;

import jakarta.inject.Singleton;

/**
 * 线程上下文委托代理 Bean，允许业务 {@code @Plugin} 节点通过 Micronaut {@code @Inject FlowNodeContext}
 * 透明访问当前执行线程绑定的 {@link FlowNodeContext} 实例。
 */
@Singleton
public class ContextualFlowNodeContext implements FlowNodeContext {
    /**
     * 构造线程上下文委托代理 Bean。
     */
    public ContextualFlowNodeContext() {
    }

    /**
     * 委托当前线程上下文返回所属企业标识。
     *
     * @return 非空企业标识
     * @throws IllegalStateException 当当前线程未绑定 {@link FlowNodeContext} 时抛出
     */
    @Override
    public String tenantId() {
        return FlowNodeContextHolder.requireCurrent().tenantId();
    }

    /**
     * 委托当前线程上下文返回操作者标识。
     *
     * @return 操作者标识；系统触发时可能为 {@code null}
     * @throws IllegalStateException 当当前线程未绑定 {@link FlowNodeContext} 时抛出
     */
    @Override
    public String actorId() {
        return FlowNodeContextHolder.requireCurrent().actorId();
    }

    /**
     * 委托当前线程上下文返回执行实例编号。
     *
     * @return 非空执行实例编号
     * @throws IllegalStateException 当当前线程未绑定 {@link FlowNodeContext} 时抛出
     */
    @Override
    public String executionId() {
        return FlowNodeContextHolder.requireCurrent().executionId();
    }

    /**
     * 委托当前线程上下文返回步骤运行记录标识。
     *
     * @return 非空步骤运行记录标识
     * @throws IllegalStateException 当当前线程未绑定 {@link FlowNodeContext} 时抛出
     */
    @Override
    public String taskRunId() {
        return FlowNodeContextHolder.requireCurrent().taskRunId();
    }

    /**
     * 委托当前线程上下文返回当前尝试序号。
     *
     * @return 大于等于 1 的尝试序号
     * @throws IllegalStateException 当当前线程未绑定 {@link FlowNodeContext} 时抛出
     */
    @Override
    public int attempt() {
        return FlowNodeContextHolder.requireCurrent().attempt();
    }

    /**
     * 委托当前线程上下文生成业务动作尝试级幂等键。
     *
     * @param action 业务动作标识；不能为 {@code null} 或空白
     * @return 尝试级幂等键字符串
     * @throws IllegalStateException 当当前线程未绑定 {@link FlowNodeContext} 时抛出
     */
    @Override
    public String idempotencyKey(String action) {
        return FlowNodeContextHolder.requireCurrent().idempotencyKey(action);
    }

    /**
     * 委托当前线程上下文生成跨重试稳定的步骤级幂等键。
     *
     * @param action 业务动作标识；不能为 {@code null} 或空白
     * @return 步骤级稳定幂等键字符串
     * @throws IllegalStateException 当当前线程未绑定 {@link FlowNodeContext} 时抛出
     */
    @Override
    public String taskRunIdempotencyKey(String action) {
        return FlowNodeContextHolder.requireCurrent().taskRunIdempotencyKey(action);
    }

    /**
     * 委托当前线程上下文按当前作用域渲染属性对象。
     *
     * @param property 待渲染的属性对象；允许为 {@code null}
     * @param <T> 期望返回类型
     * @return 渲染结果；输入为 {@code null} 时返回 {@code null}
     * @throws IllegalVariableEvaluationException 当表达式求值或转换失败时抛出
     * @throws IllegalStateException 当当前线程未绑定 {@link FlowNodeContext} 时抛出
     */
    @Override
    public <T> T render(Property<T> property) throws IllegalVariableEvaluationException {
        return FlowNodeContextHolder.requireCurrent().render(property);
    }

    /**
     * 委托当前线程上下文按指定目标类型渲染属性对象。
     *
     * @param property 待渲染的属性对象；允许为 {@code null}
     * @param targetType 目标类型；不能为 {@code null}
     * @param <T> 期望返回类型
     * @return 渲染并转换后的结果；输入为 {@code null} 时返回 {@code null}
     * @throws IllegalVariableEvaluationException 当表达式求值或转换失败时抛出
     * @throws IllegalStateException 当当前线程未绑定 {@link FlowNodeContext} 时抛出
     */
    @Override
    public <T> T render(Property<T> property, Class<T> targetType) throws IllegalVariableEvaluationException {
        return FlowNodeContextHolder.requireCurrent().render(property, targetType);
    }

    /**
     * 委托当前线程上下文返回按需解析的宿主会话对象。
     *
     * @return 宿主会话对象；未配置或无法还原时返回 {@link Optional#empty()}
     * @throws IllegalStateException 当当前线程未绑定 {@link FlowNodeContext} 时抛出
     */
    @Override
    public Optional<Object> hostSession() {
        return FlowNodeContextHolder.requireCurrent().hostSession();
    }
}
