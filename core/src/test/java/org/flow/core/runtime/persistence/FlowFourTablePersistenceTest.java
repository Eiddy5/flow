package org.flow.core.runtime.persistence;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.runtime.events.DelayRequest;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.events.OutboundAction;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.ExecutionSummary;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.model.LoopRunMeta;
import org.flow.core.runtime.model.Snapshot;
import org.flow.core.runtime.model.TaskOutputReceipt;
import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.runtime.ports.FlowChildExecutionSpawner;
import org.flow.core.runtime.support.InMemoryFlowTimer;
import org.flow.core.runtime.support.InMemoryFlowTransport;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.paas.common.util.StringUtil;

import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 4 张核心表仓储、并发 {@code xmin::text} CAS、事务顾问锁与 {@link OutboundDispatchCoordinator} C2 恢复集成测试。
 */
@MicronautTest(transactional = false, rebuildContext = true)
@EnabledIfEnvironmentVariable(named = "FLOW_UPSTREAM_TEST_URL", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/flow_unit")
class FlowFourTablePersistenceTest {
    @Inject
    JooqDSLContextWrapper dslContextWrapper;

    private FlowClock.MutableFlowClock clock;
    private FlowDefinitionRepository flowRepository;
    private ExecutionCasRepository executionRepository;
    private TaskOutputRepository taskOutputRepository;
    private TriggerRepository triggerRepository;
    private InMemoryFlowTransport transport;
    private InMemoryFlowTimer timer;
    private CopyOnWriteArrayList<String> spawnedChildPayloads;
    private OutboundDispatchCoordinator dispatchCoordinator;

    /**
     * 为每个测试方法初始化独立可控时钟、纯内存端口替身与 4 表仓储实例。
     */
    @BeforeEach
    void setUp() {
        clock = FlowClock.mutable(1_730_000_000_000L);
        flowRepository = new FlowDefinitionRepository(dslContextWrapper, clock);
        executionRepository = new ExecutionCasRepository(dslContextWrapper);
        taskOutputRepository = new TaskOutputRepository(dslContextWrapper);
        triggerRepository = new TriggerRepository(dslContextWrapper, clock);
        transport = new InMemoryFlowTransport();
        timer = new InMemoryFlowTimer();
        spawnedChildPayloads = new CopyOnWriteArrayList<>();
        FlowChildExecutionSpawner spawner = payloadJson -> spawnedChildPayloads.add(payloadJson);
        dispatchCoordinator = new OutboundDispatchCoordinator(
            executionRepository,
            transport,
            timer,
            dslContextWrapper,
            clock,
            spawner
        );
    }

    /**
     * 校验 {@link FlowDefinitionRepository} 的同企业查重、草稿跳过、历史版本读取、乐观锁并发更新快败与全版本软删除。
     */
    @Test
    void flowRepositoryEnforcesTenantIsolationDraftSkippingOptimisticLockAndDelete() {
        String tenantA = "tenant_" + StringUtil.newId();
        String tenantB = "tenant_" + StringUtil.newId();
        String flowId = "order_flow";

        FlowWithSource v1 = buildFlow(tenantA, flowId, false, false, "id: order_flow\n# v1");
        FlowWithSource created = flowRepository.create(v1);
        assertThat(created.getRevision()).isEqualTo(1);

        assertThatThrownBy(() -> flowRepository.create(v1))
            .isInstanceOf(FlowConflictException.class)
            .extracting(ex -> ((FlowConflictException) ex).conflictType())
            .isEqualTo(FlowConflictException.ConflictType.DUPLICATE_FLOW);

        FlowWithSource otherTenant = flowRepository.create(buildFlow(tenantB, flowId, false, false, "id: order_flow\n# tenantB"));
        assertThat(otherTenant.getRevision()).isEqualTo(1);

        clock.advanceMillis(1000L);
        FlowWithSource draftV2 = flowRepository.update(
            buildFlow(tenantA, flowId, true, false, "id: order_flow\n# draft v2"),
            1
        );
        assertThat(draftV2.getRevision()).isEqualTo(2);
        assertThat(draftV2.isDraft()).isTrue();

        assertThat(flowRepository.findLatestPublished(tenantA, flowId))
            .isPresent()
            .get()
            .extracting(FlowWithSource::getRevision)
            .isEqualTo(1);
        assertThat(flowRepository.findByRevision(tenantA, flowId, 2))
            .isPresent()
            .get()
            .extracting(FlowWithSource::isDraft)
            .isEqualTo(true);
        assertThat(flowRepository.findAll(tenantA))
            .extracting(FlowWithSource::getRevision)
            .containsExactly(1);
        assertThat(flowRepository.findAll(tenantA, true))
            .extracting(FlowWithSource::getRevision)
            .containsExactly(2);

        assertThatThrownBy(() -> flowRepository.update(
            buildFlow(tenantA, flowId, false, false, "id: order_flow\n# stale"),
            1
        ))
            .isInstanceOf(FlowConflictException.class)
            .extracting(ex -> ((FlowConflictException) ex).conflictType())
            .isEqualTo(FlowConflictException.ConflictType.REVISION_CONFLICT);

        FlowWithSource v3 = flowRepository.update(
            buildFlow(tenantA, flowId, false, false, "id: order_flow\n# published v3"),
            2
        );
        assertThat(v3.getRevision()).isEqualTo(3);
        assertThat(flowRepository.findLatestPublished(tenantA, flowId))
            .isPresent()
            .get()
            .extracting(FlowWithSource::getRevision)
            .isEqualTo(3);
        assertThat(flowRepository.findPreviousPublished(tenantA, flowId, 3))
            .isPresent()
            .get()
            .extracting(FlowWithSource::getRevision)
            .isEqualTo(1);
        List<FlowWithSource> withoutSource = flowRepository.findAllPublishedFlowsWithoutSource(tenantA);
        assertThat(withoutSource).hasSize(1);
        assertThat(withoutSource.get(0).getRevision()).isEqualTo(3);
        assertThat(withoutSource.get(0).getSource()).isNull();

        Optional<FlowWithSource> deleted = flowRepository.delete(tenantA, flowId);
        assertThat(deleted).isPresent();
        assertThat(deleted.get().isDeleted()).isTrue();
        assertThat(deleted.get().getRevision()).isEqualTo(4);
        assertThat(flowRepository.findLatestPublished(tenantA, flowId)).isEmpty();
        assertThat(flowRepository.findAll(tenantA)).isEmpty();
        assertThat(flowRepository.findByRevision(tenantA, flowId, 4, true)).isPresent();
        assertThat(flowRepository.findPreviousPublished(tenantA, flowId, 4))
            .isPresent()
            .get()
            .extracting(FlowWithSource::getRevision)
            .isEqualTo(3);
        assertThat(flowRepository.findByRevision(tenantA, flowId, 1, true)).isPresent();
        assertThat(flowRepository.findLatestPublished(tenantB, flowId)).isPresent();
    }

    /**
     * 校验 {@link ExecutionCasRepository} 的幂等插入、3 层循环元数据往返、双线程并发 {@code xmin::text} CAS 竞争、
     * 排队顺序出队、未终态子执行查询、窄列分页投影与单列输出读取。
     *
     * @throws Exception 当并发线程执行中断或超时时抛出
     */
    @Test
    void executionCasRepositorySupportsConcurrentCasLoopMetaQueueAndProjections() throws Exception {
        String tenantId = "tenant_" + StringUtil.newId();
        String otherTenant = "tenant_" + StringUtil.newId();
        String flowId = "cas_flow";
        String execId = "custom_" + StringUtil.newId();

        LoopRunMeta level1 = LoopRunMeta.from("root_exec", "loop_1", "tr_1", 0, "k1", "v1", List.of());
        LoopRunMeta level2 = level1.pushChild("loop_exec_1", "loop_2", "tr_2", 1, "k2", "v2");
        LoopRunMeta level3 = level2.pushChild("loop_exec_2", "loop_3", "tr_3", 2, "k3", "v3");

        Execution domainExec = buildExecution(tenantId, flowId, execId, State.Type.QUEUED);
        FlowAdvanceEvent startEvent = FlowAdvanceEvent.start(StringUtil.newId(), tenantId, execId, clock.nowMillis());
        ExecutionEnvelope initial = ExecutionEnvelope.from(
            domainExec,
            ExecutionKind.LOOP,
            "loop_exec_2",
            "root_exec",
            "tr_3",
            level3,
            1L,
            true,
            Map.of("summary", "pending"),
            clock.nowMillis(),
            null,
            clock.nowMillis(),
            null,
            Map.of(startEvent.eventId(), List.of(OutboundAction.advance(startEvent))),
            List.of("prev_evt_1")
        );

        boolean inserted = dslContextWrapper.transactionResult(
            cfg -> executionRepository.insertIfAbsent(DSL.using(cfg), initial)
        );
        boolean duplicate = dslContextWrapper.transactionResult(
            cfg -> executionRepository.insertIfAbsent(DSL.using(cfg), initial)
        );
        boolean otherTenantInserted = dslContextWrapper.transactionResult(
            cfg -> executionRepository.insertIfAbsent(
                DSL.using(cfg),
                ExecutionEnvelope.from(buildExecution(otherTenant, flowId, execId, State.Type.CREATED), null, Map.of(), List.of(), clock.nowMillis())
            )
        );
        assertThat(inserted).isTrue();
        assertThat(duplicate).isFalse();
        assertThat(otherTenantInserted).isTrue();

        ExecutionEnvelope loaded = executionRepository.loadEnvelope(tenantId, execId).orElseThrow();
        assertThat(loaded.snapshot()).isNotNull();
        assertThat(loaded.kind()).isEqualTo(ExecutionKind.LOOP);
        assertThat(loaded.loopRun()).isEqualTo(level3);
        assertThat(loaded.loopRun().depth()).isEqualTo(3);
        assertThat(loaded.queuedSeq()).isEqualTo(1L);
        assertThat(loaded.awaitingCaller()).isTrue();
        assertThat(loaded.pendingActions()).containsKey(startEvent.eventId());

        Optional<ExecutionEnvelope> oldestQueued = dslContextWrapper.transactionResult(
            cfg -> executionRepository.pollOldestQueued(DSL.using(cfg), tenantId, flowId)
        );
        assertThat(oldestQueued).isPresent();
        assertThat(oldestQueued.get().execution().getId()).isEqualTo(execId);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger casWins = new AtomicInteger(0);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Optional<Snapshot>>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                int workerIndex = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    Execution updatedDomain = loaded.execution().withState(State.Type.RUNNING);
                    ExecutionEnvelope candidate = loaded
                        .withExecution(updatedDomain, clock.nowMillis() + 100L + workerIndex)
                        .withLifecycleFields(null, null, Map.of("winner", workerIndex), clock.nowMillis() + 100L + workerIndex);
                    Optional<Snapshot> newSnap = dslContextWrapper.transactionResult(
                        cfg -> executionRepository.compareAndSwap(DSL.using(cfg), candidate, loaded.snapshot())
                    );
                    if (newSnap.isPresent()) {
                        casWins.incrementAndGet();
                    }
                    return newSnap;
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<Optional<Snapshot>> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(casWins.get()).isEqualTo(1);

        ExecutionEnvelope afterCas = executionRepository.loadEnvelope(tenantId, execId).orElseThrow();
        assertThat(afterCas.execution().getState().getCurrent()).isEqualTo(State.Type.RUNNING);
        assertThat(afterCas.queuedSeq()).isNull();
        assertThat(afterCas.snapshot().xmin()).isNotEqualTo(loaded.snapshot().xmin());
        assertThat(executionRepository.countActiveForFlow(tenantId, flowId)).isEqualTo(1);
        assertThat(executionRepository.findOpenChildren(tenantId, "loop_exec_2")).containsExactly(execId);

        List<ExecutionSummary> page = executionRepository.findByFlowId(tenantId, flowId, 0, 10);
        assertThat(page).hasSize(1);
        assertThat(page.get(0).id()).isEqualTo(execId);
        assertThat(page.get(0).stateCurrent()).isEqualTo(State.Type.RUNNING);
        assertThat(executionRepository.getOutputs(tenantId, execId))
            .isPresent()
            .get()
            .satisfies(outputs -> assertThat(outputs).containsKey("winner"));
    }

    /**
     * 校验 {@link ExecutionCasRepository#lockFlowConcurrency(DSLContext, String, String)} 事务顾问锁对同流程并发事务互斥生效。
     *
     * @throws Exception 当并发协调等待超时时抛出
     */
    @Test
    void advisoryLockSerializesSameTenantFlowConcurrencyCheck() throws Exception {
        String tenantId = "tenant_" + StringUtil.newId();
        String flowId = "limited_flow";
        CountDownLatch firstAcquired = new CountDownLatch(1);
        CountDownLatch allowRelease = new CountDownLatch(1);
        AtomicInteger overlapCounter = new AtomicInteger(0);
        AtomicInteger maxConcurrent = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(() -> dslContextWrapper.transaction(cfg -> {
                DSLContext dsl = DSL.using(cfg);
                executionRepository.lockFlowConcurrency(dsl, tenantId, flowId);
                int current = overlapCounter.incrementAndGet();
                maxConcurrent.accumulateAndGet(current, Math::max);
                firstAcquired.countDown();
                try {
                    allowRelease.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    overlapCounter.decrementAndGet();
                }
            }));

            assertThat(firstAcquired.await(5, TimeUnit.SECONDS)).isTrue();
            Future<?> second = pool.submit(() -> dslContextWrapper.transaction(cfg -> {
                DSLContext dsl = DSL.using(cfg);
                executionRepository.lockFlowConcurrency(dsl, tenantId, flowId);
                int current = overlapCounter.incrementAndGet();
                maxConcurrent.accumulateAndGet(current, Math::max);
                overlapCounter.decrementAndGet();
            }));

            Thread.sleep(150L);
            assertThat(second.isDone()).isFalse();
            allowRelease.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(maxConcurrent.get()).isEqualTo(1);
    }

    /**
     * 校验 {@link TaskOutputRepository} 按 {@code attempt} 隔离回执、幂等覆盖与 PostgreSQL {@code DISTINCT ON} 精准取最新尝试。
     */
    @Test
    void taskOutputRepositoryIsolatesAttemptsAndSelectsLatestPerTaskId() {
        String tenantId = "tenant_" + StringUtil.newId();
        String execId = StringUtil.newId();
        String trA = StringUtil.newId();
        String trB = StringUtil.newId();

        TaskOutputReceipt aAttempt1 = TaskOutputReceipt.from(
            tenantId, execId, "step_a", trA, 1, State.Type.FAILED, Map.of("v", 1), "boom", clock.nowMillis()
        );
        TaskOutputReceipt aAttempt2 = TaskOutputReceipt.from(
            tenantId, execId, "step_a", trA, 2, State.Type.SUCCESS, Map.of("v", 2), null, clock.nowMillis() + 10L
        );
        TaskOutputReceipt bAttempt1 = TaskOutputReceipt.from(
            tenantId, execId, "step_b", trB, 1, State.Type.SUCCESS, Map.of("ok", true), null, clock.nowMillis() + 20L
        );

        taskOutputRepository.upsertReceipt(aAttempt1);
        taskOutputRepository.upsertReceipt(aAttempt2);
        taskOutputRepository.upsertReceipt(bAttempt1);

        assertThat(taskOutputRepository.findReceipt(tenantId, trA, 1))
            .isPresent()
            .get()
            .extracting(TaskOutputReceipt::outcomeState, TaskOutputReceipt::errorMessage)
            .containsExactly(State.Type.FAILED, "boom");
        assertThat(taskOutputRepository.findReceipt(tenantId, trA, 2))
            .isPresent()
            .get()
            .extracting(TaskOutputReceipt::outcomeState, r -> r.values().get("v"))
            .containsExactly(State.Type.SUCCESS, 2);

        TaskOutputReceipt aAttempt2Updated = TaskOutputReceipt.from(
            tenantId, execId, "step_a", trA, 2, State.Type.SUCCESS, Map.of("v", 20), null, clock.nowMillis() + 30L
        );
        taskOutputRepository.upsertReceipt(aAttempt2Updated);

        Map<String, TaskOutputReceipt> latest = taskOutputRepository.findLatestByTaskIds(
            tenantId, execId, Set.of("step_a", "step_b")
        );
        assertThat(latest).containsOnlyKeys("step_a", "step_b");
        assertThat(latest.get("step_a").attempt()).isEqualTo(2);
        assertThat(latest.get("step_a").values()).containsEntry("v", 20);
        assertThat(latest.get("step_b").values()).containsEntry("ok", true);

        List<TaskOutputReceipt> traces = taskOutputRepository.findByExecutionId(tenantId, execId);
        assertThat(traces).hasSize(3);
    }

    /**
     * 校验 {@link TriggerRepository} 的配置增量同步、强企业隔离、并发 {@code xmin::text} CAS 多上游窗口汇聚与过期清理。
     *
     * @throws Exception 当并发线程异常中断时抛出
     */
    @Test
    void triggerRepositoryIsolatesTenantsMergesWindowsWithCasAndDeletesExpired() throws Exception {
        String tenantA = "tenant_" + StringUtil.newId();
        String tenantB = "tenant_" + StringUtil.newId();
        String flowId = "downstream_flow";

        TriggerRecord cronCfg = TriggerRecord.config(
            tenantA, flowId, "cron_1", "flow-cron:" + tenantA + ":" + flowId + ":cron_1",
            false, null, Map.of("cron", "0 * * * *"), clock.nowMillis()
        );
        TriggerRecord disabledCfg = TriggerRecord.config(
            tenantA, flowId, "upstream_disabled", null, true, null, Map.of("upstream", "u1"), clock.nowMillis()
        );
        TriggerRecord otherTenantCfg = TriggerRecord.config(
            tenantB, flowId, "cron_b", "flow-cron:" + tenantB + ":" + flowId + ":cron_b",
            false, null, Map.of("cron", "0 * * * *"), clock.nowMillis()
        );

        triggerRepository.upsertConfigs(tenantA, flowId, List.of(cronCfg, disabledCfg));
        triggerRepository.upsertConfigs(tenantB, flowId, List.of(otherTenantCfg));

        assertThat(triggerRepository.findConfig(tenantA, flowId, "cron_1")).isPresent();
        assertThat(triggerRepository.findAllConfigsByFlow(tenantA, flowId))
            .extracting(TriggerRecord::triggerId)
            .containsExactly("cron_1", "upstream_disabled");
        assertThat(triggerRepository.findEnabledConfigsByTenant(tenantA))
            .extracting(TriggerRecord::triggerId)
            .containsExactly("cron_1");

        String windowKey = "win_" + StringUtil.newId();
        long expireAt = clock.nowMillis() + 60_000L;
        TriggerRecord part1 = TriggerRecord.window(
            tenantA, flowId, "multi_1", windowKey, expireAt, Map.of("up_a", "exec_a"), clock.nowMillis()
        );
        TriggerRecord part2 = TriggerRecord.window(
            tenantA, flowId, "multi_1", windowKey, expireAt, Map.of("up_b", "exec_b"), clock.nowMillis()
        );

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int matchedCount = 0;
        try {
            Future<TriggerRepository.WindowMergeResult> f1 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return triggerRepository.mergeMultiConditionWindow(
                    part1,
                    payload -> payload.containsKey("up_a") && payload.containsKey("up_b")
                );
            });
            Future<TriggerRepository.WindowMergeResult> f2 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return triggerRepository.mergeMultiConditionWindow(
                    part2,
                    payload -> payload.containsKey("up_a") && payload.containsKey("up_b")
                );
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            if (f1.get(10, TimeUnit.SECONDS).matched()) {
                matchedCount++;
            }
            if (f2.get(10, TimeUnit.SECONDS).matched()) {
                matchedCount++;
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(matchedCount).isEqualTo(1);

        TriggerRepository.WindowMergeResult duplicateAfterMatch = triggerRepository.mergeMultiConditionWindow(
            part1,
            payload -> payload.containsKey("up_a") && payload.containsKey("up_b")
        );
        assertThat(duplicateAfterMatch.matched()).isFalse();

        // 验证窗口过期后同 windowKey 自动重置且滑动窗口 resetOnMatch=true 支持连续轮次汇聚，when=false 不锁死
        clock.setMillis(expireAt + 5_000L);
        TriggerRecord sliding1 = TriggerRecord.window(
            tenantA, flowId, "multi_1", windowKey, clock.nowMillis() + 30_000L, Map.of("up_a", "exec_a2"), clock.nowMillis()
        );
        TriggerRepository.WindowMergeResult resetAfterExpire = triggerRepository.mergeMultiConditionWindow(
            sliding1,
            payload -> payload.containsKey("up_a") && payload.containsKey("up_b"),
            true
        );
        assertThat(resetAfterExpire.matched()).isFalse();

        TriggerRecord sliding2 = TriggerRecord.window(
            tenantA, flowId, "multi_1", windowKey, clock.nowMillis() + 30_000L, Map.of("up_b", "exec_b2"), clock.nowMillis()
        );
        // 模拟 when=false 导致谓词返回 false，绝不封存锁死窗口
        TriggerRepository.WindowMergeResult blockedByWhen = triggerRepository.mergeMultiConditionWindow(
            sliding2,
            payload -> false,
            true
        );
        assertThat(blockedByWhen.matched()).isFalse();

        TriggerRepository.WindowMergeResult matchedSliding = triggerRepository.mergeMultiConditionWindow(
            sliding2,
            payload -> payload.containsKey("up_a") && payload.containsKey("up_b"),
            true
        );
        assertThat(matchedSliding.matched()).isTrue();
        assertThat(matchedSliding.record().statePayload()).containsKeys("up_a", "up_b");

        assertThat(triggerRepository.deleteExpiredWindows(clock.nowMillis() + 10_000L)).isEqualTo(0);
        assertThat(triggerRepository.deleteExpiredWindows(clock.nowMillis() + 40_000L)).isGreaterThanOrEqualTo(1);
    }

    /**
     * 校验 {@link OutboundDispatchCoordinator} 正常投递与 CAS 销账（含 32 条去重窗截断）以及 C2 崩溃后滞留恢复。
     */
    @Test
    void outboundDispatchCoordinatorClearsPendingAndRecoversStaleC2Crash() {
        String tenantId = "tenant_" + StringUtil.newId();
        String flowId = "dispatch_flow";
        String execId = StringUtil.newId();
        String eventId = StringUtil.newId();

        List<String> fullRecent = new ArrayList<>();
        for (int i = 0; i < ExecutionEnvelope.MAX_RECENT_EVENT_IDS; i++) {
            fullRecent.add("old_evt_" + i);
        }

        FlowTaskDispatchEvent taskEvt = FlowTaskDispatchEvent.from(
            StringUtil.newId(), tenantId, execId, flowId, 1, "t1", StringUtil.newId(), 1,
            "user_1", 30_000L, Map.of("k", "v"), Map.of(), null, Map.of(), clock.nowMillis()
        );
        DelayRequest delayReq = DelayRequest.from(
            DelayRequest.delayWorkflowId(tenantId, execId, "tr_pause", "d1"),
            tenantId, execId, "tr_pause", "d1", clock.nowMillis() + 60_000L, "PAUSE_TIMEOUT"
        );
        String childExecId = StringUtil.newId();
        String childPayloadJson = "{\"childExecutionId\":\"" + childExecId + "\"}";
        List<OutboundAction> actions = List.of(
            OutboundAction.task(taskEvt),
            OutboundAction.scheduleDelay(delayReq),
            OutboundAction.spawnChild(childExecId, childPayloadJson)
        );

        ExecutionEnvelope envelope = ExecutionEnvelope.from(
            buildExecution(tenantId, flowId, execId, State.Type.RUNNING),
            null,
            Map.of(eventId, actions),
            fullRecent,
            clock.nowMillis()
        );
        boolean inserted = dslContextWrapper.transactionResult(
            cfg -> executionRepository.insertIfAbsent(DSL.using(cfg), envelope)
        );
        assertThat(inserted).isTrue();

        transport.setBeforePublishHook(() -> {
            throw new IllegalStateException("simulated C2 crash before pulsar publish");
        });
        assertThatThrownBy(() -> dispatchCoordinator.dispatchAndClearPending(tenantId, execId, eventId, actions))
            .isInstanceOf(IllegalStateException.class);

        ExecutionEnvelope stillPending = executionRepository.loadEnvelope(tenantId, execId).orElseThrow();
        assertThat(stillPending.hasPendingEvent(eventId)).isTrue();
        assertThat(stillPending.hasCompletedEvent(eventId)).isFalse();

        transport.setBeforePublishHook(null);
        clock.advanceMillis(OutboundDispatchCoordinator.DEFAULT_STALE_THRESHOLD_MILLIS + 1000L);
        int recovered = dispatchCoordinator.recoverStalePendingActions();
        assertThat(recovered).isGreaterThanOrEqualTo(1);

        assertThat(transport.taskEvents()).hasSize(1);
        assertThat(timer.activeDelays()).containsKey(delayReq.workflowId());
        assertThat(spawnedChildPayloads).containsExactly(childPayloadJson);

        ExecutionEnvelope cleared = executionRepository.loadEnvelope(tenantId, execId).orElseThrow();
        assertThat(cleared.pendingActions()).isEmpty();
        assertThat(cleared.hasCompletedEvent(eventId)).isTrue();
        assertThat(cleared.recentEventIds()).hasSize(ExecutionEnvelope.MAX_RECENT_EVENT_IDS);
        assertThat(cleared.recentEventIds()).doesNotContain("old_evt_0");
        assertThat(cleared.recentEventIds().get(ExecutionEnvelope.MAX_RECENT_EVENT_IDS - 1)).isEqualTo(eventId);
    }

    /**
     * 构造用于持久化测试的最小 {@link FlowWithSource} 实例。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param draft 是否草稿
     * @param disabled 是否禁用
     * @param source 原始定义文本
     * @return 构建完成的 {@link FlowWithSource}
     */
    private FlowWithSource buildFlow(String tenantId, String flowId, boolean draft, boolean disabled, String source) {
        return FlowWithSource.builder()
            .tenantId(tenantId)
            .id(flowId)
            .revision(1)
            .draft(draft)
            .disabled(disabled)
            .deleted(false)
            .tasks(List.of())
            .source(source)
            .build();
    }

    /**
     * 构造用于持久化测试的最小 {@link Execution} 实例。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param executionId 执行实例编号
     * @param stateType 当前状态枚举
     * @return 构建完成的 {@link Execution}
     */
    private Execution buildExecution(String tenantId, String flowId, String executionId, State.Type stateType) {
        return Execution.builder()
            .tenantId(tenantId)
            .id(executionId)
            .flowId(flowId)
            .flowRevision(1)
            .state(new State(stateType))
            .inputs(Map.of("in", "val"))
            .variables(Map.of("v", 1))
            .taskRunList(List.of())
            .build();
    }
}
