package org.flow.runtime.temporal;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;

/**
 * Temporal 延迟与定时到期唤醒活动接口：负责将到期事件同步投递至 {@code flow_advance} 传输端口。
 */
@ActivityInterface
public interface FlowWakeupActivity {
    /**
     * 根据唤醒载荷用途构造 {@code DELAY_FIRED} 或 {@code CRON_TRIGGER} 推进事件，
     * 并同步发布至 {@code flow_advance} 通道。
     *
     * @param payload 延迟或触发器唤醒载荷；不能为 {@code null}
     * @param firedAtMillis 由工作流确定性记录的触发 UTC 毫秒时间戳（保证活动重试期间确定性实例编号幂等）
     */
    @ActivityMethod
    void dispatchWakeup(FlowDelayPayload payload, long firedAtMillis);
}
