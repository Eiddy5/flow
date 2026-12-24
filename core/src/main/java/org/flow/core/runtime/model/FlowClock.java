package org.flow.core.runtime.model;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 可控 UTC 毫秒时钟，用于统一提供运行时当前时间戳并支持单测注入固定或可推进时钟。
 */
@Singleton
public class FlowClock {
    private LongSupplier timeSource;

    /**
     * 使用系统 UTC 毫秒时钟构造默认时钟实例。
     */
    @Inject
    public FlowClock() {
        this(System::currentTimeMillis);
    }

    /**
     * 使用自定义毫秒时间源构造时钟实例。
     *
     * @param timeSource 返回 UTC 毫秒时间戳的提供者；不能为 {@code null}
     * @throws NullPointerException 当 {@code timeSource} 为 {@code null} 时抛出
     */
    protected FlowClock(LongSupplier timeSource) {
        this.timeSource = Objects.requireNonNull(timeSource, "timeSource must not be null");
    }

    /**
     * 创建基于系统 UTC 毫秒时间的时钟实例。
     *
     * @return 使用 {@link System#currentTimeMillis()} 的时钟实例
     */
    public static FlowClock system() {
        return new FlowClock(System::currentTimeMillis);
    }

    /**
     * 创建始终返回固定 UTC 毫秒时间戳的时钟实例，用于确定性测试。
     *
     * @param fixedEpochMillis 固定的 UTC 毫秒时间戳
     * @return 始终返回 {@code fixedEpochMillis} 的时钟实例
     */
    public static FlowClock fixed(long fixedEpochMillis) {
        return new FlowClock(() -> fixedEpochMillis);
    }

    /**
     * 使用自定义毫秒时间提供者创建时钟实例。
     *
     * @param timeSource 返回 UTC 毫秒时间戳的提供者；不能为 {@code null}
     * @return 绑定指定时间源的时钟实例
     * @throws NullPointerException 当 {@code timeSource} 为 {@code null} 时抛出
     */
    public static FlowClock of(LongSupplier timeSource) {
        return new FlowClock(timeSource);
    }

    /**
     * 创建支持手动推进的可变时钟实例，用于测试定时、超时与过期窗口逻辑。
     *
     * @param initialEpochMillis 初始 UTC 毫秒时间戳
     * @return 可手动推进或重置时间的可变时钟实例
     */
    public static MutableFlowClock mutable(long initialEpochMillis) {
        return new MutableFlowClock(initialEpochMillis);
    }

    /**
     * 返回当前 UTC 毫秒时间戳。
     *
     * @return UTC Unix 毫秒时间戳
     */
    public long nowMillis() {
        return timeSource.getAsLong();
    }

    /**
     * 支持显式设置和推进时间的可变时钟，供单测和集成测试控制时间推进。
     */
    public static class MutableFlowClock extends FlowClock {
        private AtomicLong currentMillis;

        /**
         * 使用指定初始 UTC 毫秒时间创建可变时钟。
         *
         * @param initialEpochMillis 初始 UTC 毫秒时间戳
         */
        private MutableFlowClock(long initialEpochMillis) {
            this(new AtomicLong(initialEpochMillis));
        }

        /**
         * 使用内部原子时间戳容器构造可变时钟。
         *
         * @param holder 存储当前毫秒时间戳的原子容器；不能为 {@code null}
         */
        private MutableFlowClock(AtomicLong holder) {
            super(holder::get);
            this.currentMillis = holder;
        }

        /**
         * 将当前时钟设置为指定的 UTC 毫秒时间戳。
         *
         * @param epochMillis 目标 UTC 毫秒时间戳
         * @return 设置后的当前 UTC 毫秒时间戳
         */
        public long setMillis(long epochMillis) {
            currentMillis.set(epochMillis);
            return epochMillis;
        }

        /**
         * 将当前时钟向前推进指定毫秒数。
         *
         * @param deltaMillis 需要增加的毫秒数；可以为负数以回退时钟
         * @return 推进后的 UTC 毫秒时间戳
         */
        public long advanceMillis(long deltaMillis) {
            return currentMillis.addAndGet(deltaMillis);
        }
    }
}
