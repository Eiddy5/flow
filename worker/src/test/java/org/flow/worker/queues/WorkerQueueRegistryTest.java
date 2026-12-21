package org.flow.worker.queues;

import org.junit.jupiter.api.Test;

import org.flow.core.metrics.MetricRegistry;
import org.flow.core.runners.WorkerJob;
import org.flow.core.runners.WorkerTaskResult;
import org.flow.core.worker.models.WorkerContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class WorkerQueueRegistryTest {

    /**
     * 验证任务缓冲队列容量等于线程数，结果输出队列容量为线程数的 4 倍。
     */
    @Test
    void shouldSizeQueuesFromThreadsWhenBufferIsSmallerThanThreads() {
        WorkerQueueRegistry registry = new WorkerQueueRegistry(mock(MetricRegistry.class));
        WorkerContext context = new WorkerContext("worker-1", "group-1", 8, 0);

        WorkerQueue<WorkerJob> jobQueue = registry.getOrCreate(context, WorkerJob.class);
        WorkerQueue<WorkerTaskResult> resultQueue = registry.getOrCreate(context, WorkerTaskResult.class);

        assertThat(jobQueue.capacity()).isEqualTo(8);
        assertThat(resultQueue.capacity()).isEqualTo(32);
    }
}
