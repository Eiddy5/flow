package org.flow.core.runtime.ports;

import org.flow.core.runtime.events.CronSyncEvent;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;

/**
 * 流程运行期消息传输端口，由 {@code runtime}（生产）或内存替身（测试）提供实现。
 * 所有发布方法均为同步强确认语义，调用返回即代表消息已被底层通道持久化接收。
 */
public interface FlowTransportPort {
    /**
     * 同步发布实例级推进事件至 {@code flow_advance} 通道，按 {@code tenantId:executionId} 路由保序。
     *
     * @param event 待发送推进事件；不能为 {@code null}
     */
    void publishAdvanceSync(FlowAdvanceEvent event);

    /**
     * 同步发布触发器配置同步事件，用于异步驱动外部调度器幂等同步 {@code triggers} 表。
     *
     * @param event 待发送定时配置同步事件；不能为 {@code null}
     */
    void publishCronSync(CronSyncEvent event);

    /**
     * 同步发布叶子任务派发事件至 {@code flow_task} 通道。
     *
     * @param event 待派发任务事件；不能为 {@code null}
     */
    void publishTaskSync(FlowTaskDispatchEvent event);

    /**
     * 同步发布延后投递的叶子任务事件至 {@code flow_task} 通道（用于短退避重试或防吵闹邻居限流让渡）。
     *
     * @param event 待派发任务事件；不能为 {@code null}
     * @param deliverAtMillis 预定投递的 UTC 毫秒时间戳
     */
    void publishTaskDelayedSync(FlowTaskDispatchEvent event, long deliverAtMillis);

    /**
     * 同步广播控制事件至 {@code flow_control} 通道，送达集群内所有在线节点。
     *
     * @param event 待广播控制事件；不能为 {@code null}
     */
    void broadcastControlSync(FlowControlEvent event);
}
