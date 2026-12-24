package org.flow.runtime.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micronaut.context.annotation.ConfigurationProperties;
import io.micronaut.context.annotation.Property;
import io.micronaut.core.annotation.Nullable;
import jakarta.annotation.PostConstruct;
import jakarta.inject.Inject;

/**
 * Flow 运行期基础设施配置属性（前缀 {@code flow.runtime}），统一承载 Pulsar Topic 逻辑名、
 * 消费者并发/队列规模、超时护栏、防吵闹邻居限额、C2 空索引兜底恢复以及 Temporal 队列与命名空间配置。
 */
@ConfigurationProperties("flow.runtime")
public class FlowRuntimeProperties {
    /** 默认实例推进逻辑 Topic 名。 */
    public static final String DEFAULT_ADVANCE_TOPIC = "flow_advance";
    /** 默认叶子任务派发逻辑 Topic 名。 */
    public static final String DEFAULT_TASK_TOPIC = "flow_task";
    /** 默认集群广播控制逻辑 Topic 名。 */
    public static final String DEFAULT_CONTROL_TOPIC = "flow_control";
    /** 默认定时触发配置同步逻辑 Topic 名。 */
    public static final String DEFAULT_CRON_SYNC_TOPIC = "flow_cron_sync";

    /** 默认允许的单节点最大业务执行超时时长（300 秒）。 */
    public static final long DEFAULT_MAX_ALLOWED_TASK_TIMEOUT_MILLIS = 300_000L;
    /** 叶子任务 ACK 超时相对最大任务超时必须保留的最小安全余量（60 秒）。 */
    public static final long TASK_ACK_TIMEOUT_MIN_HEADROOM_MILLIS = 60_000L;
    /** 默认叶子任务 ACK 超时时长（360 秒）。 */
    public static final long DEFAULT_TASK_ACK_TIMEOUT_MILLIS =
        DEFAULT_MAX_ALLOWED_TASK_TIMEOUT_MILLIS + TASK_ACK_TIMEOUT_MIN_HEADROOM_MILLIS;
    /** 默认推进消费者 ACK 超时时长（60 秒）。 */
    public static final long DEFAULT_ADVANCE_ACK_TIMEOUT_MILLIS = 60_000L;
    /** 默认控制广播消费者 ACK 超时时长（30 秒）。 */
    public static final long DEFAULT_CONTROL_ACK_TIMEOUT_MILLIS = 30_000L;
    /** 默认定时配置同步消费者 ACK 超时时长（60 秒）。 */
    public static final long DEFAULT_CRON_SYNC_ACK_TIMEOUT_MILLIS = 60_000L;
    /** 默认 NACK 重投延迟（1 秒）。 */
    public static final long DEFAULT_NEGATIVE_ACK_REDELIVERY_DELAY_MILLIS = 1_000L;

    /** 默认推进消费者本地接收队列容量。 */
    public static final int DEFAULT_ADVANCE_RECEIVER_QUEUE_SIZE = 256;
    /** 默认叶子任务消费者本地接收队列容量。 */
    public static final int DEFAULT_TASK_RECEIVER_QUEUE_SIZE = 64;
    /** 默认控制广播消费者本地接收队列容量。 */
    public static final int DEFAULT_CONTROL_RECEIVER_QUEUE_SIZE = 256;
    /** 默认定时配置同步消费者本地接收队列容量。 */
    public static final int DEFAULT_CRON_SYNC_RECEIVER_QUEUE_SIZE = 64;

    /** 默认推进消费者并发工作线程数。 */
    public static final int DEFAULT_ADVANCE_WORKERS = 8;
    /** 默认叶子任务消费者并发工作线程数。 */
    public static final int DEFAULT_TASK_WORKERS = 16;
    /** 默认定时配置同步消费者并发工作线程数。 */
    public static final int DEFAULT_CRON_SYNC_WORKERS = 2;

    /** 默认单企业任务槽位占比上限（50%）。 */
    public static final double DEFAULT_TENANT_TASK_CONCURRENCY_RATIO = 0.5d;
    /** 默认单企业超限延后投递时长（500 毫秒）。 */
    public static final long DEFAULT_TENANT_DEFER_DELAY_MILLIS = 500L;

    /** 默认 C2 滞留动作兜底恢复调度周期（30 秒）。 */
    public static final long DEFAULT_PENDING_ACTION_RECOVERY_INTERVAL_MILLIS = 30_000L;
    /** 默认判定动作滞留的最小时间阈值（10 秒）。 */
    public static final long DEFAULT_PENDING_ACTION_STALE_THRESHOLD_MILLIS = 10_000L;
    /** 默认停机排空等待上限（15 秒）。 */
    public static final long DEFAULT_SHUTDOWN_DRAIN_TIMEOUT_MILLIS = 15_000L;

    /** 默认 Temporal 耐用延迟任务队列名。 */
    public static final String DEFAULT_TEMPORAL_TASK_QUEUE = "flow-delay";
    /** 默认 Temporal 命名空间。 */
    public static final String DEFAULT_TEMPORAL_NAMESPACE = "default";

    private static final Logger LOG = LoggerFactory.getLogger(FlowRuntimeProperties.class);

    private String advanceTopic = DEFAULT_ADVANCE_TOPIC;
    private String taskTopic = DEFAULT_TASK_TOPIC;
    private String controlTopic = DEFAULT_CONTROL_TOPIC;
    private String cronSyncTopic = DEFAULT_CRON_SYNC_TOPIC;

    private boolean pulsarEnabled = true;
    private boolean temporalEnabled = true;
    private boolean consumersEnabled = true;

    private int advanceReceiverQueueSize = DEFAULT_ADVANCE_RECEIVER_QUEUE_SIZE;
    private int taskReceiverQueueSize = DEFAULT_TASK_RECEIVER_QUEUE_SIZE;
    private int controlReceiverQueueSize = DEFAULT_CONTROL_RECEIVER_QUEUE_SIZE;
    private int cronSyncReceiverQueueSize = DEFAULT_CRON_SYNC_RECEIVER_QUEUE_SIZE;

    private int advanceWorkers = DEFAULT_ADVANCE_WORKERS;
    private int taskWorkers = DEFAULT_TASK_WORKERS;
    private int cronSyncWorkers = DEFAULT_CRON_SYNC_WORKERS;

    private long maxAllowedTaskTimeoutMillis = DEFAULT_MAX_ALLOWED_TASK_TIMEOUT_MILLIS;
    private long taskAckTimeoutMillis = DEFAULT_TASK_ACK_TIMEOUT_MILLIS;
    private long advanceAckTimeoutMillis = DEFAULT_ADVANCE_ACK_TIMEOUT_MILLIS;
    private long controlAckTimeoutMillis = DEFAULT_CONTROL_ACK_TIMEOUT_MILLIS;
    private long cronSyncAckTimeoutMillis = DEFAULT_CRON_SYNC_ACK_TIMEOUT_MILLIS;
    private long negativeAckRedeliveryDelayMillis = DEFAULT_NEGATIVE_ACK_REDELIVERY_DELAY_MILLIS;
    private long shutdownDrainTimeoutMillis = DEFAULT_SHUTDOWN_DRAIN_TIMEOUT_MILLIS;

    private double tenantTaskConcurrencyRatio = DEFAULT_TENANT_TASK_CONCURRENCY_RATIO;
    private long tenantDeferDelayMillis = DEFAULT_TENANT_DEFER_DELAY_MILLIS;

    private long pendingActionRecoveryIntervalMillis = DEFAULT_PENDING_ACTION_RECOVERY_INTERVAL_MILLIS;
    private long pendingActionStaleThresholdMillis = DEFAULT_PENDING_ACTION_STALE_THRESHOLD_MILLIS;

    private String temporalTaskQueue = DEFAULT_TEMPORAL_TASK_QUEUE;
    private String temporalNamespace = DEFAULT_TEMPORAL_NAMESPACE;
    private String temporalUri;
    private String rootTemporalUri;

    /**
     * 构造默认配置实例。
     */
    public FlowRuntimeProperties() {
    }

    /**
     * Micronaut 容器可选注入根级 {@code temporal.uri} 属性，作为 {@code flow.runtime.temporal-uri} 未显式配置时的兜底连接地址。
     *
     * @param rootTemporalUri 宿主配置的 {@code temporal.uri} 值；未配置时为 {@code null}
     */
    @Inject
    public void setRootTemporalUri(@Nullable @Property(name = "temporal.uri") String rootTemporalUri) {
        this.rootTemporalUri = rootTemporalUri;
    }

    /**
     * 返回包含全部默认参数的配置实例。
     *
     * @return 默认 {@link FlowRuntimeProperties} 实例
     */
    public static FlowRuntimeProperties defaults() {
        return new FlowRuntimeProperties();
    }

    /**
     * 启动期与运行期配置合法性护栏校验。
     * 硬性保证 {@code taskAckTimeoutMillis >= maxAllowedTaskTimeoutMillis + 60_000L}，防止正常长任务被 Pulsar 误重投双跑。
     *
     * @throws IllegalArgumentException 当任意关键参数非法或违反 {@code taskAckTimeoutMillis} 安全护栏时抛出
     */
    @PostConstruct
    public void validate() {
        requireNonBlank(advanceTopic, "advanceTopic");
        requireNonBlank(taskTopic, "taskTopic");
        requireNonBlank(controlTopic, "controlTopic");
        requireNonBlank(cronSyncTopic, "cronSyncTopic");
        requirePositive(advanceReceiverQueueSize, "advanceReceiverQueueSize");
        requirePositive(taskReceiverQueueSize, "taskReceiverQueueSize");
        requirePositive(controlReceiverQueueSize, "controlReceiverQueueSize");
        requirePositive(cronSyncReceiverQueueSize, "cronSyncReceiverQueueSize");
        requirePositive(advanceWorkers, "advanceWorkers");
        requirePositive(taskWorkers, "taskWorkers");
        requirePositive(cronSyncWorkers, "cronSyncWorkers");
        requirePositive(maxAllowedTaskTimeoutMillis, "maxAllowedTaskTimeoutMillis");
        requirePositive(taskAckTimeoutMillis, "taskAckTimeoutMillis");
        requirePositive(advanceAckTimeoutMillis, "advanceAckTimeoutMillis");
        requirePositive(controlAckTimeoutMillis, "controlAckTimeoutMillis");
        requirePositive(cronSyncAckTimeoutMillis, "cronSyncAckTimeoutMillis");
        requirePositive(negativeAckRedeliveryDelayMillis, "negativeAckRedeliveryDelayMillis");
        requirePositive(shutdownDrainTimeoutMillis, "shutdownDrainTimeoutMillis");
        requirePositive(tenantDeferDelayMillis, "tenantDeferDelayMillis");
        requirePositive(pendingActionRecoveryIntervalMillis, "pendingActionRecoveryIntervalMillis");
        requirePositive(pendingActionStaleThresholdMillis, "pendingActionStaleThresholdMillis");
        requireNonBlank(temporalTaskQueue, "temporalTaskQueue");
        requireNonBlank(temporalNamespace, "temporalNamespace");

        if (Double.isNaN(tenantTaskConcurrencyRatio) || tenantTaskConcurrencyRatio <= 0.0d || tenantTaskConcurrencyRatio > 1.0d) {
            throw new IllegalArgumentException(
                "tenantTaskConcurrencyRatio must be in (0.0, 1.0], actual: " + tenantTaskConcurrencyRatio
            );
        }

        long minRequiredAckTimeout = maxAllowedTaskTimeoutMillis + TASK_ACK_TIMEOUT_MIN_HEADROOM_MILLIS;
        if (taskAckTimeoutMillis < minRequiredAckTimeout) {
            String message = "Invalid flow.runtime configuration: taskAckTimeoutMillis ("
                + taskAckTimeoutMillis
                + "ms) must be >= maxAllowedTaskTimeoutMillis ("
                + maxAllowedTaskTimeoutMillis
                + "ms) + "
                + TASK_ACK_TIMEOUT_MIN_HEADROOM_MILLIS
                + "ms = "
                + minRequiredAckTimeout
                + "ms";
            LOG.error(message);
            throw new IllegalArgumentException(message);
        }
    }

    /**
     * 计算单企业在本节点可同时占用的最大叶子任务并发槽位数（至少为 1，避免单线程节点死锁）。
     *
     * @return 单企业最大并发槽位数
     */
    public int maxTenantTaskSlots() {
        long computed = (long) Math.floor(taskWorkers * tenantTaskConcurrencyRatio);
        return (int) Math.max(1L, computed);
    }

    /**
     * 返回实例推进逻辑 Topic 名称。
     *
     * @return 逻辑 Topic 名称
     */
    public String getAdvanceTopic() {
        return advanceTopic;
    }

    /**
     * 设置实例推进逻辑 Topic 名称。
     *
     * @param advanceTopic 逻辑 Topic 名称
     */
    public void setAdvanceTopic(String advanceTopic) {
        this.advanceTopic = advanceTopic;
    }

    /**
     * 返回叶子任务派发逻辑 Topic 名称。
     *
     * @return 逻辑 Topic 名称
     */
    public String getTaskTopic() {
        return taskTopic;
    }

    /**
     * 设置叶子任务派发逻辑 Topic 名称。
     *
     * @param taskTopic 逻辑 Topic 名称
     */
    public void setTaskTopic(String taskTopic) {
        this.taskTopic = taskTopic;
    }

    /**
     * 返回集群控制广播逻辑 Topic 名称。
     *
     * @return 逻辑 Topic 名称
     */
    public String getControlTopic() {
        return controlTopic;
    }

    /**
     * 设置集群控制广播逻辑 Topic 名称。
     *
     * @param controlTopic 逻辑 Topic 名称
     */
    public void setControlTopic(String controlTopic) {
        this.controlTopic = controlTopic;
    }

    /**
     * 返回定时配置同步逻辑 Topic 名称。
     *
     * @return 逻辑 Topic 名称
     */
    public String getCronSyncTopic() {
        return cronSyncTopic;
    }

    /**
     * 设置定时配置同步逻辑 Topic 名称。
     *
     * @param cronSyncTopic 逻辑 Topic 名称
     */
    public void setCronSyncTopic(String cronSyncTopic) {
        this.cronSyncTopic = cronSyncTopic;
    }

    /**
     * 返回是否启用 Pulsar 传输与消费适配。
     *
     * @return 启用返回 {@code true}
     */
    public boolean isPulsarEnabled() {
        return pulsarEnabled;
    }

    /**
     * 设置是否启用 Pulsar 传输与消费适配。
     *
     * @param pulsarEnabled 是否启用
     */
    public void setPulsarEnabled(boolean pulsarEnabled) {
        this.pulsarEnabled = pulsarEnabled;
    }

    /**
     * 返回是否启用 Temporal 耐用计时与调度适配。
     *
     * @return 启用返回 {@code true}
     */
    public boolean isTemporalEnabled() {
        return temporalEnabled;
    }

    /**
     * 设置是否启用 Temporal 耐用计时与调度适配。
     *
     * @param temporalEnabled 是否启用
     */
    public void setTemporalEnabled(boolean temporalEnabled) {
        this.temporalEnabled = temporalEnabled;
    }

    /**
     * 返回是否在启动时自动拉起消费者与兜底恢复调度。
     *
     * @return 自动拉起返回 {@code true}
     */
    public boolean isConsumersEnabled() {
        return consumersEnabled;
    }

    /**
     * 设置是否在启动时自动拉起消费者与兜底恢复调度。
     *
     * @param consumersEnabled 是否自动拉起
     */
    public void setConsumersEnabled(boolean consumersEnabled) {
        this.consumersEnabled = consumersEnabled;
    }

    /**
     * 返回推进消费者本地接收队列容量。
     *
     * @return 队列容量
     */
    public int getAdvanceReceiverQueueSize() {
        return advanceReceiverQueueSize;
    }

    /**
     * 设置推进消费者本地接收队列容量。
     *
     * @param advanceReceiverQueueSize 队列容量
     */
    public void setAdvanceReceiverQueueSize(int advanceReceiverQueueSize) {
        this.advanceReceiverQueueSize = advanceReceiverQueueSize;
    }

    /**
     * 返回叶子任务消费者本地接收队列容量。
     *
     * @return 队列容量
     */
    public int getTaskReceiverQueueSize() {
        return taskReceiverQueueSize;
    }

    /**
     * 设置叶子任务消费者本地接收队列容量。
     *
     * @param taskReceiverQueueSize 队列容量
     */
    public void setTaskReceiverQueueSize(int taskReceiverQueueSize) {
        this.taskReceiverQueueSize = taskReceiverQueueSize;
    }

    /**
     * 返回控制广播消费者本地接收队列容量。
     *
     * @return 队列容量
     */
    public int getControlReceiverQueueSize() {
        return controlReceiverQueueSize;
    }

    /**
     * 设置控制广播消费者本地接收队列容量。
     *
     * @param controlReceiverQueueSize 队列容量
     */
    public void setControlReceiverQueueSize(int controlReceiverQueueSize) {
        this.controlReceiverQueueSize = controlReceiverQueueSize;
    }

    /**
     * 返回定时配置同步消费者本地接收队列容量。
     *
     * @return 队列容量
     */
    public int getCronSyncReceiverQueueSize() {
        return cronSyncReceiverQueueSize;
    }

    /**
     * 设置定时配置同步消费者本地接收队列容量。
     *
     * @param cronSyncReceiverQueueSize 队列容量
     */
    public void setCronSyncReceiverQueueSize(int cronSyncReceiverQueueSize) {
        this.cronSyncReceiverQueueSize = cronSyncReceiverQueueSize;
    }

    /**
     * 返回推进消费者并发工作分桶线程数。
     *
     * @return 线程数
     */
    public int getAdvanceWorkers() {
        return advanceWorkers;
    }

    /**
     * 设置推进消费者并发工作分桶线程数。
     *
     * @param advanceWorkers 线程数
     */
    public void setAdvanceWorkers(int advanceWorkers) {
        this.advanceWorkers = advanceWorkers;
    }

    /**
     * 返回叶子任务消费者最大并发执行线程数。
     *
     * @return 线程数
     */
    public int getTaskWorkers() {
        return taskWorkers;
    }

    /**
     * 设置叶子任务消费者最大并发执行线程数。
     *
     * @param taskWorkers 线程数
     */
    public void setTaskWorkers(int taskWorkers) {
        this.taskWorkers = taskWorkers;
    }

    /**
     * 返回定时配置同步消费者并发分桶线程数。
     *
     * @return 线程数
     */
    public int getCronSyncWorkers() {
        return cronSyncWorkers;
    }

    /**
     * 设置定时配置同步消费者并发分桶线程数。
     *
     * @param cronSyncWorkers 线程数
     */
    public void setCronSyncWorkers(int cronSyncWorkers) {
        this.cronSyncWorkers = cronSyncWorkers;
    }

    /**
     * 返回允许的单节点最大业务执行超时时长（毫秒）。
     *
     * @return 最大任务超时毫秒数
     */
    public long getMaxAllowedTaskTimeoutMillis() {
        return maxAllowedTaskTimeoutMillis;
    }

    /**
     * 设置允许的单节点最大业务执行超时时长（毫秒）。
     *
     * @param maxAllowedTaskTimeoutMillis 最大任务超时毫秒数
     */
    public void setMaxAllowedTaskTimeoutMillis(long maxAllowedTaskTimeoutMillis) {
        this.maxAllowedTaskTimeoutMillis = maxAllowedTaskTimeoutMillis;
    }

    /**
     * 返回叶子任务消费者 ACK 超时时长（毫秒）。
     *
     * @return 任务 ACK 超时毫秒数
     */
    public long getTaskAckTimeoutMillis() {
        return taskAckTimeoutMillis;
    }

    /**
     * 设置叶子任务消费者 ACK 超时时长（毫秒）。
     *
     * @param taskAckTimeoutMillis 任务 ACK 超时毫秒数
     */
    public void setTaskAckTimeoutMillis(long taskAckTimeoutMillis) {
        this.taskAckTimeoutMillis = taskAckTimeoutMillis;
    }

    /**
     * 返回推进消费者 ACK 超时时长（毫秒）。
     *
     * @return 推进 ACK 超时毫秒数
     */
    public long getAdvanceAckTimeoutMillis() {
        return advanceAckTimeoutMillis;
    }

    /**
     * 设置推进消费者 ACK 超时时长（毫秒）。
     *
     * @param advanceAckTimeoutMillis 推进 ACK 超时毫秒数
     */
    public void setAdvanceAckTimeoutMillis(long advanceAckTimeoutMillis) {
        this.advanceAckTimeoutMillis = advanceAckTimeoutMillis;
    }

    /**
     * 返回控制广播消费者 ACK 超时时长（毫秒）。
     *
     * @return 控制 ACK 超时毫秒数
     */
    public long getControlAckTimeoutMillis() {
        return controlAckTimeoutMillis;
    }

    /**
     * 设置控制广播消费者 ACK 超时时长（毫秒）。
     *
     * @param controlAckTimeoutMillis 控制 ACK 超时毫秒数
     */
    public void setControlAckTimeoutMillis(long controlAckTimeoutMillis) {
        this.controlAckTimeoutMillis = controlAckTimeoutMillis;
    }

    /**
     * 返回定时配置同步消费者 ACK 超时时长（毫秒）。
     *
     * @return 定时配置同步 ACK 超时毫秒数
     */
    public long getCronSyncAckTimeoutMillis() {
        return cronSyncAckTimeoutMillis;
    }

    /**
     * 设置定时配置同步消费者 ACK 超时时长（毫秒）。
     *
     * @param cronSyncAckTimeoutMillis 定时配置同步 ACK 超时毫秒数
     */
    public void setCronSyncAckTimeoutMillis(long cronSyncAckTimeoutMillis) {
        this.cronSyncAckTimeoutMillis = cronSyncAckTimeoutMillis;
    }

    /**
     * 返回瞬时异常 NACK 重投延迟（毫秒）。
     *
     * @return 重投延迟毫秒数
     */
    public long getNegativeAckRedeliveryDelayMillis() {
        return negativeAckRedeliveryDelayMillis;
    }

    /**
     * 设置瞬时异常 NACK 重投延迟（毫秒）。
     *
     * @param negativeAckRedeliveryDelayMillis 重投延迟毫秒数
     */
    public void setNegativeAckRedeliveryDelayMillis(long negativeAckRedeliveryDelayMillis) {
        this.negativeAckRedeliveryDelayMillis = negativeAckRedeliveryDelayMillis;
    }

    /**
     * 返回优雅停机排空等待上限（毫秒）。
     *
     * @return 排空等待毫秒数
     */
    public long getShutdownDrainTimeoutMillis() {
        return shutdownDrainTimeoutMillis;
    }

    /**
     * 设置优雅停机排空等待上限（毫秒）。
     *
     * @param shutdownDrainTimeoutMillis 排空等待毫秒数
     */
    public void setShutdownDrainTimeoutMillis(long shutdownDrainTimeoutMillis) {
        this.shutdownDrainTimeoutMillis = shutdownDrainTimeoutMillis;
    }

    /**
     * 返回单企业在本节点允许占用的最大任务并发槽位比例。
     *
     * @return 并发占比上限（取值区间 {@code (0.0, 1.0]}）
     */
    public double getTenantTaskConcurrencyRatio() {
        return tenantTaskConcurrencyRatio;
    }

    /**
     * 设置单企业在本节点允许占用的最大任务并发槽位比例。
     *
     * @param tenantTaskConcurrencyRatio 并发占比上限（取值区间 {@code (0.0, 1.0]}）
     */
    public void setTenantTaskConcurrencyRatio(double tenantTaskConcurrencyRatio) {
        this.tenantTaskConcurrencyRatio = tenantTaskConcurrencyRatio;
    }

    /**
     * 返回单企业槽位超限时的延后重投时长（毫秒）。
     *
     * @return 延后重投毫秒数
     */
    public long getTenantDeferDelayMillis() {
        return tenantDeferDelayMillis;
    }

    /**
     * 设置单企业槽位超限时的延后重投时长（毫秒）。
     *
     * @param tenantDeferDelayMillis 延后重投毫秒数
     */
    public void setTenantDeferDelayMillis(long tenantDeferDelayMillis) {
        this.tenantDeferDelayMillis = tenantDeferDelayMillis;
    }

    /**
     * 返回 C2 空部分索引兜底恢复定时任务的调度间隔（毫秒）。
     *
     * @return 调度间隔毫秒数
     */
    public long getPendingActionRecoveryIntervalMillis() {
        return pendingActionRecoveryIntervalMillis;
    }

    /**
     * 设置 C2 空部分索引兜底恢复定时任务的调度间隔（毫秒）。
     *
     * @param pendingActionRecoveryIntervalMillis 调度间隔毫秒数
     */
    public void setPendingActionRecoveryIntervalMillis(long pendingActionRecoveryIntervalMillis) {
        this.pendingActionRecoveryIntervalMillis = pendingActionRecoveryIntervalMillis;
    }

    /**
     * 返回判定 {@code pending_actions} 滞留的时间阈值（毫秒）。
     *
     * @return 滞留阈值毫秒数
     */
    public long getPendingActionStaleThresholdMillis() {
        return pendingActionStaleThresholdMillis;
    }

    /**
     * 设置判定 {@code pending_actions} 滞留的时间阈值（毫秒）。
     *
     * @param pendingActionStaleThresholdMillis 滞留阈值毫秒数
     */
    public void setPendingActionStaleThresholdMillis(long pendingActionStaleThresholdMillis) {
        this.pendingActionStaleThresholdMillis = pendingActionStaleThresholdMillis;
    }

    /**
     * 返回 Temporal 耐用延迟任务队列名称。
     *
     * @return 任务队列名称
     */
    public String getTemporalTaskQueue() {
        return temporalTaskQueue;
    }

    /**
     * 设置 Temporal 耐用延迟任务队列名称。
     *
     * @param temporalTaskQueue 任务队列名称
     */
    public void setTemporalTaskQueue(String temporalTaskQueue) {
        this.temporalTaskQueue = temporalTaskQueue;
    }

    /**
     * 返回 Temporal 命名空间。
     *
     * @return 命名空间名称
     */
    public String getTemporalNamespace() {
        return temporalNamespace;
    }

    /**
     * 设置 Temporal 命名空间。
     *
     * @param temporalNamespace 命名空间名称
     */
    public void setTemporalNamespace(String temporalNamespace) {
        this.temporalNamespace = temporalNamespace;
    }

    /**
     * 返回生效的 Temporal 连接地址：优先取 {@code flow.runtime.temporal-uri}，未配置时回退至 {@code temporal.uri}。
     *
     * @return Temporal 服务地址；均未配置时返回 {@code null}
     */
    @Nullable
    public String getTemporalUri() {
        if (temporalUri != null && !temporalUri.isBlank()) {
            return temporalUri.trim();
        }
        if (rootTemporalUri != null && !rootTemporalUri.isBlank()) {
            return rootTemporalUri.trim();
        }
        return null;
    }

    /**
     * 设置 {@code flow.runtime.temporal-uri} 连接地址。
     *
     * @param temporalUri Temporal 服务地址；允许为 {@code null}
     */
    public void setTemporalUri(@Nullable String temporalUri) {
        this.temporalUri = temporalUri;
    }

    /**
     * 校验字符串配置项非空且非空白。
     *
     * @param value 配置值
     * @param name 配置项名称
     */
    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    /**
     * 校验正数数值配置项严格大于 0。
     *
     * @param value 配置值
     * @param name 配置项名称
     */
    private static void requirePositive(long value, String name) {
        if (value <= 0L) {
            throw new IllegalArgumentException(name + " must be > 0, actual: " + value);
        }
    }
}
