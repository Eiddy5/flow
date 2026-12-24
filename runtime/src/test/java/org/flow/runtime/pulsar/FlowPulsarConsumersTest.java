package org.flow.runtime.pulsar;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.api.ConsumerBuilder;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.MessageId;
import org.apache.pulsar.client.api.PulsarClient;
import org.apache.pulsar.client.api.Schema;
import org.apache.pulsar.client.api.SchemaSerializationException;
import org.apache.pulsar.client.api.SubscriptionInitialPosition;
import org.apache.pulsar.client.api.SubscriptionType;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.models.property.Property;
import org.flow.core.runtime.engine.FlowAdvanceProcessor;
import org.flow.core.runtime.events.CronSyncEvent;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.persistence.TriggerRepository;
import org.flow.core.runtime.ports.ExecutionTerminalWaiter;
import org.flow.core.runtime.ports.FlowTimerPort;
import org.flow.core.runtime.ports.FlowTransportPort;
import org.flow.core.runtime.runner.FlowTaskRunner;
import org.flow.runtime.config.FlowRuntimeProperties;
import org.flow.plugin.core.trigger.Schedule;
import org.flow.plugin.core.trigger.ScheduleOnDates;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 4 个强一致同步 ACK Pulsar 消费者核心行为单元测试：
 * 覆盖同步 ACK、收窄后的反序列化毒丸 ACK 防阻塞、程序异常/瞬时异常 NACK、单企业槽位原子限流延后重投、
 * 控制广播路由与停机退订，以及跨草稿/禁用态的 Cron 与指定日期触发器同步。
 */
class FlowPulsarConsumersTest {

    /**
     * 验证 {@link FlowAdvancePulsarConsumer} 正常处理同步 ACK、反序列化毒丸同步 ACK 防阻塞，
     * 而意外 {@link NullPointerException}/{@link IllegalArgumentException} 与 CAS 冲突均走 NACK 绝不静默吞错。
     */
    @Test
    @SuppressWarnings("unchecked")
    void advanceConsumerShouldAckSuccessAndDeserializationPoisonAndNackRuntimeErrors() throws Exception {
        PulsarClient client = mock(PulsarClient.class);
        PulsarTopicResolver resolver = new PulsarTopicResolver(null, null, "app", () -> "host");
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        FlowAdvanceProcessor processor = mock(FlowAdvanceProcessor.class);
        FlowAdvancePulsarConsumer consumer = new FlowAdvancePulsarConsumer(client, resolver, properties, processor);

        Consumer<FlowAdvanceEvent> rawConsumer = mock(Consumer.class);

        // 1. 正常推进 -> 同步 ACK
        FlowAdvanceEvent okEvent = FlowAdvanceEvent.start("e-ok", "t1", "exec-1", 1_000L);
        Message<FlowAdvanceEvent> okMsg = mockMessage("t1:exec-1", okEvent);
        consumer.handleMessage(rawConsumer, okMsg);
        verify(processor).process(okEvent);
        verify(rawConsumer).acknowledge(okMsg);
        verify(rawConsumer, never()).negativeAcknowledge(okMsg);

        // 2. 反序列化失败毒丸 -> 同步 ACK 防队头阻塞
        Message<FlowAdvanceEvent> badDecodeMsg = mock(Message.class);
        when(badDecodeMsg.getMessageId()).thenReturn(MessageId.earliest);
        when(badDecodeMsg.getKey()).thenReturn("t1:exec-bad");
        when(badDecodeMsg.getValue()).thenThrow(new SchemaSerializationException("corrupt json"));
        consumer.handleMessage(rawConsumer, badDecodeMsg);
        verify(rawConsumer).acknowledge(badDecodeMsg);
        verify(rawConsumer, never()).negativeAcknowledge(badDecodeMsg);

        // 3. 业务路径意外 NPE / IAE -> 绝不静默 ACK 吞掉，改走 NACK 重投告警
        FlowAdvanceEvent bugEvent = FlowAdvanceEvent.start("e-npe", "t1", "exec-2", 1_000L);
        Message<FlowAdvanceEvent> bugMsg = mockMessage("t1:exec-2", bugEvent);
        doThrow(new NullPointerException("unexpected bug")).when(processor).process(bugEvent);
        consumer.handleMessage(rawConsumer, bugMsg);
        verify(rawConsumer).negativeAcknowledge(bugMsg);
        verify(rawConsumer, never()).acknowledge(bugMsg);

        FlowAdvanceEvent iaeEvent = FlowAdvanceEvent.start("e-iae", "t1", "exec-2b", 1_000L);
        Message<FlowAdvanceEvent> iaeMsg = mockMessage("t1:exec-2b", iaeEvent);
        doThrow(new IllegalArgumentException("unexpected arg")).when(processor).process(iaeEvent);
        consumer.handleMessage(rawConsumer, iaeMsg);
        verify(rawConsumer).negativeAcknowledge(iaeMsg);
        verify(rawConsumer, never()).acknowledge(iaeMsg);

        // 4. 瞬时 CAS 冲突错 -> NACK 重投
        FlowAdvanceEvent conflictEvent = FlowAdvanceEvent.start("e-cas", "t1", "exec-3", 1_000L);
        Message<FlowAdvanceEvent> conflictMsg = mockMessage("t1:exec-3", conflictEvent);
        doThrow(FlowConflictException.casConflict("t1", "exec-3")).when(processor).process(conflictEvent);
        consumer.handleMessage(rawConsumer, conflictMsg);
        verify(rawConsumer).negativeAcknowledge(conflictMsg);
        verify(rawConsumer, never()).acknowledge(conflictMsg);
    }

    /**
     * 验证 {@link FlowTaskPulsarConsumer} 单企业并发超限时改走 {@code publishTaskDelayedSync + ACK} 而非 NACK，
     * 且高并发反复占槽与归零释放时绝不出现孤儿计数器突破上限或计数错乱。
     */
    @Test
    @SuppressWarnings("unchecked")
    void taskConsumerShouldEnforceTenantSlotAtomicallyAndDeferWithoutNack() throws Exception {
        PulsarClient client = mock(PulsarClient.class);
        PulsarTopicResolver resolver = new PulsarTopicResolver(null, null, "app", () -> "host");
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        properties.setTaskWorkers(2);
        properties.setTenantTaskConcurrencyRatio(0.5d);
        properties.setTenantDeferDelayMillis(500L);

        FlowTaskRunner runner = mock(FlowTaskRunner.class);
        FlowTransportPort transportPort = mock(FlowTransportPort.class);
        FlowClock clock = FlowClock.fixed(10_000L);

        FlowTaskPulsarConsumer consumer = new FlowTaskPulsarConsumer(
            client, resolver, properties, runner, transportPort, clock
        );

        CountDownLatch enteredFirst = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);

        FlowTaskDispatchEvent tenantATask1 = sampleTaskEvent("e-a1", "tenant-A", "tr-a1");
        FlowTaskDispatchEvent tenantATask2 = sampleTaskEvent("e-a2", "tenant-A", "tr-a2");
        FlowTaskDispatchEvent tenantBTask1 = sampleTaskEvent("e-b1", "tenant-B", "tr-b1");

        doAnswer(invocation -> {
            enteredFirst.countDown();
            releaseFirst.await(5L, TimeUnit.SECONDS);
            return null;
        }).when(runner).execute(tenantATask1);

        Consumer<FlowTaskDispatchEvent> rawConsumer = mock(Consumer.class);
        Message<FlowTaskDispatchEvent> msgA1 = mockMessage(tenantATask1.messageKey(), tenantATask1);
        Message<FlowTaskDispatchEvent> msgA2 = mockMessage(tenantATask2.messageKey(), tenantATask2);
        Message<FlowTaskDispatchEvent> msgB1 = mockMessage(tenantBTask1.messageKey(), tenantBTask1);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> firstRun = pool.submit(() -> consumer.handleMessage(rawConsumer, msgA1));
            assertThat(enteredFirst.await(5L, TimeUnit.SECONDS)).isTrue();
            assertThat(consumer.activeTasksForTenant("tenant-A")).isEqualTo(1);

            // tenant-A 第 2 条到达超上限 -> 必须延后投递 (10_000 + 500) + 同步 ACK，严禁 NACK，不调用 runner
            consumer.handleMessage(rawConsumer, msgA2);
            verify(transportPort).publishTaskDelayedSync(tenantATask2, 10_500L);
            verify(rawConsumer).acknowledge(msgA2);
            verify(rawConsumer, never()).negativeAcknowledge(msgA2);
            verify(runner, never()).execute(tenantATask2);

            // tenant-B 独立配额不受干扰 -> 正常执行并同步 ACK
            consumer.handleMessage(rawConsumer, msgB1);
            verify(runner).execute(tenantBTask1);
            verify(rawConsumer).acknowledge(msgB1);
            assertThat(consumer.activeTasksForTenant("tenant-B")).isZero();

            releaseFirst.countDown();
            firstRun.get(5L, TimeUnit.SECONDS);
            verify(rawConsumer).acknowledge(msgA1);
            assertThat(consumer.activeTasksForTenant("tenant-A")).isZero();
        } finally {
            pool.shutdownNow();
        }

        // 高并发原子性压测：8 线程同时抢占/释放同一企业（上限 1 槽位），峰值并发绝不得超过 1，结束后精确归零
        FlowTaskRunner stressRunner = mock(FlowTaskRunner.class);
        AtomicInteger concurrentNow = new AtomicInteger(0);
        AtomicInteger maxConcurrentObserved = new AtomicInteger(0);
        doAnswer(invocation -> {
            int active = concurrentNow.incrementAndGet();
            maxConcurrentObserved.accumulateAndGet(active, Math::max);
            Thread.yield();
            concurrentNow.decrementAndGet();
            return null;
        }).when(stressRunner).execute(any());

        FlowTaskPulsarConsumer stressConsumer = new FlowTaskPulsarConsumer(
            client, resolver, properties, stressRunner, transportPort, clock
        );
        ExecutorService stressPool = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 64; i++) {
                FlowTaskDispatchEvent ev = sampleTaskEvent("stress-" + i, "tenant-stress", "tr-" + i);
                Message<FlowTaskDispatchEvent> msg = mockMessage(ev.messageKey(), ev);
                futures.add(stressPool.submit(() -> stressConsumer.handleMessage(rawConsumer, msg)));
            }
            for (Future<?> future : futures) {
                future.get(10L, TimeUnit.SECONDS);
            }
        } finally {
            stressPool.shutdownNow();
        }
        assertThat(maxConcurrentObserved.get()).isLessThanOrEqualTo(1);
        assertThat(stressConsumer.activeTasksForTenant("tenant-stress")).isZero();
    }

    /**
     * 验证 {@link FlowControlPulsarConsumer} 正确路由 {@code KILL} 与 {@code EXECUTION_TERMINATED}，
     * 并在停机时执行 {@code unsubscribe()} 与 {@code close()}。
     */
    @Test
    @SuppressWarnings("unchecked")
    void controlConsumerShouldRouteKillAndTerminatedAndUnsubscribeOnStop() throws Exception {
        PulsarClient client = mock(PulsarClient.class);
        ConsumerBuilder<FlowControlEvent> builder = mock(ConsumerBuilder.class);
        Consumer<FlowControlEvent> rawConsumer = mock(Consumer.class);
        when(client.newConsumer(any(Schema.class))).thenReturn(builder);
        when(builder.topic(anyString())).thenReturn(builder);
        when(builder.subscriptionName(anyString())).thenReturn(builder);
        when(builder.subscriptionType(any(SubscriptionType.class))).thenReturn(builder);
        when(builder.subscriptionInitialPosition(any(SubscriptionInitialPosition.class))).thenReturn(builder);
        when(builder.receiverQueueSize(anyInt())).thenReturn(builder);
        when(builder.ackTimeout(anyLong(), any(TimeUnit.class))).thenReturn(builder);
        when(builder.negativeAckRedeliveryDelay(anyLong(), any(TimeUnit.class))).thenReturn(builder);
        when(builder.isAckReceiptEnabled(anyBoolean())).thenReturn(builder);
        when(builder.subscribe()).thenReturn(rawConsumer);
        when(rawConsumer.receive(anyInt(), any(TimeUnit.class))).thenReturn(null);

        PulsarTopicResolver resolver = new PulsarTopicResolver(null, null, "app", () -> "host");
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        FlowTaskRunner runner = mock(FlowTaskRunner.class);
        ExecutionTerminalWaiter waiter = mock(ExecutionTerminalWaiter.class);

        FlowControlPulsarConsumer consumer = new FlowControlPulsarConsumer(
            client, resolver, properties, runner, waiter, "pod-abc"
        );
        assertThat(consumer.subscriptionName()).isEqualTo("app_flow_control_pod-abc");

        // 全实例 KILL -> markExecutionKilled + interruptLocal + ACK
        FlowControlEvent fullKill = FlowControlEvent.kill("c1", "t1", "exec-1", List.of(), 1_000L);
        Message<FlowControlEvent> fullKillMsg = mockMessage("t1:exec-1", fullKill);
        consumer.handleMessage(rawConsumer, fullKillMsg);
        verify(runner).markExecutionKilled("t1", "exec-1");
        verify(runner).interruptLocal("t1", "exec-1", Set.of());
        verify(rawConsumer).acknowledge(fullKillMsg);

        // 定向步骤 KILL -> 仅 interruptLocal（不标记整实例终止）+ ACK
        FlowControlEvent partialKill = FlowControlEvent.kill("c2", "t1", "exec-2", List.of("tr-9"), 1_000L);
        Message<FlowControlEvent> partialKillMsg = mockMessage("t1:exec-2", partialKill);
        consumer.handleMessage(rawConsumer, partialKillMsg);
        verify(runner, never()).markExecutionKilled("t1", "exec-2");
        verify(runner).interruptLocal("t1", "exec-2", Set.of("tr-9"));
        verify(rawConsumer).acknowledge(partialKillMsg);

        // EXECUTION_TERMINATED -> ExecutionTerminalWaiter.complete + ACK
        FlowControlEvent termEvent = FlowControlEvent.executionTerminated(
            "c3", "t1", "exec-3", State.Type.SUCCESS, Map.of("k", "v"), 2_000L
        );
        Message<FlowControlEvent> termMsg = mockMessage("t1:exec-3", termEvent);
        consumer.handleMessage(rawConsumer, termMsg);
        verify(waiter).complete(termEvent);
        verify(rawConsumer).acknowledge(termMsg);

        // 启停验证 Exclusive 订阅与停机主动 unsubscribe + close
        consumer.start();
        consumer.stop();
        verify(builder).subscriptionType(SubscriptionType.Exclusive);
        verify(rawConsumer).unsubscribe();
        verify(rawConsumer).close();
    }

    /**
     * 验证 {@link FlowCronSyncPulsarConsumer} 使用 {@code findAllConfigsByFlow} 与 {@code findPreviousPublished}：
     * <ul>
     *   <li>正常同步 Cron（含 {@code withSeconds}）与 {@code ScheduleOnDates}（含 {@code inputs} 与历史日期）；</li>
     *   <li>跨草稿移除触发器（v1 正式版有触发器 → v2 草稿无触发器 → v3 正式版发布）时精准删除旧 Cron 并清空旧日期；</li>
     *   <li>流程禁用态（仓储记录已 {@code disabled=true}）仍能查出并暂停 Cron、清空日期触发。</li>
     * </ul>
     */
    @Test
    @SuppressWarnings("unchecked")
    void cronSyncConsumerShouldHandleDisabledAndCrossDraftRemovedTriggers() throws Exception {
        PulsarClient client = mock(PulsarClient.class);
        PulsarTopicResolver resolver = new PulsarTopicResolver(null, null, "app", () -> "host");
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        TriggerRepository triggerRepository = mock(TriggerRepository.class);
        FlowDefinitionRepository flowDefinitionRepository = mock(FlowDefinitionRepository.class);
        FlowTimerPort timerPort = mock(FlowTimerPort.class);

        // 场景 1：v1 正式版含 cron-removed 与 dates-removed，v2 为草稿，v3 正式版仅保留 cron-sec 与 dates-active
        Schedule removedCron = Schedule.builder()
            .id("cron-removed")
            .type(Schedule.class.getName())
            .cron("0 8 * * *")
            .build();
        ScheduleOnDates removedDates = ScheduleOnDates.builder()
            .id("dates-removed")
            .type(ScheduleOnDates.class.getName())
            .dates(Property.ofValue(List.of(
                ZonedDateTime.ofInstant(Instant.ofEpochMilli(20_000L), ZoneOffset.UTC),
                ZonedDateTime.ofInstant(Instant.ofEpochMilli(30_000L), ZoneOffset.UTC)
            )))
            .build();
        FlowWithSource v1Published = FlowWithSource.builder()
            .tenantId("t1")
            .id("flow-1")
            .revision(1)
            .triggers(List.of(removedCron, removedDates))
            .build();

        TriggerRecord activeCronRec = TriggerRecord.config(
            "t1", "flow-1", "cron-sec", "flow-cron:t1:flow-1:cron-sec", false, null,
            Map.of("type", Schedule.class.getName(), "cron", "*/10 * * * * *", "withSeconds", true),
            3_000L
        );
        TriggerRecord activeDatesRec = TriggerRecord.config(
            "t1", "flow-1", "dates-active", "flow-date:t1:flow-1:dates-active", false, null,
            Map.of(
                "type", ScheduleOnDates.class.getName(),
                "dates", List.of(40_000L),
                "inputs", Map.of("region", "cn")
            ),
            3_000L
        );
        FlowWithSource v3Published = FlowWithSource.builder()
            .tenantId("t1")
            .id("flow-1")
            .revision(3)
            .triggers(List.of())
            .build();

        when(triggerRepository.findAllConfigsByFlow("t1", "flow-1")).thenReturn(List.of(activeCronRec, activeDatesRec));
        when(triggerRepository.findConfig("t1", "flow-1", "cron-removed")).thenReturn(Optional.empty());
        when(triggerRepository.findConfig("t1", "flow-1", "dates-removed")).thenReturn(Optional.empty());
        when(flowDefinitionRepository.findByRevision("t1", "flow-1", 3, true)).thenReturn(Optional.of(v3Published));
        when(flowDefinitionRepository.findPreviousPublished("t1", "flow-1", 3)).thenReturn(Optional.of(v1Published));

        FlowCronSyncPulsarConsumer consumer = new FlowCronSyncPulsarConsumer(
            client, resolver, properties, triggerRepository, timerPort, flowDefinitionRepository
        );
        Consumer<CronSyncEvent> rawConsumer = mock(Consumer.class);

        CronSyncEvent syncEvent = CronSyncEvent.from("cs-v3", "t1", "flow-1", 3, false, false, 3_000L);
        Message<CronSyncEvent> syncMsg = mockMessage("t1:flow-1", syncEvent);
        consumer.handleMessage(rawConsumer, syncMsg);

        ArgumentCaptor<TriggerRecord> cronCaptor = ArgumentCaptor.forClass(TriggerRecord.class);
        verify(timerPort, times(2)).syncCronSchedule(cronCaptor.capture());
        List<TriggerRecord> syncedCrons = cronCaptor.getAllValues();
        assertThat(syncedCrons.get(0).triggerId()).isEqualTo("cron-sec");
        assertThat(syncedCrons.get(0).statePayload()).containsEntry("withSeconds", true);
        assertThat(syncedCrons.get(1).triggerId()).isEqualTo("cron-removed");
        assertThat(syncedCrons.get(1).statePayload()).containsEntry("deleted", true);

        verify(timerPort).syncDateTriggers(
            eq("t1"),
            eq("flow-1"),
            eq("dates-active"),
            eq(List.of(40_000L)),
            eq(List.of(40_000L)),
            eq(Map.of("region", "cn"))
        );
        verify(timerPort).syncDateTriggers(
            eq("t1"),
            eq("flow-1"),
            eq("dates-removed"),
            eq(List.of()),
            eq(List.of(20_000L, 30_000L)),
            eq(Map.of())
        );
        verify(rawConsumer).acknowledge(syncMsg);

        // 场景 2：无 flowDefinitionRepository 且记录已 disabled=true 时，通过 findAllConfigsByFlow 仍能查出并暂停/清空
        TriggerRepository disabledRepo = mock(TriggerRepository.class);
        FlowTimerPort disabledTimer = mock(FlowTimerPort.class);
        TriggerRecord disabledCron = TriggerRecord.config(
            "t1", "flow-2", "daily", "flow-cron:t1:flow-2:daily", true, null,
            Map.of("type", Schedule.class.getName(), "cron", "0 9 * * *"),
            4_000L
        );
        TriggerRecord disabledDates = TriggerRecord.config(
            "t1", "flow-2", "fixed", "flow-date:t1:flow-2:fixed", true, null,
            Map.of("type", ScheduleOnDates.class.getName(), "dates", List.of(50_000L)),
            4_000L
        );
        when(disabledRepo.findAllConfigsByFlow("t1", "flow-2")).thenReturn(List.of(disabledCron, disabledDates));

        FlowCronSyncPulsarConsumer noDefRepoConsumer = new FlowCronSyncPulsarConsumer(
            client, resolver, properties, disabledRepo, disabledTimer, null
        );
        CronSyncEvent disableEvt = CronSyncEvent.from("cs-dis", "t1", "flow-2", 2, true, false, 4_000L);
        Message<CronSyncEvent> disableMsg = mockMessage("t1:flow-2", disableEvt);
        noDefRepoConsumer.handleMessage(rawConsumer, disableMsg);

        ArgumentCaptor<TriggerRecord> disCronCaptor = ArgumentCaptor.forClass(TriggerRecord.class);
        verify(disabledTimer).syncCronSchedule(disCronCaptor.capture());
        assertThat(disCronCaptor.getValue().disabled()).isTrue();
        verify(disabledTimer).syncDateTriggers(
            eq("t1"), eq("flow-2"), eq("fixed"), eq(List.of()), eq(List.of(50_000L)), eq(Map.of())
        );
        verify(rawConsumer).acknowledge(disableMsg);
    }

    /**
     * 构造模拟 Pulsar 消息对象。
     *
     * @param key 消息键
     * @param payload 消息体
     * @param <T> 载荷类型
     * @return 模拟消息实例
     */
    @SuppressWarnings("unchecked")
    private static <T> Message<T> mockMessage(String key, T payload) {
        Message<T> msg = mock(Message.class);
        when(msg.getMessageId()).thenReturn(MessageId.earliest);
        when(msg.getKey()).thenReturn(key);
        when(msg.getValue()).thenReturn(payload);
        return msg;
    }

    /**
     * 构造示例叶子任务派发事件。
     *
     * @param eventId 事件标识
     * @param tenantId 企业标识
     * @param taskRunId 步骤运行记录标识
     * @return 不可变任务派发事件
     */
    private static FlowTaskDispatchEvent sampleTaskEvent(String eventId, String tenantId, String taskRunId) {
        return FlowTaskDispatchEvent.from(
            eventId,
            tenantId,
            "exec-1",
            "flow-1",
            1,
            "task-1",
            taskRunId,
            1,
            "actor-1",
            30_000L,
            Map.of(),
            Map.of(),
            null,
            Map.of(),
            1_000L
        );
    }
}
