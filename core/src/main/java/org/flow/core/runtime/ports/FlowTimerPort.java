package org.flow.core.runtime.ports;

import java.util.List;
import java.util.Map;

import org.flow.core.runtime.events.DelayRequest;
import org.flow.core.runtime.model.TriggerRecord;

/**
 * 流程运行期耐用计时与定时调度端口，由 {@code runtime}（Temporal）或内存替身提供实现。
 */
public interface FlowTimerPort {
    /**
     * 同步登记单次耐用延迟唤醒请求；相同 {@code workflowId} 应按幂等语义处理。
     *
     * @param request 延迟调度请求；不能为 {@code null}
     */
    void scheduleDelaySync(DelayRequest request);

    /**
     * 同步取消已登记的耐用延迟唤醒任务；目标不存在或已结束时应幂等忽略。
     *
     * @param workflowId 待取消的 Temporal 工作流标识；不能为 {@code null} 或空白
     */
    void cancelDelaySync(String workflowId);

    /**
     * 按配置记录同步 Cron 定时调度（创建、更新、暂停或删除）。
     *
     * @param record 触发器配置记录（{@code CONFIG} 类型）；不能为 {@code null}
     */
    void syncCronSchedule(TriggerRecord record);

    /**
     * 按期望时间点列表全量对齐指定日期触发器：新增缺失的未来时间点，并基于持久化历史时间点列表
     * 跨 Pod 无状态取消失效时间点，同时将触发器配置的静态输入透传至延迟唤醒载荷。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param triggerId 触发器标识；不能为 {@code null} 或空白
     * @param epochMillisList 期望保留的未来触发 UTC 毫秒时间戳列表；空列表表示取消全部待触发时间点，不能为 {@code null}
     * @param previousEpochMillisList 上一已发布版本或持久化快照中的历史触发 UTC 毫秒时间戳列表；用于无状态 diff 取消，允许为 {@code null} 或空
     * @param inputs 指定日期触发器附带的流程输入参数映射；允许为 {@code null} 或空
     */
    void syncDateTriggers(
        String tenantId,
        String flowId,
        String triggerId,
        List<Long> epochMillisList,
        List<Long> previousEpochMillisList,
        Map<String, Object> inputs
    );
}
