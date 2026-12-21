package org.flow.core.services;

import java.util.Optional;

import org.flow.core.exceptions.NoMatchingWorkerQueueException;
import org.flow.core.models.flows.FlowInterface;
import org.flow.core.runners.WorkerJob;
import org.flow.core.runners.WorkerQueueRouting;

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Secondary;
import jakarta.inject.Singleton;

/**
 * Service that resolves the target Worker Queue for a Worker Job.
 */
public interface WorkerQueueService {

    /**
     * Resolves the target Worker Queue routing for a Worker Job.
     *
     * @param flow the flow that owns the job
     * @param workerJob the worker job (task or trigger) being routed
     * @return the resolved {@link WorkerQueueRouting}, or {@link Optional#empty()} when
     *         no routing is configured (the job will run on the global default queue)
     * @throws NoMatchingWorkerQueueException when {@code workerSelector.tags} declare a routing
     *         requirement that cannot be satisfied by any existing Worker Queue and the
     *         configured fallback is FAIL, WAIT, or CANCEL — a missing queue is a
     *         configuration error.
     */
    Optional<WorkerQueueRouting> resolveWorkerQueueForJob(FlowInterface flow, WorkerJob workerJob) throws NoMatchingWorkerQueueException;

    /**
     * {@link WorkerQueueService} 默认实现：所有任务与触发器均路由至全局默认队列，子类可覆写 {@link #doResolveWorkerQueueForJob} 扩展标签路由。
     */
    @Singleton
    @Requires(missingBeans = WorkerQueueService.class)
    @Secondary
    class Default implements WorkerQueueService {

        /**
         * 解析作业对应的队列路由；委托给 {@link #doResolveWorkerQueueForJob(FlowInterface, WorkerJob)}。
         *
         * @param flow 作业所属流程定义
         * @param workerJob 待派发的工作项
         * @return 路由决策；为空表示使用默认队列
         * @throws NoMatchingWorkerQueueException 子类按标签路由失败时抛出
         */
        @Override
        public Optional<WorkerQueueRouting> resolveWorkerQueueForJob(FlowInterface flow, WorkerJob workerJob) throws NoMatchingWorkerQueueException {
            return doResolveWorkerQueueForJob(flow, workerJob);
        }

        /**
         * 默认返回空，交由默认 Worker 队列消费；子类可覆写以按标签进行定向路由。
         *
         * @param flow 作业所属流程定义
         * @param workerJob 待派发的工作项
         * @return 路由决策；默认返回 {@link Optional#empty()}
         * @throws NoMatchingWorkerQueueException 子类按标签路由失败时抛出
         */
        protected Optional<WorkerQueueRouting> doResolveWorkerQueueForJob(FlowInterface flow, WorkerJob workerJob) throws NoMatchingWorkerQueueException {
            return Optional.empty();
        }
    }
}
