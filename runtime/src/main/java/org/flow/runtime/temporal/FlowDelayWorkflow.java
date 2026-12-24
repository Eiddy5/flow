package org.flow.runtime.temporal;

import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/**
 * 通用耐用延迟与定时唤醒 Temporal 工作流接口，承载 {@code Sleep}、{@code Pause} 超时、
 * 长退避重试、延迟子流程、Cron 调度动作以及指定日期触发的持久化等待与到期唤醒。
 */
@WorkflowInterface
public interface FlowDelayWorkflow {
    /** 固定工作流类型名称，确保类型化与非类型化客户端/Schedule 动作完全对齐。 */
    String WORKFLOW_TYPE = "FlowDelayWorkflow";

    /**
     * 等待至 {@link FlowDelayPayload#fireAtMillis()} 到期（剩余时长大于 0 时调用 {@code Workflow.sleep}），
     * 唤醒后通过 {@link FlowWakeupActivity} 同步向 {@code flow_advance} 通道发回推进事件。
     *
     * @param payload 不可变的延迟或触发唤醒载荷；不能为 {@code null}
     */
    @WorkflowMethod(name = WORKFLOW_TYPE)
    void awaitAndWakeup(FlowDelayPayload payload);
}
