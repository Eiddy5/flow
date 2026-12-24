package org.flow.core.runtime.engine.support;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.flows.State;

/**
 * 引擎运行期内部状态存储器，通过 {@code Execution.variables} 中的受控保留命名空间键
 * {@value #INTERNAL_STATE_KEY} 无损保存并还原无锁状态机的全部运行期元数据，
 * 避免新增表或侵入核心领域类，同时在用户表达式上下文中彻底隐藏该保留键。
 */
public class EngineStateStore {
    /** 存于 {@code Execution.variables} 的引擎内部状态保留键名。 */
    public static final String INTERNAL_STATE_KEY = "__flow_engine_state";
    /** 循环子执行内部触发 {@code Exit} 后随 {@code LOOP_ENDED} 输出穿透的特殊键名。 */
    public static final String LOOP_EXIT_STATE_OUTPUT_KEY = "__flow_exit_state";

    private static final String KEY_MANUAL_PAUSED = "manualPaused";
    private static final String KEY_PENDING_EXIT_STATE = "pendingExitState";
    private static final String KEY_LOOP_EXIT_STATE = "loopExitState";
    private static final String KEY_PENDING_NEW_EXEC_DELAY_ID = "pendingNewExecDelayId";
    private static final String KEY_PENDING_NEW_EXEC_WORKFLOW_ID = "pendingNewExecWorkflowId";
    private static final String KEY_DELAYED_START_DELAY_ID = "delayedStartDelayId";
    private static final String KEY_DELAYED_START_WORKFLOW_ID = "delayedStartWorkflowId";
    private static final String KEY_ACTOR_ID = "actorId";
    private static final String KEY_WARNING_ON_RETRY = "warningOnRetry";
    private static final String KEY_AFTER_EXECUTION_IDS = "afterExecutionTaskRunIds";
    private static final String KEY_ACTIVE_DELAYS = "activeDelays";
    private static final String KEY_INLINE_OUTPUTS = "inlineOutputs";
    private static final String KEY_TASK_STATES = "taskStates";
    private static final String KEY_CONTAINER_INTERRUPTS = "containerInterrupts";
    private static final String KEY_TASK_WARNING_ON_RETRY = "taskWarningOnRetry";
    private static final String KEY_TASK_DELAY_WORKFLOWS = "taskDelayWorkflows";

    private boolean manualPaused;
    private String pendingExitState;
    private String loopExitState;
    private String pendingNewExecutionDelayId;
    private String pendingNewExecutionWorkflowId;
    private String delayedStartDelayId;
    private String delayedStartWorkflowId;
    private String actorId;
    private boolean executionWarningOnRetry;
    private Set<String> afterExecutionTaskRunIds;
    private Map<String, String> activeDelayIdsByTaskRunId;
    private Map<String, String> activeDelayWorkflowsByTaskRunId;
    private Map<String, Map<String, Object>> inlineOutputsByTaskId;
    private Map<String, Map<String, Object>> taskStatesByTaskRunId;
    private Map<String, String> containerInterruptTargets;
    private Set<String> warningOnRetryTaskRunIds;

    /**
     * 创建空的引擎运行期状态容器。
     */
    public EngineStateStore() {
        this.afterExecutionTaskRunIds = new LinkedHashSet<>();
        this.activeDelayIdsByTaskRunId = new LinkedHashMap<>();
        this.activeDelayWorkflowsByTaskRunId = new LinkedHashMap<>();
        this.inlineOutputsByTaskId = new LinkedHashMap<>();
        this.taskStatesByTaskRunId = new LinkedHashMap<>();
        this.containerInterruptTargets = new LinkedHashMap<>();
        this.warningOnRetryTaskRunIds = new LinkedHashSet<>();
    }

    /**
     * 从领域执行对象的 {@code variables} 中解码并还原引擎内部状态容器；若尚无记录则返回空状态。
     *
     * @param execution 领域执行对象；允许为 {@code null}
     * @return 可变的内部状态工作副本（修改不影响原 {@link Execution}）
     */
    @SuppressWarnings("unchecked")
    public static EngineStateStore load(Execution execution) {
        EngineStateStore store = new EngineStateStore();
        if (execution == null || execution.getVariables() == null) {
            return store;
        }
        Object raw = execution.getVariables().get(INTERNAL_STATE_KEY);
        if (!(raw instanceof Map<?, ?> rawMap)) {
            return store;
        }
        Map<String, Object> root = (Map<String, Object>) rawMap;
        store.manualPaused = Boolean.TRUE.equals(root.get(KEY_MANUAL_PAUSED));
        store.pendingExitState = asString(root.get(KEY_PENDING_EXIT_STATE));
        store.loopExitState = asString(root.get(KEY_LOOP_EXIT_STATE));
        store.pendingNewExecutionDelayId = asString(root.get(KEY_PENDING_NEW_EXEC_DELAY_ID));
        store.pendingNewExecutionWorkflowId = asString(root.get(KEY_PENDING_NEW_EXEC_WORKFLOW_ID));
        store.delayedStartDelayId = asString(root.get(KEY_DELAYED_START_DELAY_ID));
        store.delayedStartWorkflowId = asString(root.get(KEY_DELAYED_START_WORKFLOW_ID));
        store.actorId = asString(root.get(KEY_ACTOR_ID));
        store.executionWarningOnRetry = Boolean.TRUE.equals(root.get(KEY_WARNING_ON_RETRY));

        readStringSet(root.get(KEY_AFTER_EXECUTION_IDS), store.afterExecutionTaskRunIds);
        readStringSet(root.get(KEY_TASK_WARNING_ON_RETRY), store.warningOnRetryTaskRunIds);
        readStringMap(root.get(KEY_ACTIVE_DELAYS), store.activeDelayIdsByTaskRunId);
        readStringMap(root.get(KEY_TASK_DELAY_WORKFLOWS), store.activeDelayWorkflowsByTaskRunId);
        readStringMap(root.get(KEY_CONTAINER_INTERRUPTS), store.containerInterruptTargets);
        readNestedObjectMap(root.get(KEY_INLINE_OUTPUTS), store.inlineOutputsByTaskId);
        readNestedObjectMap(root.get(KEY_TASK_STATES), store.taskStatesByTaskRunId);
        return store;
    }

    /**
     * 将当前内部状态编码并安全写回领域执行对象的 {@code variables} 映射副本中，不破坏已有用户变量。
     *
     * @param execution 原领域执行对象；不能为 {@code null}
     * @return 更新内部状态后的新 {@link Execution} 副本
     */
    public Execution writeInto(Execution execution) {
        Map<String, Object> nextVars = new LinkedHashMap<>();
        if (execution.getVariables() != null) {
            nextVars.putAll(execution.getVariables());
        }
        Map<String, Object> serialized = toMap();
        if (serialized.isEmpty()) {
            nextVars.remove(INTERNAL_STATE_KEY);
        } else {
            nextVars.put(INTERNAL_STATE_KEY, serialized);
        }
        return execution.withVariables(nextVars);
    }

    /**
     * 提取过滤掉内部保留键的用户可见变量映射，供表达式渲染及子执行变量透传使用。
     *
     * @param execution 领域执行对象；允许为 {@code null}
     * @return 不含 {@value #INTERNAL_STATE_KEY} 的用户变量副本
     */
    public static Map<String, Object> userVariables(Execution execution) {
        if (execution == null || execution.getVariables() == null || execution.getVariables().isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : execution.getVariables().entrySet()) {
            if (!INTERNAL_STATE_KEY.equals(entry.getKey())) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    /**
     * 返回当前实例是否处于主动控制暂停（{@code pause()}）。
     *
     * @return 若处于主动暂停返回 {@code true}
     */
    public boolean isManualPaused() {
        return manualPaused;
    }

    /**
     * 设置主动控制暂停标志。
     *
     * @param manualPaused 是否处于主动暂停
     */
    public void setManualPaused(boolean manualPaused) {
        this.manualPaused = manualPaused;
    }

    /**
     * 返回并行分支非终止 {@code Exit} 等待兄弟中断收敛后的目标终态。
     *
     * @return 目标退出终态；未设置时返回 {@code null}
     */
    public State.Type pendingExitState() {
        return pendingExitState == null ? null : State.Type.valueOf(pendingExitState);
    }

    /**
     * 设置并行分支非终止 {@code Exit} 等待兄弟收敛后的目标终态。
     *
     * @param state 目标退出终态；清空时传 {@code null}
     */
    public void setPendingExitState(State.Type state) {
        this.pendingExitState = state == null ? null : state.name();
    }

    /**
     * 返回循环子执行内触发提前退出时需穿透至父执行的退出终态。
     *
     * @return 循环穿透退出终态；未触发时返回 {@code null}
     */
    public State.Type loopExitState() {
        return loopExitState == null ? null : State.Type.valueOf(loopExitState);
    }

    /**
     * 设置循环子执行需穿透至父执行的退出终态。
     *
     * @param state 穿透退出终态；清空时传 {@code null}
     */
    public void setLoopExitState(State.Type state) {
        this.loopExitState = state == null ? null : state.name();
    }

    /**
     * 返回 {@code CREATE_NEW_EXECUTION} 重试退避期登记的延迟标识。
     *
     * @return 延迟标识；无待派生延迟时返回 {@code null}
     */
    public String pendingNewExecutionDelayId() {
        return pendingNewExecutionDelayId;
    }

    /**
     * 返回 {@code CREATE_NEW_EXECUTION} 重试退避期登记的 Temporal 工作流标识。
     *
     * @return 工作流标识；无待派生延迟时返回 {@code null}
     */
    public String pendingNewExecutionWorkflowId() {
        return pendingNewExecutionWorkflowId;
    }

    /**
     * 登记或清除 {@code CREATE_NEW_EXECUTION} 退避延迟标识与工作流标识。
     *
     * @param delayId 延迟标识；清空时传 {@code null}
     * @param workflowId Temporal 工作流标识；清空时传 {@code null}
     */
    public void setPendingNewExecutionDelay(String delayId, String workflowId) {
        this.pendingNewExecutionDelayId = delayId;
        this.pendingNewExecutionWorkflowId = workflowId;
    }

    /**
     * 返回延迟启动（{@code DELAYED_START}）登记的延迟标识。
     *
     * @return 延迟标识；非延迟启动或已触发时返回 {@code null}
     */
    public String delayedStartDelayId() {
        return delayedStartDelayId;
    }

    /**
     * 返回延迟启动（{@code DELAYED_START}）登记的 Temporal 工作流标识。
     *
     * @return 工作流标识；无登记时返回 {@code null}
     */
    public String delayedStartWorkflowId() {
        return delayedStartWorkflowId;
    }

    /**
     * 登记或清除延迟启动（{@code DELAYED_START}）的延迟标识与 Temporal 工作流标识。
     *
     * @param delayId 延迟标识；清空时传 {@code null}
     * @param workflowId Temporal 工作流标识；清空时传 {@code null}
     */
    public void setDelayedStartDelay(String delayId, String workflowId) {
        this.delayedStartDelayId = delayId;
        this.delayedStartWorkflowId = workflowId;
    }

    /**
     * 返回最近一次启动或人工恢复操作者标识，供异步节点执行透传至宿主 {@code FlowSessionResolver}。
     *
     * @return 操作者标识；后台自动触发无操作者时返回 {@code null}
     */
    public String actorId() {
        return actorId;
    }

    /**
     * 设置当前执行上下文的操作者标识。
     *
     * @param actorId 操作者标识；允许为 {@code null}
     */
    public void setActorId(String actorId) {
        this.actorId = (actorId == null || actorId.isBlank()) ? null : actorId;
    }

    /**
     * 返回当前实例是否已触发过 {@code warningOnRetry} 告警降级。
     *
     * @return 触发过返回 {@code true}
     */
    public boolean isExecutionWarningOnRetry() {
        return executionWarningOnRetry;
    }

    /**
     * 设置实例级 {@code warningOnRetry} 标记。
     *
     * @param executionWarningOnRetry 是否启用重试告警降级
     */
    public void setExecutionWarningOnRetry(boolean executionWarningOnRetry) {
        this.executionWarningOnRetry = executionWarningOnRetry;
    }

    /**
     * 标记指定步骤运行记录属于 {@code afterExecution} 尾步集合。
     *
     * @param taskRunId 步骤运行记录标识；不能为 {@code null}
     */
    public void markAfterExecutionTaskRun(String taskRunId) {
        if (taskRunId != null && !taskRunId.isBlank()) {
            afterExecutionTaskRunIds.add(taskRunId);
        }
    }

    /**
     * 判断指定步骤运行记录是否属于 {@code afterExecution} 尾步集合。
     *
     * @param taskRunId 步骤运行记录标识；允许为 {@code null}
     * @return 属于尾步返回 {@code true}
     */
    public boolean isAfterExecutionTaskRun(String taskRunId) {
        return taskRunId != null && afterExecutionTaskRunIds.contains(taskRunId);
    }

    /**
     * 返回所有 {@code afterExecution} 尾步运行记录标识集合的只读视图。
     *
     * @return 不可变标识集合
     */
    public Set<String> afterExecutionTaskRunIds() {
        return Collections.unmodifiableSet(afterExecutionTaskRunIds);
    }

    /**
     * 为指定步骤登记当前生效的延迟标识与对应的 Temporal 工作流标识。
     *
     * @param taskRunId 步骤运行记录标识；不能为 {@code null}
     * @param delayId 延迟唯一标识；为 {@code null} 时等同清除
     * @param workflowId Temporal 工作流标识；允许为 {@code null}
     */
    public void setActiveDelay(String taskRunId, String delayId, String workflowId) {
        if (taskRunId == null || taskRunId.isBlank()) {
            return;
        }
        if (delayId == null || delayId.isBlank()) {
            activeDelayIdsByTaskRunId.remove(taskRunId);
            activeDelayWorkflowsByTaskRunId.remove(taskRunId);
            return;
        }
        activeDelayIdsByTaskRunId.put(taskRunId, delayId);
        if (workflowId != null && !workflowId.isBlank()) {
            activeDelayWorkflowsByTaskRunId.put(taskRunId, workflowId);
        } else {
            activeDelayWorkflowsByTaskRunId.remove(taskRunId);
        }
    }

    /**
     * 读取指定步骤当前生效的延迟标识。
     *
     * @param taskRunId 步骤运行记录标识；允许为 {@code null}
     * @return 延迟标识；不存在时返回 {@code null}
     */
    public String activeDelayId(String taskRunId) {
        return taskRunId == null ? null : activeDelayIdsByTaskRunId.get(taskRunId);
    }

    /**
     * 读取指定步骤当前生效延迟的 Temporal 工作流标识。
     *
     * @param taskRunId 步骤运行记录标识；允许为 {@code null}
     * @return 工作流标识；不存在时返回 {@code null}
     */
    public String activeDelayWorkflowId(String taskRunId) {
        return taskRunId == null ? null : activeDelayWorkflowsByTaskRunId.get(taskRunId);
    }

    /**
     * 清除指定步骤当前生效的延迟标识，并返回待取消的 Temporal 工作流标识（若有）。
     *
     * @param taskRunId 步骤运行记录标识；允许为 {@code null}
     * @return 之前登记的工作流标识；无登记时返回 {@code null}
     */
    public String clearActiveDelay(String taskRunId) {
        if (taskRunId == null) {
            return null;
        }
        activeDelayIdsByTaskRunId.remove(taskRunId);
        return activeDelayWorkflowsByTaskRunId.remove(taskRunId);
    }

    /**
     * 返回当前全部活跃延迟对应的 Temporal 工作流标识列表（含步骤级与流程级）。
     *
     * @return 待取消工作流标识列表
     */
    public List<String> allActiveDelayWorkflowIds() {
        List<String> result = new ArrayList<>();
        result.addAll(activeDelayWorkflowsByTaskRunId.values());
        if (pendingNewExecutionWorkflowId != null && !pendingNewExecutionWorkflowId.isBlank()) {
            result.add(pendingNewExecutionWorkflowId);
        }
        if (delayedStartWorkflowId != null && !delayedStartWorkflowId.isBlank()) {
            result.add(delayedStartWorkflowId);
        }
        return result;
    }

    /**
     * 清空全部步骤级与流程级活跃延迟登记。
     */
    public void clearAllActiveDelays() {
        activeDelayIdsByTaskRunId.clear();
        activeDelayWorkflowsByTaskRunId.clear();
        pendingNewExecutionDelayId = null;
        pendingNewExecutionWorkflowId = null;
        delayedStartDelayId = null;
        delayedStartWorkflowId = null;
    }

    /**
     * 记录或覆盖某步骤的内联产出映射，供同实例后续表达式渲染与重放读取。
     *
     * @param taskId 步骤定义标识；不能为 {@code null}
     * @param outputs 产出键值映射；为 {@code null} 时清除
     */
    public void putInlineOutput(String taskId, Map<String, Object> outputs) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        if (outputs == null) {
            inlineOutputsByTaskId.remove(taskId);
        } else {
            inlineOutputsByTaskId.put(taskId, new LinkedHashMap<>(outputs));
        }
    }

    /**
     * 移除指定步骤的内联产出缓存。
     *
     * @param taskId 步骤定义标识
     */
    public void removeInlineOutput(String taskId) {
        if (taskId != null) {
            inlineOutputsByTaskId.remove(taskId);
        }
    }

    /**
     * 返回全部步骤内联产出映射的只读视图。
     *
     * @return 按 {@code taskId} 索引的产出映射
     */
    public Map<String, Map<String, Object>> inlineOutputs() {
        return Collections.unmodifiableMap(inlineOutputsByTaskId);
    }

    /**
     * 获取或初始化指定步骤运行记录对应的扩展状态映射（如 {@code Loop}/{@code LoopUntil}/{@code Pause}/{@code Subflow}）。
     *
     * @param taskRunId 步骤运行记录标识；不能为 {@code null}
     * @return 可变的状态属性映射
     */
    public Map<String, Object> taskState(String taskRunId) {
        return taskStatesByTaskRunId.computeIfAbsent(taskRunId, k -> new LinkedHashMap<>());
    }

    /**
     * 查询指定步骤运行记录对应的扩展状态映射；不存在时返回空只读映射。
     *
     * @param taskRunId 步骤运行记录标识；允许为 {@code null}
     * @return 状态属性映射（可能为空）
     */
    public Map<String, Object> findTaskState(String taskRunId) {
        if (taskRunId == null) {
            return Collections.emptyMap();
        }
        Map<String, Object> map = taskStatesByTaskRunId.get(taskRunId);
        return map == null ? Collections.emptyMap() : map;
    }

    /**
     * 移除指定步骤运行记录对应的扩展状态映射。
     *
     * @param taskRunId 步骤运行记录标识
     */
    public void removeTaskState(String taskRunId) {
        if (taskRunId != null) {
            taskStatesByTaskRunId.remove(taskRunId);
        }
    }

    /**
     * 记录某 {@code Parallel}/{@code Dag} 容器进入兄弟中断收敛模式及其中断目标状态（{@code CANCELLED}/{@code FAILED}）。
     *
     * @param containerTaskRunId 容器步骤运行记录标识
     * @param targetState 兄弟中断目标状态；清空时传 {@code null}
     */
    public void setContainerInterruptTarget(String containerTaskRunId, State.Type targetState) {
        if (containerTaskRunId == null) {
            return;
        }
        if (targetState == null) {
            containerInterruptTargets.remove(containerTaskRunId);
        } else {
            containerInterruptTargets.put(containerTaskRunId, targetState.name());
        }
    }

    /**
     * 读取某 {@code Parallel}/{@code Dag} 容器的中断收敛目标状态。
     *
     * @param containerTaskRunId 容器步骤运行记录标识
     * @return 中断目标状态；未进入中断模式时返回 {@code null}
     */
    public State.Type containerInterruptTarget(String containerTaskRunId) {
        if (containerTaskRunId == null) {
            return null;
        }
        String raw = containerInterruptTargets.get(containerTaskRunId);
        return raw == null ? null : State.Type.valueOf(raw);
    }

    /**
     * 标记指定步骤在重试成功后需按 {@code warningOnRetry} 降级为 {@code WARNING}。
     *
     * @param taskRunId 步骤运行记录标识
     */
    public void markTaskWarningOnRetry(String taskRunId) {
        if (taskRunId != null && !taskRunId.isBlank()) {
            warningOnRetryTaskRunIds.add(taskRunId);
        }
    }

    /**
     * 判断指定步骤是否标记了 {@code warningOnRetry}。
     *
     * @param taskRunId 步骤运行记录标识
     * @return 已标记返回 {@code true}
     */
    public boolean isTaskWarningOnRetry(String taskRunId) {
        return taskRunId != null && warningOnRetryTaskRunIds.contains(taskRunId);
    }

    /**
     * 清理指定步骤的关联内部状态（用于原位重启或重放时重置受影响步骤）。
     *
     * @param taskRunId 步骤运行记录标识
     * @param taskId 步骤定义标识
     */
    public void clearForTaskRun(String taskRunId, String taskId) {
        if (taskRunId != null) {
            activeDelayIdsByTaskRunId.remove(taskRunId);
            activeDelayWorkflowsByTaskRunId.remove(taskRunId);
            taskStatesByTaskRunId.remove(taskRunId);
            containerInterruptTargets.remove(taskRunId);
            warningOnRetryTaskRunIds.remove(taskRunId);
            afterExecutionTaskRunIds.remove(taskRunId);
        }
        if (taskId != null) {
            inlineOutputsByTaskId.remove(taskId);
        }
    }

    /**
     * 将内部状态按纯标准 JDK 类型序列化为键值映射，保证 Jackson 编解码完全无损。
     *
     * @return 可安全序列化为 JSONB 的键值映射
     */
    private Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (manualPaused) {
            out.put(KEY_MANUAL_PAUSED, true);
        }
        if (pendingExitState != null) {
            out.put(KEY_PENDING_EXIT_STATE, pendingExitState);
        }
        if (loopExitState != null) {
            out.put(KEY_LOOP_EXIT_STATE, loopExitState);
        }
        if (pendingNewExecutionDelayId != null) {
            out.put(KEY_PENDING_NEW_EXEC_DELAY_ID, pendingNewExecutionDelayId);
        }
        if (pendingNewExecutionWorkflowId != null) {
            out.put(KEY_PENDING_NEW_EXEC_WORKFLOW_ID, pendingNewExecutionWorkflowId);
        }
        if (delayedStartDelayId != null) {
            out.put(KEY_DELAYED_START_DELAY_ID, delayedStartDelayId);
        }
        if (delayedStartWorkflowId != null) {
            out.put(KEY_DELAYED_START_WORKFLOW_ID, delayedStartWorkflowId);
        }
        if (actorId != null) {
            out.put(KEY_ACTOR_ID, actorId);
        }
        if (executionWarningOnRetry) {
            out.put(KEY_WARNING_ON_RETRY, true);
        }
        if (!afterExecutionTaskRunIds.isEmpty()) {
            out.put(KEY_AFTER_EXECUTION_IDS, new ArrayList<>(afterExecutionTaskRunIds));
        }
        if (!warningOnRetryTaskRunIds.isEmpty()) {
            out.put(KEY_TASK_WARNING_ON_RETRY, new ArrayList<>(warningOnRetryTaskRunIds));
        }
        if (!activeDelayIdsByTaskRunId.isEmpty()) {
            out.put(KEY_ACTIVE_DELAYS, new LinkedHashMap<>(activeDelayIdsByTaskRunId));
        }
        if (!activeDelayWorkflowsByTaskRunId.isEmpty()) {
            out.put(KEY_TASK_DELAY_WORKFLOWS, new LinkedHashMap<>(activeDelayWorkflowsByTaskRunId));
        }
        if (!containerInterruptTargets.isEmpty()) {
            out.put(KEY_CONTAINER_INTERRUPTS, new LinkedHashMap<>(containerInterruptTargets));
        }
        if (!inlineOutputsByTaskId.isEmpty()) {
            Map<String, Object> copiedOutputs = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Object>> entry : inlineOutputsByTaskId.entrySet()) {
                copiedOutputs.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
            }
            out.put(KEY_INLINE_OUTPUTS, copiedOutputs);
        }
        if (!taskStatesByTaskRunId.isEmpty()) {
            Map<String, Object> copiedStates = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Object>> entry : taskStatesByTaskRunId.entrySet()) {
                copiedStates.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
            }
            out.put(KEY_TASK_STATES, copiedStates);
        }
        return out;
    }

    /**
     * 安全转换任意对象为非空白字符串。
     *
     * @param value 原始对象
     * @return 非空白字符串，否则返回 {@code null}
     */
    private static String asString(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }

    /**
     * 从反序列化集合中读取字符串集合。
     *
     * @param raw 原始对象
     * @param target 目标集合
     */
    private static void readStringSet(Object raw, Set<String> target) {
        if (raw instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item != null) {
                    target.add(String.valueOf(item));
                }
            }
        }
    }

    /**
     * 从反序列化映射中读取字符串键值映射。
     *
     * @param raw 原始对象
     * @param target 目标映射
     */
    private static void readStringMap(Object raw, Map<String, String> target) {
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    target.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                }
            }
        }
    }

    /**
     * 从反序列化嵌套映射中读取二级对象映射。
     *
     * @param raw 原始对象
     * @param target 目标二级映射
     */
    @SuppressWarnings("unchecked")
    private static void readNestedObjectMap(Object raw, Map<String, Map<String, Object>> target) {
        if (raw instanceof Map<?, ?> outer) {
            for (Map.Entry<?, ?> entry : outer.entrySet()) {
                if (entry.getKey() != null && entry.getValue() instanceof Map<?, ?> inner) {
                    target.put(String.valueOf(entry.getKey()), new LinkedHashMap<>((Map<String, Object>) inner));
                }
            }
        }
    }
}
