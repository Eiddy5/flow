package org.flow.core.runtime.ports;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.flow.core.runtime.events.FlowControlEvent;

import jakarta.inject.Singleton;

/**
 * 跨 Pod 执行终态等待器：在同步回调等等待执行结束的场景中，于本机按 {@code tenantId:executionId}
 * 管理并发等待 {@link CompletableFuture} 列表，并在收到 {@link FlowControlEvent.Type#EXECUTION_TERMINATED}
 * 集群控制广播时唤醒全部等待者并自动清理，防止内存泄漏。
 */
@Singleton
public class ExecutionTerminalWaiter {
    private ConcurrentHashMap<String, CopyOnWriteArrayList<CompletableFuture<FlowControlEvent>>> waiters =
        new ConcurrentHashMap<>();

    /**
     * 为指定企业的指定执行实例注册一个终态等待 {@link CompletableFuture}；
     * 支持同一执行实例注册多个并发等待者，且在 Future 完成或取消后自动从映射中清理。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 当目标执行到达终态时将被完成的 {@link CompletableFuture}
     * @throws IllegalArgumentException 当 {@code tenantId} 或 {@code executionId} 为空白时抛出
     */
    public CompletableFuture<FlowControlEvent> register(String tenantId, String executionId) {
        String key = buildKey(tenantId, executionId);
        CompletableFuture<FlowControlEvent> future = new CompletableFuture<>();
        waiters.compute(key, (ignoredKey, existing) -> {
            CopyOnWriteArrayList<CompletableFuture<FlowControlEvent>> list = existing != null
                ? existing
                : new CopyOnWriteArrayList<>();
            list.add(future);
            return list;
        });
        future.whenComplete((ignoredEvent, ignoredError) -> removeSingleWaiter(key, future));
        return future;
    }

    /**
     * 使用收到的执行终态控制事件唤醒同一 {@code tenantId:executionId} 下的全部等待者并清理登记表。
     * 非 {@link FlowControlEvent.Type#EXECUTION_TERMINATED} 或 {@code null} 事件将被静默忽略。
     *
     * @param event 集群广播控制事件；允许为 {@code null}
     */
    public void complete(FlowControlEvent event) {
        if (event == null || event.type() != FlowControlEvent.Type.EXECUTION_TERMINATED) {
            return;
        }
        String key = buildKey(event.tenantId(), event.executionId());
        List<CompletableFuture<FlowControlEvent>> registered = waiters.remove(key);
        if (registered == null || registered.isEmpty()) {
            return;
        }
        for (CompletableFuture<FlowControlEvent> future : registered) {
            future.complete(event);
        }
    }

    /**
     * 注销指定企业与执行实例下的全部等待者，并取消尚未完成的 {@link CompletableFuture} 以防资源泄漏。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @throws IllegalArgumentException 当 {@code tenantId} 或 {@code executionId} 为空白时抛出
     */
    public void unregister(String tenantId, String executionId) {
        String key = buildKey(tenantId, executionId);
        List<CompletableFuture<FlowControlEvent>> registered = waiters.remove(key);
        if (registered == null || registered.isEmpty()) {
            return;
        }
        for (CompletableFuture<FlowControlEvent> future : registered) {
            if (!future.isDone()) {
                future.cancel(false);
            }
        }
    }

    /**
     * 精确注销单个已注册的等待 {@link CompletableFuture}，避免同一实例多并发等待时误取消其他等待者。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param future 需要移除的目标 Future；为 {@code null} 时不执行操作
     */
    public void unregister(String tenantId, String executionId, CompletableFuture<FlowControlEvent> future) {
        if (future == null) {
            return;
        }
        String key = buildKey(tenantId, executionId);
        removeSingleWaiter(key, future);
        if (!future.isDone()) {
            future.cancel(false);
        }
    }

    /**
     * 返回当前本机处于活跃等待中的 Future 总数，用于观测与泄漏验证。
     *
     * @return 当前注册的等待者数量
     */
    public int activeWaiterCount() {
        int total = 0;
        for (CopyOnWriteArrayList<CompletableFuture<FlowControlEvent>> list : waiters.values()) {
            total += list.size();
        }
        return total;
    }

    /**
     * 从并发映射中原子移除单个等待 Future，当对应列表变空时顺带移除键以防泄漏。
     *
     * @param key {@code tenantId:executionId} 复合键
     * @param future 待移除的 Future
     */
    private void removeSingleWaiter(String key, CompletableFuture<FlowControlEvent> future) {
        waiters.computeIfPresent(key, (ignoredKey, list) -> {
            list.remove(future);
            return list.isEmpty() ? null : list;
        });
    }

    /**
     * 校验租户与执行编号并拼装 {@code tenantId:executionId} 键。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @return 复合等待键
     * @throws IllegalArgumentException 当任意参数为空白时抛出
     */
    private static String buildKey(String tenantId, String executionId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (executionId == null || executionId.isBlank()) {
            throw new IllegalArgumentException("executionId must not be blank");
        }
        return tenantId.trim() + ":" + executionId.trim();
    }
}
