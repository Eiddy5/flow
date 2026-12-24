package org.flow.scheduler;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.flow.core.metrics.MetricRegistry;
import org.flow.core.scheduler.events.TriggerEvent;
import org.flow.scheduler.internals.SchedulingLoopCircuitBreaker;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;

/**
 * The scheduling loop is responsible for periodically invoking the {@link TriggerScheduler#onSchedule} method
 * (once every second) and for processing any queued trigger events.
 */
public class TriggerSchedulingLoop implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(TriggerSchedulingLoop.class);

    private static final long SCHEDULE_INTERVAL_MILLIS = Duration.ofSeconds(1).toMillis();
    // Trigger work overrunning the interval has already cost a scheduling slot, so only jitter is tolerated.
    private static final long MAX_CYCLE_WORK_MILLIS = SCHEDULE_INTERVAL_MILLIS + (SCHEDULE_INTERVAL_MILLIS / 10);

    private final int schedulingLoopId;
    private final TriggerScheduler triggerScheduler;
    private final Clock clock;

    // Queue
    private final BlockingQueue<CompletableTriggerEvent> triggerEventQueue = new LinkedBlockingQueue<>();
    private final ReentrantLock triggerEventQueueLock = new ReentrantLock();
    private final Condition notEmptyTriggerEventQueue = triggerEventQueueLock.newCondition();

    // Services
    private final TriggerEventHandler triggerEventHandler;

    // Threading
    private volatile Thread thread;
    private final AtomicBoolean initialized = new AtomicBoolean(false);

    private final AtomicReference<State> state = new AtomicReference<>(State.STARTING);
    private volatile CountDownLatch started = new CountDownLatch(1);
    private volatile CountDownLatch stopped = new CountDownLatch(1);

    // Pause & Resume
    private final AtomicBoolean paused = new AtomicBoolean(false);
    private final ReentrantLock pauseLock = new ReentrantLock();
    private final Condition unpaused = pauseLock.newCondition();

    // Backoff & Circuit Breaker
    private ReentrantLock backoffLock = new ReentrantLock();
    private Condition backoffControlSignal = backoffLock.newCondition();
    private SchedulingLoopCircuitBreaker circuitBreaker;

    private final BlockingQueue<Runnable> internalLoopCallables = new LinkedBlockingQueue<>();

    private volatile Set<Integer> assignments = Set.of();

    // Metrics
    private final Timer metricEventLoopTickTimer;
    private final Timer metricEventLoopProcessTimer;
    private final Counter metricEventLoopEventCounter;
    private Counter metricEventLoopErrorCounter;
    private AtomicInteger metricEventLoopCircuitOpen;

    /**
     * 创建新的 {@link TriggerSchedulingLoop} 实例，并初始化异常退避与熔断状态机及监控指标。
     *
     * @param schedulingLoopId 调度循环编号
     * @param triggerScheduler 触发器调度执行服务；不能为 {@code null}
     * @param triggerEventHandler 触发器事件处理器；不能为 {@code null}
     * @param metricRegistry 指标注册表；不能为 {@code null}
     * @param clock 调度循环使用的时钟；不能为 {@code null}
     * @param circuitConfiguration 异常退避与熔断降频配置；为 {@code null} 时使用默认配置
     * @param circuitOpenState 供熔断状态 Gauge 读取的线程安全状态容器（0 为未熔断，1 为熔断中）；不能为 {@code null}
     * @throws NullPointerException 当 {@code circuitOpenState} 为 {@code null} 时抛出
     */
    public TriggerSchedulingLoop(int schedulingLoopId,
        TriggerScheduler triggerScheduler,
        TriggerEventHandler triggerEventHandler,
        MetricRegistry metricRegistry,
        Clock clock,
        TriggerSchedulingLoopCircuitConfiguration circuitConfiguration,
        AtomicInteger circuitOpenState) {
        this.schedulingLoopId = schedulingLoopId;
        this.triggerScheduler = triggerScheduler;
        this.triggerEventHandler = triggerEventHandler;
        this.clock = clock;
        TriggerSchedulingLoopCircuitConfiguration resolvedConfig = circuitConfiguration == null
            ? TriggerSchedulingLoopCircuitConfiguration.defaults()
            : circuitConfiguration;
        this.circuitBreaker = new SchedulingLoopCircuitBreaker(resolvedConfig);
        this.metricEventLoopCircuitOpen = Objects.requireNonNull(circuitOpenState, "circuitOpenState must not be null");
        this.metricEventLoopCircuitOpen.set(0);

        String[] tags = { "thread-id", String.valueOf(schedulingLoopId) };
        this.metricEventLoopTickTimer = metricRegistry
            .timer(MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_TICK_DURATION, MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_TICK_DURATION_DESCRIPTION, tags);
        this.metricEventLoopEventCounter = metricRegistry
            .counter(MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_EVENT_RECEIVED_TOTAL, MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_EVENT_RECEIVED_TOTAL_DESCRIPTION, tags);
        this.metricEventLoopProcessTimer = metricRegistry
            .timer(MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_EVENT_PROCESS_DURATION, MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_EVENT_PROCESS_DURATION_DESCRIPTION, tags);
        this.metricEventLoopErrorCounter = metricRegistry
            .counter(MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_ERROR_TOTAL, MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_ERROR_TOTAL_DESCRIPTION, tags);
        metricRegistry.gauge(
            MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_CIRCUIT_OPEN,
            MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_CIRCUIT_OPEN_DESCRIPTION,
            this.metricEventLoopCircuitOpen,
            tags
        );
    }

    /**
     * Gets the identifier of this event-loop.
     *
     * @return the int identifier.
     */
    public int id() {
        return this.schedulingLoopId;
    }

    /**
     * {@inheritDoc}
     **/
    @Override
    public void run() {
        State previous = state.getAndUpdate(current -> current == State.STARTING ? State.RUNNING : current);
        if (State.RUNNING == previous) {
            throw new IllegalStateException("Already running");
        }
        if (State.STARTING != previous) {
            // stop() already ran: release whoever waits on the latches, and never enter the loop.
            started.countDown();
            stopped.countDown();
            return;
        }

        this.thread = Thread.currentThread();
        // Signal that this loop has actually started, so that a stop() request issued right after
        // submission cannot race startup and be silently dropped (see awaitStarted/stop).
        this.started.countDown();
        Instant nextScheduleTime = clock.instant();
        // An evaluation that follows an initialization re-reads the whole trigger set on a cold path, so its
        // duration says nothing about whether this loop can keep up.
        boolean coldEvaluation = true;
        try {
            while (isRunning()) {
                long start = System.nanoTime();
                try {
                    waitIfPaused();

                    // Check if the loop was stopped while being paused
                    if (!isRunning()) {
                        continue;
                    }

                    // Check whether vNodes are available for this event-loop
                    // The list of vNodes assignments can be empty if:
                    // 1. This scheduler is starting
                    // 2. The vNode assignments was cleared/revoked
                    if (assignments.isEmpty()) {
                        doOnEndLoop();
                        if (assignments.isEmpty()) {
                            // Small busy-loop - assignment is expected to complete in a few milliseconds.
                            Thread.sleep(Duration.ofMillis(50));
                        }
                        continue;
                    }

                    if (!initialized.get()) {
                        triggerScheduler.onStart(clock, clock.instant(), assignments);
                        initialized.set(true);
                        // setAssignments() resets `initialized`, so a rebalance goes through here too.
                        coldEvaluation = true;
                    }

                    // Only the trigger work is measured: a pause, the initialization above and the end-loop
                    // actions below are not the load this loop is sized for.
                    long workStart = System.nanoTime();

                    // Process all received triggers events for current assignments.
                    int processedEvents = processTriggerEvents();

                    // Sampled after the initialization and the event drain, either of which can take seconds:
                    // this instant is the eligibility cut-off, the schedule date of the executions created from
                    // it, and the left bound of scheduler.evaluation.loop.duration.
                    Instant now = clock.instant();

                    // Check whether triggers should be scheduled
                    int evaluatedTriggers = 0;
                    boolean evaluated = !now.isBefore(nextScheduleTime);
                    if (evaluated) {
                        evaluatedTriggers = triggerScheduler.onSchedule(clock, now, assignments);
                        // Move to the first slot after `now`: the slots in between are not replayed, since the
                        // evaluation above already served their triggers, but the one-second grid is kept so
                        // that the schedule dates never drift.
                        long slots = (now.toEpochMilli() - nextScheduleTime.toEpochMilli()) / SCHEDULE_INTERVAL_MILLIS + 1;
                        nextScheduleTime = nextScheduleTime.plusMillis(SCHEDULE_INTERVAL_MILLIS * slots);
                        Optional<SchedulingLoopCircuitBreaker.RecoverySummary> recovery = circuitBreaker.recordSuccess(clock.instant());
                        if (recovery.isPresent()) {
                            metricEventLoopCircuitOpen.set(0);
                            coldEvaluation = true;
                            logRecovery(recovery.get());
                        }
                    }

                    long workMillis = (System.nanoTime() - workStart) / 1_000_000;
                    if (workMillis > MAX_CYCLE_WORK_MILLIS && !coldEvaluation) {
                        LOG.warn(
                            "Scheduling loop {} cannot keep up with its trigger load: one cycle spent {}ms processing {} trigger event(s) and evaluating {} trigger(s).",
                            schedulingLoopId,
                            workMillis,
                            processedEvents,
                            evaluatedTriggers
                        );
                    }
                    coldEvaluation &= !evaluated;

                    // Execute end-loop actions
                    doOnEndLoop();

                    // May wait before next iteration
                    long waitMillis = Math.max(0, nextScheduleTime.toEpochMilli() - clock.instant().toEpochMilli());
                    if (waitMillis > 0) {
                        waitForNextIterationOrNewEvent(Duration.ofMillis(waitMillis));
                    }

                } catch (InterruptedException e) {
                    handleInterrupted();
                } catch (Exception e) {
                    handleLoopException(e);
                } finally {
                    long end = System.nanoTime();
                    metricEventLoopTickTimer.record(end - start, TimeUnit.NANOSECONDS);
                }
            }
        } finally {
            metricEventLoopCircuitOpen.set(0);
            stopped.countDown();
            LOG.info("[{}-{}] stopped", getClass().getSimpleName(), schedulingLoopId);
        }
    }

    /**
     * 处理调度循环线程被中断的场景，恢复线程中断标志并将循环状态置为停止。
     */
    private void handleInterrupted() {
        Thread.currentThread().interrupt();
        LOG.warn("Interrupted while waiting in scheduling loop. Stopping.");
        state.compareAndSet(State.RUNNING, State.STOPPED);
    }

    /**
     * 处理调度循环单轮执行中捕获的未预期异常：更新错误与熔断指标、按降频策略记录日志，
     * 并在循环仍在运行期间进入可响应控制指令的退避等待。
     *
     * @param error 本轮捕获到的异常实例；不能为 {@code null}
     */
    private void handleLoopException(Exception error) {
        if (metricEventLoopErrorCounter != null) {
            metricEventLoopErrorCounter.increment();
        }
        SchedulingLoopCircuitBreaker.FailureDecision decision = circuitBreaker.recordFailure(clock.instant(), error);
        metricEventLoopCircuitOpen.set(decision.isCircuitOpen() ? 1 : 0);
        logFailure(decision, error);

        if (!isRunning()) {
            return;
        }

        try {
            waitForBackoff(decision.delayMillis());
        } catch (InterruptedException ie) {
            handleInterrupted();
        }
    }

    /**
     * 根据状态机返回的日志决策输出错误日志、熔断开启日志或降级为调试日志。
     *
     * @param decision 本次失败的状态与日志决策；不能为 {@code null}
     * @param error 本次捕获到的异常实例；不能为 {@code null}
     */
    private void logFailure(SchedulingLoopCircuitBreaker.FailureDecision decision, Exception error) {
        switch (decision.logAction()) {
            case LOG_CIRCUIT_OPENED -> LOG.error(
                "Scheduling loop {} circuit opened after {} consecutive failure(s) ({} error(s) suppressed since last log); throttling probe interval to {}ms.",
                schedulingLoopId,
                decision.consecutiveFailures(),
                decision.suppressedErrors(),
                decision.delayMillis(),
                error
            );
            case LOG_ERROR -> LOG.error(
                "Error in scheduling loop {} (state={}, consecutiveFailures={}, suppressedErrors={}, nextBackoff={}ms).",
                schedulingLoopId,
                decision.state(),
                decision.consecutiveFailures(),
                decision.suppressedErrors(),
                decision.delayMillis(),
                error
            );
            case SUPPRESS -> LOG.debug(
                "Suppressing repeated error in scheduling loop {} (state={}, consecutiveFailures={}, suppressedErrors={}, nextBackoff={}ms): {}",
                schedulingLoopId,
                decision.state(),
                decision.consecutiveFailures(),
                decision.suppressedErrors(),
                decision.delayMillis(),
                error.getMessage()
            );
        }
    }

    /**
     * 输出调度循环从异常退避或熔断降频状态恢复正常的摘要日志。
     *
     * @param summary 故障恢复统计摘要；不能为 {@code null}
     */
    private void logRecovery(SchedulingLoopCircuitBreaker.RecoverySummary summary) {
        LOG.info(
            "Scheduling loop {} recovered from {} state after {} failure(s) ({} log(s) suppressed) over {}ms.",
            schedulingLoopId,
            summary.previousState(),
            summary.totalFailures(),
            summary.suppressedErrors(),
            summary.outageDurationMillis()
        );
    }

    /**
     * 在异常退避或熔断冷却窗口内等待指定毫秒数。等待期间优先响应 {@link #doOnEndLoop(Runnable)} 控制回调、
     * {@link #pause()} 与 {@link #stop()}，但不被普通触发器事件提前打断，以防止高频事件穿透退避保护。
     *
     * @param delayMillis 需等待的退避毫秒数；小于等于 0 时仅消费已排队的循环结束回调后立即返回
     * @throws InterruptedException 当等待期间线程被中断时抛出
     */
    private void waitForBackoff(long delayMillis) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, delayMillis));
        while (isRunning()) {
            doOnEndLoop();
            waitIfPaused();
            if (!isRunning() || assignments.isEmpty()) {
                return;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                return;
            }
            backoffLock.lock();
            try {
                if (!internalLoopCallables.isEmpty() || paused.get() || !isRunning() || assignments.isEmpty()) {
                    continue;
                }
                backoffControlSignal.awaitNanos(remainingNanos);
            } finally {
                backoffLock.unlock();
            }
        }
    }

    /**
     * 唤醒当前处于异常退避等待中的调度循环线程，以便立即处理控制指令或生命周期切换。
     */
    private void signalBackoffControl() {
        backoffLock.lock();
        try {
            backoffControlSignal.signalAll();
        } finally {
            backoffLock.unlock();
        }
    }

    private void waitForNextIterationOrNewEvent(final Duration duration) throws InterruptedException {
        if (triggerEventQueue.isEmpty()) {
            triggerEventQueueLock.lock();
            try {
                if (triggerEventQueue.isEmpty()) {
                    notEmptyTriggerEventQueue.await(duration.toMillis(), TimeUnit.MILLISECONDS);
                }
            } finally {
                triggerEventQueueLock.unlock();
            }
        }
    }

    /**
     * 重置调度循环的生命周期闩锁与熔断退避状态，以便在循环停止后安全重新提交运行。
     * 仅允许在循环未运行时调用。
     */
    public void prepareForStart() {
        this.started = new CountDownLatch(1);
        this.stopped = new CountDownLatch(1);
        this.state.set(State.STARTING);
        this.circuitBreaker.reset();
        this.metricEventLoopCircuitOpen.set(0);
    }

    /**
     * Blocks until this loop has actually started running, or the timeout elapses.
     *
     * @param timeout the maximum time to wait.
     */
    public void awaitStarted(final Duration timeout) {
        try {
            if (!started.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warn("Timeout while waiting for scheduling loop {} to start", schedulingLoopId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Stops this loop.
     * <p>
     * This method blocks until the current processing loop is completed.
     */
    public void stop() {
        State previous = state.getAndSet(State.STOPPED);

        if (State.STARTING == previous) {
            // No thread to interrupt yet: the pending run() will see STOPPED and decline to start.
            started.countDown();
            stopped.countDown();
            return;
        }

        if (State.RUNNING != previous) {
            LOG.debug("[{}] stop() called but not running", getClass().getSimpleName());
            return;
        }

        resume(); // In case it's paused and blocked
        signalBackoffControl(); // In case it's waiting in backoff

        Thread runner = this.thread;
        if (runner != null) {
            runner.interrupt();
        }

        // Awaited even with no thread to interrupt: the loop exits on the state change, not the interrupt.
        try {
            if (!stopped.await(5, TimeUnit.SECONDS)) {
                LOG.warn("Timeout while waiting for scheduling loop {} to complete", schedulingLoopId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void waitIfPaused() throws InterruptedException {
        if (!paused.get()) {
            return; // return immediately
        }
        pauseLock.lock();
        try {
            while (paused.get() && isRunning()) {
                LOG.info("Paused. Waiting for scheduling loop to resume");
                unpaused.await(); // Wait until resume() signals
                LOG.info("Resumed");
            }
        } finally {
            pauseLock.unlock();
        }
    }

    /**
     * Gets the current assignment for this event loop.
     *
     * @return the assignments.
     */
    public Set<Integer> assignments() {
        return assignments;
    }

    /**
     * 更新当前调度循环负责的虚拟节点集合并重置初始化标记；若新集合为空，同时唤醒可能处于退避等待中的循环。
     *
     * @param assignments 新的虚拟节点编号集合；为 {@code null} 时按空集合处理
     */
    public void setAssignments(final Set<Integer> assignments) {
        this.assignments = assignments == null ? Set.of() : Set.copyOf(assignments);
        this.initialized.set(false);
        if (this.assignments.isEmpty()) {
            signalBackoffControl();
        }
    }

    /**
     * 暂停当前调度循环；若循环正处于异常退避等待，会立即唤醒以进入暂停阻塞状态。
     */
    public void pause() {
        pauseLock.lock();
        try {
            paused.set(true);
        } finally {
            pauseLock.unlock();
        }
        signalBackoffControl();
    }

    /**
     * 注册一个在当前或下一轮循环结束（或退避控制点）执行的回调任务，并立即唤醒处于退避等待的循环。
     *
     * @param action 待执行的回调动作；不能为 {@code null}
     * @return 回调执行完成后兑现的 {@link CompletableFuture}
     */
    public CompletableFuture<Void> doOnEndLoop(final Runnable action) {
        final CompletableFuture<Void> future = new CompletableFuture<>();
        internalLoopCallables.add(() ->
        {
            try {
                action.run();
                future.complete(null);
            } catch (Exception e) {
                future.completeExceptionally(e);
            }
        });
        signalBackoffControl();
        return future;
    }

    /**
     * Resumes this event-loop instance if currently paused.
     */
    public void resume() {
        pauseLock.lock();
        try {
            if (paused.compareAndSet(true, false)) {
                unpaused.signalAll();
            }
        } finally {
            pauseLock.unlock();
        }
    }

    /**
     *
     * @param events The trigger events.
     */
    public CompletableFuture<Void> addTriggerEvents(int vNode, List<TriggerEvent> events) {
        List<CompletableFuture<Void>> futures = events.stream().map(event -> addTriggerEvent(vNode, event)).toList();
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0]));
    }

    /**
     *
     * @param event The trigger event.
     */
    public CompletableFuture<Void> addTriggerEvent(int vNode, TriggerEvent event) {
        CompletableTriggerEvent completable = new CompletableTriggerEvent(event, vNode);
        this.metricEventLoopEventCounter.increment();
        this.triggerEventQueue.add(completable);
        this.triggerEventQueueLock.lock();
        try {
            notEmptyTriggerEventQueue.signal(); // wake up waiting loop if needed
        } finally {
            triggerEventQueueLock.unlock();
        }
        return completable;
    }

    /**
     * Processes all trigger events currently queued by this scheduling loop.
     *
     * @return the number of events processed.
     */
    public int processTriggerEvents() {
        List<CompletableTriggerEvent> drained = new ArrayList<>();
        triggerEventQueue.drainTo(drained);
        drained.forEach(item ->
        {
            metricEventLoopProcessTimer.record(() ->
            {
                try {
                    triggerEventHandler.handle(clock, item.vnode(), item.event());
                } catch (Exception e) {
                    LOG.warn("Error handling trigger event [uid={}, type={}]", item.event().uid(), item.event().type(), e);
                } finally {
                    // always complete the future successfully
                    item.complete(null);
                }
            });
        });
        return drained.size();
    }

    private void doOnEndLoop() {
        List<Runnable> drained = new ArrayList<>();
        internalLoopCallables.drainTo(drained);

        for (Runnable runnable : drained) {
            runnable.run();
        }
    }

    /**
     * Checks whether this scheduling-loop is running.
     *
     * @return {@code true} if running.
     */
    public boolean isRunning() {
        return State.RUNNING == state.get();
    }

    /**
     * 判断当前调度循环是否处于熔断降频打开状态。
     *
     * @return 当前处于熔断打开态时返回 {@code true}，否则返回 {@code false}
     */
    public boolean isCircuitOpen() {
        return metricEventLoopCircuitOpen.get() == 1;
    }

    private enum State {
        STARTING,
        RUNNING,
        STOPPED
    }

    /**
     * Wraps a {@link TriggerEvent} with the associated Virtual Node (vNodes).
     */
    public static class CompletableTriggerEvent extends CompletableFuture<Void> {

        private final TriggerEvent event;
        private final Integer vnode;

        public CompletableTriggerEvent(TriggerEvent event, Integer vnode) {
            this.event = Objects.requireNonNull(event, "event must not be null");
            this.vnode = Objects.requireNonNull(vnode, "vnode must not be null");
        }

        public TriggerEvent event() {
            return event;
        }

        public Integer vnode() {
            return vnode;
        }
    }
}
