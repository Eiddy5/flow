package org.flow.scheduler;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;

import org.flow.core.metrics.MetricConfig;
import org.flow.core.metrics.MetricRegistry;
import org.flow.core.scheduler.events.TriggerEvent;
import org.flow.core.utils.Await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.noop.NoopTimer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.assertj.core.api.AssertionsForInterfaceTypes.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class TriggerSchedulingLoopTest {

    private TriggerScheduler triggerScheduler;
    private TriggerEventHandler triggerEventHandler;
    private Clock clock;

    @BeforeEach
    void setUp() {
        triggerScheduler = mock(TriggerScheduler.class);
        triggerEventHandler = mock(TriggerEventHandler.class);
        clock = Clock.systemUTC();
    }

    /**
     * 使用默认退避熔断配置与 Mock 指标注册表创建测试用调度循环实例。
     *
     * @return 新建的 {@link TriggerSchedulingLoop} 实例
     */
    TriggerSchedulingLoop createLoop() {
        return createLoop(TriggerSchedulingLoopCircuitConfiguration.defaults());
    }

    /**
     * 使用指定退避熔断配置与 Mock 指标注册表创建测试用调度循环实例。
     *
     * @param circuitConfiguration 退避与熔断配置；不能为 {@code null}
     * @return 新建的 {@link TriggerSchedulingLoop} 实例
     */
    TriggerSchedulingLoop createLoop(TriggerSchedulingLoopCircuitConfiguration circuitConfiguration) {
        MetricRegistry mkMetricRegistry = mock(MetricRegistry.class);
        Mockito.when(mkMetricRegistry.timer(anyString(), anyString(), anyString(), anyString())).thenReturn(new NoopTimer(mock(Meter.Id.class)));
        Mockito.when(mkMetricRegistry.counter(anyString(), anyString(), anyString(), anyString())).thenReturn(mock(Counter.class));
        return new TriggerSchedulingLoop(
            1,
            triggerScheduler,
            triggerEventHandler,
            mkMetricRegistry,
            clock,
            circuitConfiguration,
            new AtomicInteger(0)
        );
    }

    /**
     * 创建基于内存 {@link SimpleMeterRegistry} 的真实指标注册表，用于验证错误计数与熔断状态 Gauge。
     *
     * @return 绑定 {@link SimpleMeterRegistry} 的 {@link MetricRegistry}
     */
    private MetricRegistry createRealMetricRegistry() {
        return new MetricRegistry(new SimpleMeterRegistry(), new MetricConfig());
    }

    @Test
    void shouldSetAssignmentsWhenSetAssignmentsGivenNewAssignments() {
        // GIVEN
        TriggerSchedulingLoop loop = createLoop();

        // WHEN
        loop.setAssignments(Set.of(1, 2, 3));

        // THEN
        assertThat(loop.assignments()).containsExactlyInAnyOrder(1, 2, 3);
    }

    @Test
    void shouldPauseAndResumeLoopGivenPausedState() throws InterruptedException {
        // GIVEN
        TriggerSchedulingLoop loop = createLoop();
        loop.setAssignments(Set.of(1));
        Thread thread = new Thread(loop);
        thread.start();

        // WHEN
        Thread.sleep(2000); // wait for at-least one iteration
        loop.pause();
        verify(triggerScheduler, times(1)).onStart(any(), any(), eq(Set.of(1)));
        verify(triggerScheduler, atLeast(2)).onSchedule(any(), any(), eq(Set.of(1)));
        Thread.sleep(500); // let any in-flight iteration complete after pause
        Mockito.clearInvocations(triggerScheduler);
        Thread.sleep(2000);

        // THEN
        verifyNoMoreInteractions(triggerScheduler);

        loop.resume();
        loop.stop();
        thread.join();

        // THEN
        assertThat(loop.assignments()).contains(1);
    }

    @Test
    void shouldRunOnScheduleWhenLoopTickGivenAssignments() throws InterruptedException {
        // GIVEN
        TriggerSchedulingLoop loop = createLoop();
        loop.setAssignments(Set.of(1));
        Thread thread = new Thread(loop);
        thread.start();
        Thread.sleep(50); // let loop start and call onStart/onSchedule

        // WHEN
        loop.stop();
        thread.join();

        // THEN
        verify(triggerScheduler, atLeastOnce()).onStart(any(), any(), eq(Set.of(1)));
        verify(triggerScheduler, atLeastOnce()).onSchedule(any(), any(), eq(Set.of(1)));
    }

    @Test
    void shouldWarnOnEveryEvaluationButTheColdOneWhenEvaluationOverrunsTheInterval() throws Exception {
        // GIVEN
        Logger logger = (Logger) LoggerFactory.getLogger(TriggerSchedulingLoop.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        AtomicInteger evaluations = new AtomicInteger();
        TriggerSchedulingLoop loop = createLoop();
        loop.setAssignments(Set.of(1));
        // Every evaluation overruns the interval, so a clean first cycle can only come from the skip.
        Mockito.when(triggerScheduler.onSchedule(any(), any(), any())).thenAnswer(invocation ->
        {
            Thread.sleep(1_300);
            return evaluations.incrementAndGet();
        });

        Thread thread = new Thread(loop);
        thread.start();

        try {
            // WHEN
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(30))
                .until(() -> evaluations.get() >= 2);
        } finally {
            loop.stop();
            thread.join();
            logger.detachAppender(appender);
        }

        // THEN
        long warnings = appender.list.stream()
            .filter(event -> event.getFormattedMessage().contains("cannot keep up with its trigger load"))
            .count();
        assertThat(warnings).isEqualTo(evaluations.get() - 1);
    }

    @Test
    void shouldKeepScheduleGridWhenPreviousIterationRanLate() throws Exception {
        // GIVEN
        AdjustableClock adjustableClock = new AdjustableClock(Instant.parse("2026-01-01T00:00:00Z"));
        clock = adjustableClock;
        AtomicInteger evaluations = new AtomicInteger();
        TriggerSchedulingLoop loop = createLoop();
        Mockito.when(triggerScheduler.onSchedule(any(), any(), any())).thenAnswer(invocation -> evaluations.incrementAndGet());

        Thread thread = new Thread(loop);
        thread.start();

        try {
            // WHEN
            awaitFirstIteration(loop);
            adjustableClock.advance(Duration.ofMillis(5_400));
            loop.setAssignments(Set.of(1));
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(10))
                .until(() -> evaluations.get() == 1);

            // THEN
            adjustableClock.advance(Duration.ofMillis(600));
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(10))
                .until(() -> evaluations.get() == 2);
        } finally {
            loop.stop();
            thread.join();
        }
    }

    @Test
    void shouldNotEvaluateTwiceWhenWakingExactlyOneIntervalLate() throws Exception {
        // GIVEN
        AdjustableClock adjustableClock = new AdjustableClock(Instant.parse("2026-01-01T00:00:00Z"));
        clock = adjustableClock;
        AtomicInteger evaluations = new AtomicInteger();
        TriggerSchedulingLoop loop = createLoop();
        Mockito.when(triggerScheduler.onSchedule(any(), any(), any())).thenAnswer(invocation -> evaluations.incrementAndGet());

        Thread thread = new Thread(loop);
        thread.start();

        try {
            // WHEN
            awaitFirstIteration(loop);
            loop.setAssignments(Set.of(1));
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(10))
                .until(() -> evaluations.get() >= 1);
            // The slot is now one interval ahead, so the next iteration lands exactly on it plus one interval.
            adjustableClock.advance(Duration.ofSeconds(2));

            // THEN
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(10))
                .until(() -> evaluations.get() >= 2);
            Thread.sleep(200); // leave room for any catch-up iteration to fire
            assertThat(evaluations.get()).isEqualTo(2);
        } finally {
            loop.stop();
            thread.join();
        }
    }

    @Test
    void shouldStopLoopGracefullyGivenRunningLoop() throws InterruptedException {
        // GIVEN
        TriggerSchedulingLoop loop = createLoop();
        loop.setAssignments(Set.of(1));
        Thread thread = new Thread(loop);
        thread.start();
        Thread.sleep(50); // let loop start

        // WHEN
        loop.stop();
        thread.join();

        // THEN
        assertThat(thread.isAlive()).isFalse();
    }

    @Test
    void shouldKeepAlreadyReturnedAssignmentsUnchangedWhenReassigned() {
        // GIVEN
        TriggerSchedulingLoop loop = createLoop();
        loop.setAssignments(Set.of(1, 2));
        Set<Integer> snapshot = loop.assignments();

        // WHEN
        loop.setAssignments(Set.of(3));

        // THEN
        assertThat(snapshot).containsExactlyInAnyOrder(1, 2);
        assertThat(loop.assignments()).containsExactly(3);
    }

    @Test
    void shouldNotStartSchedulingWhenStoppedBeforeTheSubmissionRuns() throws InterruptedException {
        // GIVEN
        TriggerSchedulingLoop loop = createLoop();
        loop.setAssignments(Set.of(1));

        // WHEN
        loop.stop();
        Thread thread = new Thread(loop);
        thread.start();
        thread.join(2000);

        // THEN
        assertThat(loop.isRunning()).isFalse();
        assertThat(thread.isAlive()).isFalse();
        verifyNoInteractions(triggerScheduler);
    }

    @Test
    void shouldProcessAllEventsInStrictOrderAsync() throws Exception {
        // GIVEN
        TriggerSchedulingLoop loop = createLoop();
        loop.setAssignments(Set.of(1));
        TriggerEvent event1 = mock(TriggerEvent.class);
        TriggerEvent event2 = mock(TriggerEvent.class);

        Thread thread = new Thread(loop);
        thread.start(); // start the event-loop
        try {
            // WHEN
            CompletableFuture<Void> allFutures = loop.addTriggerEvents(1, List.of(event1, event2));
            allFutures.join(); // wait until all events added

            // THEN
            verify(triggerEventHandler, times(1)).handle(any(), eq(1), eq(event1));
            verify(triggerEventHandler, times(1)).handle(any(), eq(1), eq(event2));
        } finally {
            // cleanup
            loop.stop();
            thread.join();
        }
    }

    @Test
    void shouldProcessAllEventsInStrictOrder() {
        // GIVEN
        TriggerSchedulingLoop loop = createLoop();
        TriggerEvent event1 = mock(TriggerEvent.class);
        TriggerEvent event2 = mock(TriggerEvent.class);

        // WHEN - with 2 events
        loop.addTriggerEvents(1, List.of(event1, event2));
        int processed = loop.processTriggerEvents();

        // THEN
        assertThat(processed).isEqualTo(2);

        // WHEN - with 0 event
        processed = loop.processTriggerEvents();

        // THEN
        assertThat(processed).isEqualTo(0);
    }

    /**
     * 验证 {@code onSchedule} 持续异常时触发指数退避、日志降频与熔断降频，并在下游恢复后自动自愈并重置熔断指标。
     */
    @Test
    void shouldBackoffOpenCircuitThrottleLogsAndRecoverWhenOnScheduleRecovers() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(TriggerSchedulingLoop.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        MetricRegistry realMetrics = createRealMetricRegistry();
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofMillis(40),
            Duration.ofMillis(160),
            2.0D,
            3,
            Duration.ofMillis(220),
            Duration.ofSeconds(60)
        );
        AtomicInteger circuitState = new AtomicInteger(0);
        TriggerSchedulingLoop loop = new TriggerSchedulingLoop(
            1,
            triggerScheduler,
            triggerEventHandler,
            realMetrics,
            clock,
            config,
            circuitState
        );
        loop.setAssignments(Set.of(1));

        AtomicInteger attempts = new AtomicInteger(0);
        List<Long> attemptTimestampsNanos = new CopyOnWriteArrayList<>();
        Mockito.when(triggerScheduler.onSchedule(any(), any(), any())).thenAnswer(invocation ->
        {
            attemptTimestampsNanos.add(System.nanoTime());
            int current = attempts.incrementAndGet();
            if (current <= 4) {
                throw new IllegalStateException("database unavailable #" + current);
            }
            return 1;
        });

        Thread thread = new Thread(loop);
        thread.start();

        try {
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(10))
                .until(() -> attempts.get() >= 3 && loop.isCircuitOpen());

            Gauge openGauge = realMetrics.findGauge(MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_CIRCUIT_OPEN);
            assertThat(openGauge).isNotNull();
            assertThat(openGauge.value()).isEqualTo(1.0D);

            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(10))
                .until(() -> attempts.get() >= 5 && !loop.isCircuitOpen());

            assertThat(openGauge.value()).isEqualTo(0.0D);
            Counter errorCounter = realMetrics.findCounter(MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_ERROR_TOTAL);
            assertThat(errorCounter).isNotNull();
            assertThat(errorCounter.count()).isEqualTo(4.0D);

            // 第 3 次失败触发熔断降频（openInterval=220ms），第 4 次探活失败与第 5 次恢复之间也应遵守降频窗口
            long intervalAfterOpenMillis = TimeUnit.NANOSECONDS.toMillis(attemptTimestampsNanos.get(3) - attemptTimestampsNanos.get(2));
            long intervalBeforeRecoveryMillis = TimeUnit.NANOSECONDS.toMillis(attemptTimestampsNanos.get(4) - attemptTimestampsNanos.get(3));
            assertThat(intervalAfterOpenMillis).isGreaterThanOrEqualTo(180L);
            assertThat(intervalBeforeRecoveryMillis).isGreaterThanOrEqualTo(180L);

            long errorLogs = appender.list.stream()
                .filter(event -> event.getLevel() == Level.ERROR)
                .count();
            long openedLogs = appender.list.stream()
                .filter(event -> event.getFormattedMessage().contains("circuit opened"))
                .count();
            long recoveryLogs = appender.list.stream()
                .filter(event -> event.getFormattedMessage().contains("recovered from OPEN state"))
                .count();
            assertThat(errorLogs).isEqualTo(2L);
            assertThat(openedLogs).isEqualTo(1L);
            assertThat(recoveryLogs).isEqualTo(1L);
        } finally {
            loop.stop();
            thread.join();
            logger.detachAppender(appender);
        }
    }

    /**
     * 验证 {@code onStart} 初始化阶段连续失败时同样执行退避，恢复后完成初始化并进入正常调度。
     */
    @Test
    void shouldBackoffAndRecoverWhenOnStartFailsInitially() throws Exception {
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofMillis(50),
            Duration.ofMillis(100),
            2.0D,
            5,
            Duration.ofMillis(200),
            Duration.ofSeconds(60)
        );
        TriggerSchedulingLoop loop = createLoop(config);
        loop.setAssignments(Set.of(1));

        AtomicInteger onStartAttempts = new AtomicInteger(0);
        List<Long> onStartTimestamps = new CopyOnWriteArrayList<>();
        Mockito.doAnswer(invocation ->
        {
            onStartTimestamps.add(System.nanoTime());
            if (onStartAttempts.incrementAndGet() <= 2) {
                throw new IllegalStateException("init db failure");
            }
            return null;
        }).when(triggerScheduler).onStart(any(), any(), any());

        AtomicInteger onScheduleCalls = new AtomicInteger(0);
        Mockito.when(triggerScheduler.onSchedule(any(), any(), any())).thenAnswer(invocation -> onScheduleCalls.incrementAndGet());

        Thread thread = new Thread(loop);
        thread.start();

        try {
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(10))
                .until(() -> onScheduleCalls.get() >= 1);

            assertThat(onStartAttempts.get()).isEqualTo(3);
            long secondDelayMillis = TimeUnit.NANOSECONDS.toMillis(onStartTimestamps.get(2) - onStartTimestamps.get(1));
            assertThat(secondDelayMillis).isGreaterThanOrEqualTo(75L);
            assertThat(loop.isCircuitOpen()).isFalse();
        } finally {
            loop.stop();
            thread.join();
        }
    }

    /**
     * 验证处于长周期熔断等待中的调度循环收到 {@code stop()} 时可立即退出且重置熔断状态。
     */
    @Test
    void shouldStopImmediatelyWhileWaitingInOpenCircuitBackoff() throws Exception {
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofMillis(50),
            Duration.ofSeconds(30),
            2.0D,
            1,
            Duration.ofSeconds(60),
            Duration.ofSeconds(60)
        );
        TriggerSchedulingLoop loop = createLoop(config);
        loop.setAssignments(Set.of(1));
        Mockito.when(triggerScheduler.onSchedule(any(), any(), any())).thenThrow(new IllegalStateException("fatal"));

        Thread thread = new Thread(loop);
        thread.start();

        try {
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(5))
                .until(loop::isCircuitOpen);

            long stopStartNanos = System.nanoTime();
            loop.stop();
            thread.join(2_000L);
            long stopElapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStartNanos);

            assertThat(thread.isAlive()).isFalse();
            assertThat(stopElapsedMillis).isLessThan(2_000L);
            assertThat(loop.isCircuitOpen()).isFalse();
        } finally {
            if (thread.isAlive()) {
                loop.stop();
                thread.join(2_000L);
            }
        }
    }

    /**
     * 验证处于熔断退避等待期间投递 {@code doOnEndLoop} 控制回调时能够及时完成（不死锁），
     * 且普通控制回调不会提前打破熔断冷却窗口。
     */
    @Test
    void shouldExecuteDoOnEndLoopWithoutDeadlockOrBypassingBackoffWhenCircuitIsOpen() throws Exception {
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofMillis(50),
            Duration.ofMillis(200),
            2.0D,
            1,
            Duration.ofMillis(350),
            Duration.ofSeconds(60)
        );
        TriggerSchedulingLoop loop = createLoop(config);
        loop.setAssignments(Set.of(1));

        AtomicInteger attempts = new AtomicInteger(0);
        List<Long> attemptTimestamps = new CopyOnWriteArrayList<>();
        Mockito.when(triggerScheduler.onSchedule(any(), any(), any())).thenAnswer(invocation ->
        {
            attemptTimestamps.add(System.nanoTime());
            attempts.incrementAndGet();
            throw new IllegalStateException("down");
        });

        Thread thread = new Thread(loop);
        thread.start();

        try {
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(5))
                .until(() -> attempts.get() == 1 && loop.isCircuitOpen());

            // 熔断等待期间投递普通控制回调，应迅速完成而不打断 350ms 冷却窗口
            long callbackStartNanos = System.nanoTime();
            loop.doOnEndLoop(() ->
            {
            }).get(1, TimeUnit.SECONDS);
            long callbackElapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callbackStartNanos);
            assertThat(callbackElapsedMillis).isLessThan(200L);
            assertThat(attempts.get()).isEqualTo(1);

            // 等待下一次熔断探活触发，验证冷却时长未被普通回调击穿
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(5))
                .until(() -> attempts.get() >= 2);
            long elapsedBetweenProbesMillis = TimeUnit.NANOSECONDS.toMillis(attemptTimestamps.get(1) - attemptTimestamps.get(0));
            assertThat(elapsedBetweenProbesMillis).isGreaterThanOrEqualTo(280L);

            // 模拟 DefaultScheduler.stopAllSchedulingLoop 在熔断期间发起 pause + revoke
            loop.doOnEndLoop(() ->
            {
                loop.pause();
                loop.processTriggerEvents();
                loop.setAssignments(Set.of());
            }).get(1, TimeUnit.SECONDS);
            assertThat(loop.assignments()).isEmpty();
        } finally {
            loop.stop();
            thread.join();
        }
    }

    /**
     * 验证熔断冷却期间新到达的触发器事件不会穿透退避保护触发高频 {@code onSchedule} 重试。
     */
    @Test
    void shouldNotBypassBackoffWhenTriggerEventsArriveDuringCircuitOpen() throws Exception {
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofMillis(50),
            Duration.ofMillis(200),
            2.0D,
            1,
            Duration.ofMillis(350),
            Duration.ofSeconds(60)
        );
        TriggerSchedulingLoop loop = createLoop(config);
        loop.setAssignments(Set.of(1));

        AtomicInteger attempts = new AtomicInteger(0);
        Mockito.when(triggerScheduler.onSchedule(any(), any(), any())).thenAnswer(invocation ->
        {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("temporary outage");
            }
            return 1;
        });

        Thread thread = new Thread(loop);
        thread.start();

        try {
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(5))
                .until(() -> attempts.get() == 1 && loop.isCircuitOpen());

            TriggerEvent event = mock(TriggerEvent.class);
            CompletableFuture<Void> eventFuture = loop.addTriggerEvent(1, event);

            Thread.sleep(150L);
            assertThat(attempts.get()).isEqualTo(1);
            assertThat(eventFuture.isDone()).isFalse();

            // 熔断窗口到期后，事件被正常消费且调度自动恢复
            eventFuture.get(5, TimeUnit.SECONDS);
            verify(triggerEventHandler, times(1)).handle(any(), eq(1), eq(event));
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(5))
                .until(() -> !loop.isCircuitOpen());
        } finally {
            loop.stop();
            thread.join();
        }
    }

    /**
     * 验证 {@link TriggerSchedulingLoopFactory} 在重均衡重建相同编号的循环时复用熔断 Gauge 状态容器。
     */
    @Test
    void shouldReuseCircuitOpenGaugeAcrossFactoryRecreations() throws Exception {
        MetricRegistry realMetrics = createRealMetricRegistry();
        TriggerSchedulingLoopCircuitConfiguration config = TriggerSchedulingLoopCircuitConfiguration.from(
            Duration.ofMillis(30),
            Duration.ofMillis(100),
            2.0D,
            1,
            Duration.ofSeconds(30),
            Duration.ofSeconds(60)
        );
        TriggerSchedulingLoopFactory factory = new TriggerSchedulingLoopFactory(
            triggerScheduler,
            triggerEventHandler,
            realMetrics,
            config
        );

        TriggerSchedulingLoop firstLoop = factory.create(0, clock);
        firstLoop.setAssignments(Set.of(0));
        Mockito.when(triggerScheduler.onSchedule(any(), any(), any())).thenReturn(0);
        Thread firstThread = new Thread(firstLoop);
        firstThread.start();
        awaitFirstIteration(firstLoop);
        firstLoop.stop();
        firstThread.join();

        Mockito.when(triggerScheduler.onSchedule(any(), any(), any())).thenThrow(new IllegalStateException("db down"));
        TriggerSchedulingLoop recreatedLoop = factory.create(0, clock);
        recreatedLoop.setAssignments(Set.of(0));
        Thread secondThread = new Thread(recreatedLoop);
        secondThread.start();

        try {
            Await.await()
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .atMost(Duration.ofSeconds(5))
                .until(recreatedLoop::isCircuitOpen);

            Gauge openGauge = realMetrics.findGauge(MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_CIRCUIT_OPEN);
            assertThat(openGauge).isNotNull();
            assertThat(openGauge.value()).isEqualTo(1.0D);
        } finally {
            recreatedLoop.stop();
            secondThread.join();
        }

        Gauge openGaugeAfterStop = realMetrics.findGauge(MetricRegistry.METRIC_SCHEDULER_EVENTLOOP_CIRCUIT_OPEN);
        assertThat(openGaugeAfterStop).isNotNull();
        assertThat(openGaugeAfterStop.value()).isEqualTo(0.0D);
    }

    /**
     * Waits for the loop to complete one iteration, so that it has read its initial schedule time
     * before the test moves the clock.
     */
    private static void awaitFirstIteration(TriggerSchedulingLoop loop) throws Exception {
        loop.doOnEndLoop(() ->
        {
        }).get(10, TimeUnit.SECONDS);
    }

    private static final class AdjustableClock extends Clock {

        private final AtomicReference<Instant> instant;

        private AdjustableClock(Instant instant) {
            this.instant = new AtomicReference<>(instant);
        }

        private void advance(Duration duration) {
            instant.updateAndGet(current -> current.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant instant() {
            return instant.get();
        }
    }
}