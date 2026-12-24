package org.flow.runtime.pulsar;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.PulsarClientException;
import org.apache.pulsar.client.api.SchemaSerializationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonProcessingException;

/**
 * Pulsar 强一致同步 ACK 消费者公共底座：统一管理消息拉取循环、背压控制、按 Key 串行分桶或共享池并发、
 * 不可恢复毒丸错识别与同步 ACK、瞬时异常 NACK 退避，以及 {@code ShutdownEvent} 期间的优雅停机排空。
 *
 * @param <T> 消费的消息载体类型
 */
public abstract class FlowPulsarConsumerSupport<T> implements AutoCloseable {
    /** 单次阻塞拉取的轮询超时（毫秒），保障停机信号能在短时间内唤醒拉取循环。 */
    private static final int RECEIVE_POLL_TIMEOUT_MILLIS = 200;

    private static final Logger LOG = LoggerFactory.getLogger(FlowPulsarConsumerSupport.class);

    private AtomicBoolean running = new AtomicBoolean(false);
    private volatile Consumer<T> activeConsumer;
    private volatile Thread receiverThread;
    private volatile List<ExecutorService> keyedBuckets;
    private volatile ExecutorService sharedPool;
    private volatile Semaphore inFlightPermits;

    /**
     * 返回消费者可读标识名（用于线程命名与日志追踪）。
     *
     * @return 消费者名称
     */
    protected abstract String consumerName();

    /**
     * 创建并订阅底层原生 Pulsar {@link Consumer}。
     *
     * @return 已成功订阅的消费者句柄
     * @throws PulsarClientException 当底层订阅创建失败时抛出
     */
    protected abstract Consumer<T> subscribeConsumer() throws PulsarClientException;

    /**
     * 返回本消费者工作线程数。
     *
     * @return 工作线程数（必须大于等于 1）
     */
    protected abstract int workerCount();

    /**
     * 返回是否按消息 Key 分桶串行执行（适用于 {@code Key_Shared} 保证同实例或同流程事件严格保序）。
     *
     * @return {@code true} 表示按 Key 分桶串行；{@code false} 表示共享并发池执行
     */
    protected abstract boolean orderedByKey();

    /**
     * 返回停机时是否需要显式退订（仅每 Pod 独立 {@code Exclusive} 控制消费者返回 {@code true}）。
     *
     * @return 停机前执行 {@link Consumer#unsubscribe()} 时返回 {@code true}
     */
    protected boolean unsubscribeOnStop() {
        return false;
    }

    /**
     * 返回优雅停机等待在途处理排空的超时上限（毫秒）。
     *
     * @return 停机排空超时毫秒数
     */
    protected abstract long shutdownDrainTimeoutMillis();

    /**
     * 处理单条已解码的消息载荷。正常返回后由底座或自定义分支完成同步 ACK；
     * 抛出永久毒丸异常时同步 ACK 防阻塞，抛出瞬时异常时 NACK 退避重投。
     *
     * @param consumer 当前消费者实例
     * @param message 原始 Pulsar 消息
     * @param payload 已反序列化的业务事件载体
     * @throws Exception 当处理过程发生异常时抛出
     */
    protected abstract void processPayload(Consumer<T> consumer, Message<T> message, T payload) throws Exception;

    /**
     * 启动底层订阅、工作线程与消息拉取循环；重复调用幂等忽略。
     */
    public synchronized void start() {
        if (running.get()) {
            return;
        }
        try {
            Consumer<T> consumer = subscribeConsumer();
            this.activeConsumer = consumer;
            int workers = Math.max(1, workerCount());
            this.inFlightPermits = new Semaphore(workers);
            if (orderedByKey()) {
                List<ExecutorService> buckets = new ArrayList<>(workers);
                for (int i = 0; i < workers; i++) {
                    String threadName = consumerName() + "-bucket-" + i;
                    buckets.add(Executors.newSingleThreadExecutor(namedDaemonFactory(threadName)));
                }
                this.keyedBuckets = buckets;
                this.sharedPool = null;
            } else if (workers == 1) {
                this.sharedPool = Executors.newSingleThreadExecutor(namedDaemonFactory(consumerName() + "-worker-0"));
                this.keyedBuckets = null;
            } else {
                AtomicInteger counter = new AtomicInteger(0);
                this.sharedPool = Executors.newFixedThreadPool(
                    workers,
                    runnable -> {
                        Thread thread = new Thread(runnable, consumerName() + "-worker-" + counter.getAndIncrement());
                        thread.setDaemon(true);
                        return thread;
                    }
                );
                this.keyedBuckets = null;
            }

            running.set(true);
            Thread poller = new Thread(this::receiveLoop, consumerName() + "-poller");
            poller.setDaemon(true);
            this.receiverThread = poller;
            poller.start();
            LOG.info("Started Pulsar consumer '{}' with {} worker(s)", consumerName(), workers);
        } catch (PulsarClientException e) {
            closeResourcesQuietly();
            throw new IllegalStateException("Failed to start Pulsar consumer " + consumerName(), e);
        }
    }

    /**
     * 优雅停止消费者：先暂停拉取并结束接收循环，再等待在途任务排空与 ACK 完成，
     * 最后按需退订并关闭底层 Pulsar 消费者连接。
     */
    public synchronized void stop() {
        if (!running.compareAndSet(true, false) && activeConsumer == null) {
            return;
        }
        Consumer<T> consumer = this.activeConsumer;
        if (consumer != null) {
            try {
                consumer.pause();
            } catch (RuntimeException e) {
                LOG.debug("Failed to pause consumer '{}': {}", consumerName(), e.getMessage());
            }
        }

        Thread poller = this.receiverThread;
        if (poller != null) {
            poller.interrupt();
            try {
                poller.join(Math.min(2_000L, Math.max(500L, shutdownDrainTimeoutMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            this.receiverThread = null;
        }

        drainWorkers(shutdownDrainTimeoutMillis());
        closeConsumer(consumer);
        this.activeConsumer = null;
        LOG.info("Stopped Pulsar consumer '{}'", consumerName());
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void close() {
        stop();
    }

    /**
     * 返回消费者当前是否处于运行中状态。
     *
     * @return 运行中返回 {@code true}
     */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * 处理单条接收到的原始 Pulsar 消息（含安全解码、毒丸拦截同步 ACK、瞬时异常 NACK）；
     * 该方法同时作为纯内存单元测试的直接入口，便于精确验证 ACK/NACK 语义。
     *
     * @param consumer 当前消费者实例；不能为 {@code null}
     * @param message 原始消息；不能为 {@code null}
     */
    public void handleMessage(Consumer<T> consumer, Message<T> message) {
        Objects.requireNonNull(consumer, "consumer must not be null");
        Objects.requireNonNull(message, "message must not be null");

        T payload;
        try {
            payload = message.getValue();
        } catch (RuntimeException decodeError) {
            LOG.error(
                "Poison message failed deserialization on consumer '{}', msgId={}, key={}; acknowledging to prevent head-of-line blocking",
                consumerName(),
                message.getMessageId(),
                message.getKey(),
                decodeError
            );
            acknowledgeSync(consumer, message);
            return;
        }

        if (payload == null) {
            LOG.error(
                "Poison null payload on consumer '{}', msgId={}, key={}; acknowledging to prevent head-of-line blocking",
                consumerName(),
                message.getMessageId(),
                message.getKey()
            );
            acknowledgeSync(consumer, message);
            return;
        }

        try {
            processPayload(consumer, message, payload);
            acknowledgeSync(consumer, message);
        } catch (Throwable error) {
            if (isPermanentPoisonError(error)) {
                LOG.error(
                    "Permanent poison error on consumer '{}', msgId={}, key={}; acknowledging to prevent head-of-line blocking",
                    consumerName(),
                    message.getMessageId(),
                    message.getKey(),
                    error
                );
                acknowledgeSync(consumer, message);
            } else {
                LOG.warn(
                    "Transient error on consumer '{}', msgId={}, key={}; negative-acknowledging for redelivery",
                    consumerName(),
                    message.getMessageId(),
                    message.getKey(),
                    error
                );
                consumer.negativeAcknowledge(message);
            }
        }
    }

    /**
     * 同步向 Pulsar Broker 确认单条消息；失败时记录告警供 Broker 按 {@code ackTimeout} 兜底。
     *
     * @param consumer 消费者句柄
     * @param message 待确认消息
     */
    protected void acknowledgeSync(Consumer<T> consumer, Message<T> message) {
        try {
            consumer.acknowledge(message);
        } catch (PulsarClientException e) {
            LOG.warn(
                "Synchronous acknowledge failed on consumer '{}', msgId={}: {}",
                consumerName(),
                message.getMessageId(),
                e.getMessage()
            );
        }
    }

    /**
     * 判断异常是否属于不可恢复的永久毒丸错：严格限定为反序列化或消息体结构损坏异常
     * （{@link SchemaSerializationException}、Jackson 2 {@link JsonProcessingException}
     * 与 Jackson 3 {@code tools.jackson.core.JacksonException}），
     * 绝不将业务运行期意外抛出的 {@link NullPointerException} 或 {@link IllegalArgumentException} 静默 ACK 吞掉。
     *
     * @param error 捕获到的异常
     * @return 属于永久毒丸错返回 {@code true}，否则视为可重投异常返回 {@code false}
     */
    protected boolean isPermanentPoisonError(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth < 8) {
            if (cursor instanceof SchemaSerializationException
                || cursor instanceof JsonProcessingException
                || isJackson3DeserializationException(cursor)) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    /**
     * 兼容识别 {@code paas-pulsar} {@code JacksonSchema} 底层 Jackson 3 抛出的反序列化与协议解析异常。
     *
     * @param error 待判定的异常节点
     * @return 属于 Jackson 3 解析/绑定异常时返回 {@code true}
     */
    private static boolean isJackson3DeserializationException(Throwable error) {
        Class<?> cursor = error.getClass();
        while (cursor != null && cursor != Object.class) {
            String className = cursor.getName();
            if ("tools.jackson.core.JacksonException".equals(className)
                || "tools.jackson.databind.DatabindException".equals(className)) {
                return true;
            }
            cursor = cursor.getSuperclass();
        }
        return false;
    }

    /**
     * 持续拉取消息并在获取背压许可后投递到对应工作线程执行。
     */
    private void receiveLoop() {
        while (running.get()) {
            Consumer<T> consumer = this.activeConsumer;
            if (consumer == null) {
                break;
            }
            try {
                if (!inFlightPermits.tryAcquire(RECEIVE_POLL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                    continue;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }

            Message<T> message;
            try {
                message = consumer.receive(RECEIVE_POLL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (PulsarClientException e) {
                inFlightPermits.release();
                if (!running.get()) {
                    break;
                }
                LOG.warn("Receive failed on consumer '{}': {}", consumerName(), e.getMessage());
                sleepQuietly(RECEIVE_POLL_TIMEOUT_MILLIS);
                continue;
            } catch (RuntimeException e) {
                inFlightPermits.release();
                if (!running.get()) {
                    break;
                }
                LOG.warn("Unexpected receive runtime error on consumer '{}': {}", consumerName(), e.getMessage());
                sleepQuietly(RECEIVE_POLL_TIMEOUT_MILLIS);
                continue;
            }

            if (message == null) {
                inFlightPermits.release();
                continue;
            }

            dispatchToWorker(consumer, message);
        }
    }

    /**
     * 将拉取到的单条消息提交给目标分桶或共享线程池执行，并在完成时释放背压许可。
     *
     * @param consumer 消费者句柄
     * @param message 待处理消息
     */
    private void dispatchToWorker(Consumer<T> consumer, Message<T> message) {
        ExecutorService executor = selectExecutor(message);
        try {
            executor.execute(() -> {
                try {
                    handleMessage(consumer, message);
                } finally {
                    inFlightPermits.release();
                }
            });
        } catch (RuntimeException rejected) {
            inFlightPermits.release();
            consumer.negativeAcknowledge(message);
        }
    }

    /**
     * 按消费者策略选择执行器：保序模式下按消息 Key 取模映射到固定单线程桶。
     *
     * @param message 待路由消息
     * @return 目标执行器
     */
    private ExecutorService selectExecutor(Message<T> message) {
        List<ExecutorService> buckets = this.keyedBuckets;
        if (buckets != null && !buckets.isEmpty()) {
            String key = message.getKey();
            int hash = key == null ? 0 : key.hashCode();
            int index = Math.floorMod(hash, buckets.size());
            return buckets.get(index);
        }
        return this.sharedPool;
    }

    /**
     * 优雅关闭全部工作线程并等待在途消息处理与 ACK 排空。
     *
     * @param timeoutMillis 最大排空等待时长（毫秒）
     */
    private void drainWorkers(long timeoutMillis) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(100L, timeoutMillis));
        List<ExecutorService> executors = new ArrayList<>();
        if (keyedBuckets != null) {
            executors.addAll(keyedBuckets);
            keyedBuckets = null;
        }
        if (sharedPool != null) {
            executors.add(sharedPool);
            sharedPool = null;
        }
        for (ExecutorService executor : executors) {
            executor.shutdown();
        }
        for (ExecutorService executor : executors) {
            long remainingNanos = Math.max(1L, deadlineNanos - System.nanoTime());
            try {
                if (!executor.awaitTermination(remainingNanos, TimeUnit.NANOSECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 按需退订并关闭底层 Pulsar 消费者句柄。
     *
     * @param consumer 待关闭消费者；允许为 {@code null}
     */
    private void closeConsumer(Consumer<T> consumer) {
        if (consumer == null) {
            return;
        }
        if (unsubscribeOnStop()) {
            try {
                consumer.unsubscribe();
            } catch (PulsarClientException | RuntimeException e) {
                LOG.warn("Failed to unsubscribe consumer '{}': {}", consumerName(), e.getMessage());
            }
        }
        try {
            consumer.close();
        } catch (PulsarClientException | RuntimeException e) {
            LOG.warn("Failed to close consumer '{}': {}", consumerName(), e.getMessage());
        }
    }

    /**
     * 启动异常时清理已分配资源。
     */
    private void closeResourcesQuietly() {
        running.set(false);
        drainWorkers(1_000L);
        closeConsumer(activeConsumer);
        activeConsumer = null;
    }

    /**
     * 构造具名守护线程工厂。
     *
     * @param name 线程名称
     * @return 线程工厂实例
     */
    private static ThreadFactory namedDaemonFactory(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /**
     * 安静休眠指定毫秒，响应中断信号。
     *
     * @param millis 休眠时长（毫秒）
     */
    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
