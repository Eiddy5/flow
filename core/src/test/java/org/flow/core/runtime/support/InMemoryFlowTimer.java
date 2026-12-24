package org.flow.core.runtime.support;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.flow.core.runtime.events.DelayRequest;
import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.runtime.ports.FlowTimerPort;

/**
 * 纯内存 {@link FlowTimerPort} 测试替身，支持登记/取消延迟、同步 Cron 与日期触发（含历史 diff 取消与输入透传），
 * 并允许测试按虚拟 UTC 毫秒时间精准触发到期延迟任务。
 */
public class InMemoryFlowTimer implements FlowTimerPort {
    private ConcurrentHashMap<String, DelayRequest> activeDelays;
    private CopyOnWriteArrayList<String> cancelledWorkflowIds;
    private ConcurrentHashMap<String, TriggerRecord> syncedCronSchedules;
    private ConcurrentHashMap<String, List<Long>> syncedDateTriggers;
    private ConcurrentHashMap<String, Map<String, Object>> syncedDateTriggerInputs;
    private volatile Runnable beforeScheduleHook;

    /**
     * 创建空的纯内存计时器替身实例。
     */
    public InMemoryFlowTimer() {
        this.activeDelays = new ConcurrentHashMap<>();
        this.cancelledWorkflowIds = new CopyOnWriteArrayList<>();
        this.syncedCronSchedules = new ConcurrentHashMap<>();
        this.syncedDateTriggers = new ConcurrentHashMap<>();
        this.syncedDateTriggerInputs = new ConcurrentHashMap<>();
    }

    /**
     * 幂等登记单次延迟调度请求（同 {@code workflowId} 首次登记生效）。
     *
     * @param request 延迟调度请求；不能为 {@code null}
     */
    @Override
    public void scheduleDelaySync(DelayRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        Runnable hook = this.beforeScheduleHook;
        if (hook != null) {
            hook.run();
        }
        activeDelays.putIfAbsent(request.workflowId(), request);
    }

    /**
     * 幂等取消指定 {@code workflowId} 对应的延迟任务并记录取消轨迹。
     *
     * @param workflowId 待取消的工作流标识；不能为 {@code null} 或空白
     */
    @Override
    public void cancelDelaySync(String workflowId) {
        if (workflowId == null || workflowId.isBlank()) {
            throw new IllegalArgumentException("workflowId must not be blank");
        }
        activeDelays.remove(workflowId);
        cancelledWorkflowIds.add(workflowId);
    }

    /**
     * 记录或覆盖 Cron 触发器配置同步状态。
     *
     * @param record 触发器配置记录；不能为 {@code null}
     */
    @Override
    public void syncCronSchedule(TriggerRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        syncedCronSchedules.put(record.primaryKey(), record);
    }

    /**
     * 按期望时间点列表与持久化历史时间点列表对齐指定日期触发器：记录失效时间点的取消轨迹并保存透传输入。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param triggerId 触发器标识；不能为 {@code null} 或空白
     * @param epochMillisList 未来触发 UTC 毫秒时间戳列表；不能为 {@code null}
     * @param previousEpochMillisList 历史触发 UTC 毫秒时间戳列表；允许为 {@code null}
     * @param inputs 触发器输入参数映射；允许为 {@code null}
     */
    @Override
    public void syncDateTriggers(
        String tenantId,
        String flowId,
        String triggerId,
        List<Long> epochMillisList,
        List<Long> previousEpochMillisList,
        Map<String, Object> inputs
    ) {
        Objects.requireNonNull(epochMillisList, "epochMillisList must not be null");
        String compositeKey = tenantId + ":" + flowId + ":" + triggerId;
        Set<Long> desired = new LinkedHashSet<>(epochMillisList);
        Set<Long> previous = new LinkedHashSet<>();
        List<Long> cached = syncedDateTriggers.get(compositeKey);
        if (cached != null) {
            previous.addAll(cached);
        }
        if (previousEpochMillisList != null) {
            previous.addAll(previousEpochMillisList);
        }
        for (Long oldDate : previous) {
            if (!desired.contains(oldDate)) {
                cancelledWorkflowIds.add("flow-date:" + tenantId + ":" + flowId + ":" + triggerId + ":" + oldDate);
            }
        }
        if (epochMillisList.isEmpty()) {
            syncedDateTriggers.remove(compositeKey);
            syncedDateTriggerInputs.remove(compositeKey);
        } else {
            syncedDateTriggers.put(compositeKey, List.copyOf(epochMillisList));
            if (inputs == null || inputs.isEmpty()) {
                syncedDateTriggerInputs.put(compositeKey, Collections.emptyMap());
            } else {
                syncedDateTriggerInputs.put(compositeKey, Collections.unmodifiableMap(new LinkedHashMap<>(inputs)));
            }
        }
    }

    /**
     * 推进内存计时器至指定 UTC 毫秒时间，弹出所有 {@code fireAtMillis <= epochMillis} 的到期延迟请求。
     *
     * @param epochMillis 目标 UTC 毫秒时间戳
     * @return 按 {@code fireAtMillis ASC} 排序的已到期延迟请求列表
     */
    public List<DelayRequest> pollDueDelays(long epochMillis) {
        List<DelayRequest> due = new ArrayList<>();
        for (Map.Entry<String, DelayRequest> entry : activeDelays.entrySet()) {
            DelayRequest request = entry.getValue();
            if (request.fireAtMillis() <= epochMillis && activeDelays.remove(entry.getKey(), request)) {
                due.add(request);
            }
        }
        due.sort(Comparator.comparingLong(DelayRequest::fireAtMillis).thenComparing(DelayRequest::workflowId));
        return List.copyOf(due);
    }

    /**
     * 设置登记延迟前的故障注入钩子；传入 {@code null} 可清除钩子。
     *
     * @param hook 登记延迟前执行的回调；允许为 {@code null}
     */
    public void setBeforeScheduleHook(Runnable hook) {
        this.beforeScheduleHook = hook;
    }

    /**
     * 返回当前尚未到期且未取消的活跃延迟映射不可变快照。
     *
     * @return 以 {@code workflowId} 为键的不可变映射
     */
    public Map<String, DelayRequest> activeDelays() {
        return Map.copyOf(activeDelays);
    }

    /**
     * 返回全部收到取消请求的工作流标识不可变列表。
     *
     * @return 已取消工作流标识列表
     */
    public List<String> cancelledWorkflowIds() {
        return List.copyOf(cancelledWorkflowIds);
    }

    /**
     * 返回全部已同步的 Cron 触发器配置映射不可变快照。
     *
     * @return 以触发器主键为键的配置映射
     */
    public Map<String, TriggerRecord> syncedCronSchedules() {
        return Map.copyOf(syncedCronSchedules);
    }

    /**
     * 返回指定日期触发器当前已同步的触发时间点列表。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param triggerId 触发器标识
     * @return 不可变时间点列表；不存在时返回空列表
     */
    public List<Long> syncedDateTriggers(String tenantId, String flowId, String triggerId) {
        List<Long> dates = syncedDateTriggers.get(tenantId + ":" + flowId + ":" + triggerId);
        return dates == null ? List.of() : List.copyOf(dates);
    }

    /**
     * 返回指定日期触发器当前已同步的透传输入映射。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param triggerId 触发器标识
     * @return 不可变输入参数映射；不存在时返回空映射
     */
    public Map<String, Object> syncedDateTriggerInputs(String tenantId, String flowId, String triggerId) {
        Map<String, Object> inputs = syncedDateTriggerInputs.get(tenantId + ":" + flowId + ":" + triggerId);
        return inputs == null ? Collections.emptyMap() : inputs;
    }

    /**
     * 清空内存计时器全部状态与故障注入钩子。
     */
    public void clear() {
        activeDelays.clear();
        cancelledWorkflowIds.clear();
        syncedCronSchedules.clear();
        syncedDateTriggers.clear();
        syncedDateTriggerInputs.clear();
        beforeScheduleHook = null;
    }
}
