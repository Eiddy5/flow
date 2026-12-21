package org.flow.core.runners.pebble;

import org.flow.core.runners.Worker;

import jakarta.inject.Singleton;

@Singleton
public class PebbleUtils {

    /**
     * 判断当前调用是否运行在 Worker 执行线程中。
     *
     * @return 当当前线程名称以 Worker 执行线程池前缀开头时返回 {@code true}，否则返回 {@code false}
     */
    public boolean calledOnWorker() {
        return Thread.currentThread().getName().startsWith(Worker.EXECUTOR_NAME + "-");
    }
}
