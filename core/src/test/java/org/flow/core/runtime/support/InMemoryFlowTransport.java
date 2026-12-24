package org.flow.core.runtime.support;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.flow.core.runtime.events.CronSyncEvent;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.ports.FlowTransportPort;

/**
 * 纯内存 {@link FlowTransportPort} 测试替身，线程安全记录全部同步投递事件，
 * 支持注册事件监听器与故障注入钩子以验证状态机流转及 C2/C4/C5 崩溃恢复场景。
 */
public class InMemoryFlowTransport implements FlowTransportPort {
    private CopyOnWriteArrayList<FlowAdvanceEvent> advanceEvents;
    private CopyOnWriteArrayList<CronSyncEvent> cronSyncEvents;
    private CopyOnWriteArrayList<FlowTaskDispatchEvent> taskEvents;
    private CopyOnWriteArrayList<DelayedTaskDelivery> delayedTaskEvents;
    private CopyOnWriteArrayList<FlowControlEvent> controlEvents;
    private volatile Runnable beforePublishHook;
    private volatile Consumer<FlowAdvanceEvent> advanceListener;
    private volatile Consumer<FlowTaskDispatchEvent> taskListener;
    private volatile Consumer<FlowControlEvent> controlListener;

    /**
     * 创建空的纯内存传输替身实例。
     */
    public InMemoryFlowTransport() {
        this.advanceEvents = new CopyOnWriteArrayList<>();
        this.cronSyncEvents = new CopyOnWriteArrayList<>();
        this.taskEvents = new CopyOnWriteArrayList<>();
        this.delayedTaskEvents = new CopyOnWriteArrayList<>();
        this.controlEvents = new CopyOnWriteArrayList<>();
    }

    /**
     * 同步记录推进事件并触发已注册的推进监听器。
     *
     * @param event 待发送推进事件；不能为 {@code null}
     */
    @Override
    public void publishAdvanceSync(FlowAdvanceEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        runHookIfPresent();
        advanceEvents.add(event);
        Consumer<FlowAdvanceEvent> listener = this.advanceListener;
        if (listener != null) {
            listener.accept(event);
        }
    }

    /**
     * 同步记录触发器配置同步事件。
     *
     * @param event 待发送定时配置同步事件；不能为 {@code null}
     */
    @Override
    public void publishCronSync(CronSyncEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        runHookIfPresent();
        cronSyncEvents.add(event);
    }

    /**
     * 同步记录叶子任务派发事件并触发已注册的任务监听器。
     *
     * @param event 待派发任务事件；不能为 {@code null}
     */
    @Override
    public void publishTaskSync(FlowTaskDispatchEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        runHookIfPresent();
        taskEvents.add(event);
        Consumer<FlowTaskDispatchEvent> listener = this.taskListener;
        if (listener != null) {
            listener.accept(event);
        }
    }

    /**
     * 同步记录延后投递的叶子任务事件及其预定投递时间戳。
     *
     * @param event 待派发任务事件；不能为 {@code null}
     * @param deliverAtMillis 预定投递的 UTC 毫秒时间戳
     */
    @Override
    public void publishTaskDelayedSync(FlowTaskDispatchEvent event, long deliverAtMillis) {
        Objects.requireNonNull(event, "event must not be null");
        runHookIfPresent();
        delayedTaskEvents.add(DelayedTaskDelivery.from(event, deliverAtMillis));
    }

    /**
     * 同步记录广播控制事件并触发已注册的控制监听器。
     *
     * @param event 待广播控制事件；不能为 {@code null}
     */
    @Override
    public void broadcastControlSync(FlowControlEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        runHookIfPresent();
        controlEvents.add(event);
        Consumer<FlowControlEvent> listener = this.controlListener;
        if (listener != null) {
            listener.accept(event);
        }
    }

    /**
     * 设置每次发布前执行的故障注入或同步拦截钩子；传入 {@code null} 可清除钩子。
     *
     * @param hook 发布前执行的回调；允许为 {@code null}
     */
    public void setBeforePublishHook(Runnable hook) {
        this.beforePublishHook = hook;
    }

    /**
     * 注册推进事件监听器，用于内存闭环驱动状态机消费；传入 {@code null} 解除注册。
     *
     * @param listener 推进事件监听器；允许为 {@code null}
     */
    public void setAdvanceListener(Consumer<FlowAdvanceEvent> listener) {
        this.advanceListener = listener;
    }

    /**
     * 注册叶子任务派发监听器，用于内存闭环驱动任务执行；传入 {@code null} 解除注册。
     *
     * @param listener 任务事件监听器；允许为 {@code null}
     */
    public void setTaskListener(Consumer<FlowTaskDispatchEvent> listener) {
        this.taskListener = listener;
    }

    /**
     * 注册广播控制事件监听器；传入 {@code null} 解除注册。
     *
     * @param listener 控制事件监听器；允许为 {@code null}
     */
    public void setControlListener(Consumer<FlowControlEvent> listener) {
        this.controlListener = listener;
    }

    /**
     * 返回当前已记录的全部推进事件不可变快照。
     *
     * @return 推进事件不可变列表
     */
    public List<FlowAdvanceEvent> advanceEvents() {
        return List.copyOf(advanceEvents);
    }

    /**
     * 返回当前已记录的全部定时配置同步事件不可变快照。
     *
     * @return 定时配置同步事件不可变列表
     */
    public List<CronSyncEvent> cronSyncEvents() {
        return List.copyOf(cronSyncEvents);
    }

    /**
     * 返回当前已记录的全部立即派发任务事件不可变快照。
     *
     * @return 任务派发事件不可变列表
     */
    public List<FlowTaskDispatchEvent> taskEvents() {
        return List.copyOf(taskEvents);
    }

    /**
     * 返回当前已记录的全部延后投递任务事件不可变快照。
     *
     * @return 延后投递记录不可变列表
     */
    public List<DelayedTaskDelivery> delayedTaskEvents() {
        return List.copyOf(delayedTaskEvents);
    }

    /**
     * 返回当前已记录的全部控制广播事件不可变快照。
     *
     * @return 控制广播事件不可变列表
     */
    public List<FlowControlEvent> controlEvents() {
        return List.copyOf(controlEvents);
    }

    /**
     * 清空已记录的全部事件与故障注入钩子。
     */
    public void clear() {
        advanceEvents.clear();
        cronSyncEvents.clear();
        taskEvents.clear();
        delayedTaskEvents.clear();
        controlEvents.clear();
        beforePublishHook = null;
    }

    /**
     * 在配置了发布前钩子时执行该钩子。
     */
    private void runHookIfPresent() {
        Runnable hook = this.beforePublishHook;
        if (hook != null) {
            hook.run();
        }
    }

    /**
     * 延后投递任务记录，保存事件本体与目标投递 UTC 毫秒时间戳。
     *
     * @param event 延后投递的任务派发事件；不能为 {@code null}
     * @param deliverAtMillis 预定投递的 UTC 毫秒时间戳
     */
    public record DelayedTaskDelivery(FlowTaskDispatchEvent event, long deliverAtMillis) {
        /**
         * 紧凑构造方法，校验任务事件非空。
         *
         * @param event 任务派发事件；不能为 {@code null}
         * @param deliverAtMillis 预定投递 UTC 毫秒时间戳
         * @throws NullPointerException 当 {@code event} 为 {@code null} 时抛出
         */
        public DelayedTaskDelivery {
            Objects.requireNonNull(event, "event must not be null");
        }

        /**
         * 创建延后投递任务记录实例。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
         *
         * @param event 任务派发事件；不能为 {@code null}
         * @param deliverAtMillis 预定投递 UTC 毫秒时间戳
         * @return 不可变的 {@link DelayedTaskDelivery} 实例
         */
        public static DelayedTaskDelivery from(FlowTaskDispatchEvent event, long deliverAtMillis) {
            return new DelayedTaskDelivery(event, deliverAtMillis);
        }
    }
}
