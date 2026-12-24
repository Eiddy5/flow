package org.flow.core.runtime.runner;

import java.util.Objects;
import java.util.Optional;

import org.flow.core.runtime.ports.FlowNodeContext;

/**
 * 线程级 {@link FlowNodeContext} 上下文持有者，供业务 {@code RunnableTask} 在执行期间读取当前节点上下文，
 * 并通过 {@link Scope} 自动恢复或清理底层 {@link ThreadLocal} 以杜绝线程池复用泄漏。
 */
public class FlowNodeContextHolder {
    private static ThreadLocal<FlowNodeContext> CURRENT_CONTEXT = new ThreadLocal<>();

    /**
     * 禁止实例化纯静态上下文持有工具类。
     */
    private FlowNodeContextHolder() {
    }

    /**
     * 获取当前线程绑定的 {@link FlowNodeContext}。
     *
     * @return 当前线程上下文；若当前线程未处于任务执行作用域中则返回 {@link Optional#empty()}
     */
    public static Optional<FlowNodeContext> current() {
        return Optional.ofNullable(CURRENT_CONTEXT.get());
    }

    /**
     * 获取当前线程绑定的 {@link FlowNodeContext}；若未绑定则立即抛出 {@link IllegalStateException}。
     *
     * @return 当前线程绑定的非空 {@link FlowNodeContext}
     * @throws IllegalStateException 当当前线程未绑定任何 {@link FlowNodeContext} 时抛出
     */
    public static FlowNodeContext requireCurrent() {
        FlowNodeContext context = CURRENT_CONTEXT.get();
        if (context == null) {
            throw new IllegalStateException("No FlowNodeContext is bound to current thread");
        }
        return context;
    }

    /**
     * 将指定的 {@link FlowNodeContext} 绑定至当前线程，并返回可自动关闭的作用域句柄；
     * 调用方必须在 {@code try-with-resources} 或 {@code finally} 中关闭返回句柄以恢复先前状态。
     *
     * @param context 待绑定的节点运行上下文；不能为 {@code null}
     * @return 用于退出作用域时恢复或清理线程上下文的 {@link Scope} 句柄
     * @throws NullPointerException 当 {@code context} 为 {@code null} 时抛出
     */
    public static Scope bind(FlowNodeContext context) {
        Objects.requireNonNull(context, "context must not be null");
        FlowNodeContext previous = CURRENT_CONTEXT.get();
        CURRENT_CONTEXT.set(context);
        return new Scope(previous);
    }

    /**
     * 立即清空当前线程绑定的 {@link FlowNodeContext}。
     */
    public static void clear() {
        CURRENT_CONTEXT.remove();
    }

    /**
     * 节点上下文绑定作用域句柄，支持可重入安全关闭并确保外层无上下文时彻底移除 {@link ThreadLocal} 条目。
     */
    public static class Scope implements AutoCloseable {
        private FlowNodeContext previous;
        private boolean closed;

        /**
         * 记录绑定前的旧上下文并构造作用域句柄。
         *
         * @param previous 绑定前线程已持有的上下文；外层无绑定时为 {@code null}
         */
        private Scope(FlowNodeContext previous) {
            this.previous = previous;
            this.closed = false;
        }

        /**
         * 退出当前绑定作用域：恢复绑定前的旧上下文，若无旧上下文则彻底移除当前线程的 {@link ThreadLocal} 条目。
         * 重复调用本方法无副作用。
         */
        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (previous == null) {
                CURRENT_CONTEXT.remove();
            } else {
                CURRENT_CONTEXT.set(previous);
            }
        }
    }
}
