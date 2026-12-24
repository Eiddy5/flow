package org.flow.core.runners.pebble;

import jakarta.inject.Singleton;

@Singleton
public class PebbleUtils {
    private static final String LEGACY_WORKER_PREFIX = "worker-";
    private static final String RUNNER_THREAD_PREFIX = "flow-task-runner-";

    /**
     * 判断当前调用是否运行在任务执行工作线程中。
     *
     * @return 当当前线程名称以任务执行线程池前缀开头时返回 {@code true}，否则返回 {@code false}
     */
    public boolean calledOnWorker() {
        String threadName = Thread.currentThread().getName();
        return threadName.startsWith(RUNNER_THREAD_PREFIX) || threadName.startsWith(LEGACY_WORKER_PREFIX);
    }
}
