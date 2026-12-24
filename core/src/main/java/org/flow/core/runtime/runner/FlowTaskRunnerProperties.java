package org.flow.core.runtime.runner;

import io.micronaut.context.annotation.ConfigurationProperties;

/**
 * {@link FlowTaskRunner} 运行配置项，用于控制默认单任务超时、最大输出字节上限、
 * 内部工作线程数以及终止执行本地缓存的过期时间与容量上限。
 */
@ConfigurationProperties("flow.runner")
public class FlowTaskRunnerProperties {
    /** 默认单节点业务执行超时时长：5 分钟（300,000 毫秒）。 */
    public static final long DEFAULT_TASK_TIMEOUT_MILLIS = 300_000L;
    /** 默认单节点输出 JSON 最大字节上限：256 KiB（262,144 字节）。 */
    public static final int DEFAULT_MAX_OUTPUT_BYTES = 256 * 1024;
    /** 默认最小内部工作线程数。 */
    public static final int DEFAULT_MIN_WORKER_THREADS = 4;
    /** 默认本地已终止实例缓存过期时长：10 分钟（600,000 毫秒）。 */
    public static final long DEFAULT_KILLED_CACHE_TTL_MILLIS = 600_000L;
    /** 默认本地已终止实例缓存最大条目数。 */
    public static final long DEFAULT_KILLED_CACHE_MAX_SIZE = 100_000L;

    private long defaultTaskTimeoutMillis = DEFAULT_TASK_TIMEOUT_MILLIS;
    private int maxOutputBytes = DEFAULT_MAX_OUTPUT_BYTES;
    private int workerThreads = Math.max(DEFAULT_MIN_WORKER_THREADS, Runtime.getRuntime().availableProcessors() * 2);
    private long killedCacheTtlMillis = DEFAULT_KILLED_CACHE_TTL_MILLIS;
    private long killedCacheMaxSize = DEFAULT_KILLED_CACHE_MAX_SIZE;

    /**
     * 使用默认配置参数构造运行器配置对象，供 Micronaut 配置绑定与默认场景使用。
     */
    public FlowTaskRunnerProperties() {
    }

    /**
     * 创建包含全部默认参数的运行器配置实例。
     *
     * @return 默认的 {@link FlowTaskRunnerProperties} 实例
     */
    public static FlowTaskRunnerProperties defaults() {
        return new FlowTaskRunnerProperties();
    }

    /**
     * 使用指定的核心参数创建运行器配置实例，便于单测或显式装配自定义超时、输出上限与并发线程数。
     *
     * @param defaultTaskTimeoutMillis 默认单任务超时时长（毫秒）；必须大于 0
     * @param maxOutputBytes 单任务输出序列化后的最大字节数；必须大于 0
     * @param workerThreads 内部执行线程池大小；必须大于 0
     * @return 校验通过的 {@link FlowTaskRunnerProperties} 实例
     * @throws IllegalArgumentException 当任意参数小于等于 0 时抛出
     */
    public static FlowTaskRunnerProperties of(long defaultTaskTimeoutMillis, int maxOutputBytes, int workerThreads) {
        FlowTaskRunnerProperties properties = new FlowTaskRunnerProperties();
        properties.setDefaultTaskTimeoutMillis(defaultTaskTimeoutMillis);
        properties.setMaxOutputBytes(maxOutputBytes);
        properties.setWorkerThreads(workerThreads);
        return properties;
    }

    /**
     * 返回默认单任务执行超时时长（毫秒）。
     *
     * @return 大于 0 的超时毫秒数
     */
    public long getDefaultTaskTimeoutMillis() {
        return defaultTaskTimeoutMillis;
    }

    /**
     * 设置默认单任务执行超时时长（毫秒）。
     *
     * @param defaultTaskTimeoutMillis 超时时长（毫秒）；必须大于 0
     * @throws IllegalArgumentException 当 {@code defaultTaskTimeoutMillis <= 0} 时抛出
     */
    public void setDefaultTaskTimeoutMillis(long defaultTaskTimeoutMillis) {
        if (defaultTaskTimeoutMillis <= 0L) {
            throw new IllegalArgumentException("defaultTaskTimeoutMillis must be > 0");
        }
        this.defaultTaskTimeoutMillis = defaultTaskTimeoutMillis;
    }

    /**
     * 返回单任务输出序列化后的最大字节上限。
     *
     * @return 大于 0 的最大字节数
     */
    public int getMaxOutputBytes() {
        return maxOutputBytes;
    }

    /**
     * 设置单任务输出序列化后的最大字节上限。
     *
     * @param maxOutputBytes 最大字节数；必须大于 0
     * @throws IllegalArgumentException 当 {@code maxOutputBytes <= 0} 时抛出
     */
    public void setMaxOutputBytes(int maxOutputBytes) {
        if (maxOutputBytes <= 0) {
            throw new IllegalArgumentException("maxOutputBytes must be > 0");
        }
        this.maxOutputBytes = maxOutputBytes;
    }

    /**
     * 返回内部工作线程池大小。
     *
     * @return 大于 0 的线程数
     */
    public int getWorkerThreads() {
        return workerThreads;
    }

    /**
     * 设置内部工作线程池大小。
     *
     * @param workerThreads 线程数；必须大于 0
     * @throws IllegalArgumentException 当 {@code workerThreads <= 0} 时抛出
     */
    public void setWorkerThreads(int workerThreads) {
        if (workerThreads <= 0) {
            throw new IllegalArgumentException("workerThreads must be > 0");
        }
        this.workerThreads = workerThreads;
    }

    /**
     * 返回本地已终止实例缓存的写入后过期时长（毫秒）。
     *
     * @return 大于 0 的过期时长（毫秒）
     */
    public long getKilledCacheTtlMillis() {
        return killedCacheTtlMillis;
    }

    /**
     * 设置本地已终止实例缓存的写入后过期时长（毫秒）。
     *
     * @param killedCacheTtlMillis 过期时长（毫秒）；必须大于 0
     * @throws IllegalArgumentException 当 {@code killedCacheTtlMillis <= 0} 时抛出
     */
    public void setKilledCacheTtlMillis(long killedCacheTtlMillis) {
        if (killedCacheTtlMillis <= 0L) {
            throw new IllegalArgumentException("killedCacheTtlMillis must be > 0");
        }
        this.killedCacheTtlMillis = killedCacheTtlMillis;
    }

    /**
     * 返回本地已终止实例缓存的最大条目容量。
     *
     * @return 大于 0 的最大条目数
     */
    public long getKilledCacheMaxSize() {
        return killedCacheMaxSize;
    }

    /**
     * 设置本地已终止实例缓存的最大条目容量。
     *
     * @param killedCacheMaxSize 最大条目数；必须大于 0
     * @throws IllegalArgumentException 当 {@code killedCacheMaxSize <= 0} 时抛出
     */
    public void setKilledCacheMaxSize(long killedCacheMaxSize) {
        if (killedCacheMaxSize <= 0L) {
            throw new IllegalArgumentException("killedCacheMaxSize must be > 0");
        }
        this.killedCacheMaxSize = killedCacheMaxSize;
    }
}
