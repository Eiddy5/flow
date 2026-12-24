package org.flow.core.scenarios;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.GenericFlow;
import org.flow.core.models.flows.State;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionSummary;
import org.flow.core.runtime.model.FlowCheckBlockedException;
import org.flow.core.runtime.runner.FlowTaskRunner;
import org.flow.core.runtime.runner.TaskExecutionOutcome;
import org.flow.core.scenarios.RealPostgresFlowScenarioHarness.HostSession;
import org.flow.core.scenarios.RealPostgresFlowScenarioHarness.ScenarioProbeTask;
import org.flow.core.services.FlowWebhookService;
import org.flow.core.utils.ListUtils;
import org.flow.plugin.api.exceptions.FlowNodeException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.paas.common.util.StringUtil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 PostgreSQL 17 持久化场景测试（域 F 运行时主动控制/竞态、域 G 错误与三级重试治理、域 H 自动触发与外部回调）：
 * 完整覆盖 {@code INT-01} ~ {@code INT-25}、{@code ERR-01} ~ {@code ERR-09}、{@code TRG-01} ~ {@code TRG-08}。
 */
class FlowInterventionErrorAndTriggerScenarioTest {
    private static RealPostgresFlowScenarioHarness harness;

    /**
     * 启动独立随机 PostgreSQL 17 schema 与真实 Micronaut 生产上下文。
     */
    @BeforeAll
    static void startHarness() {
        harness = RealPostgresFlowScenarioHarness.start();
    }

    /**
     * 关闭生产上下文并彻底删除本次测试创建的独立 schema。
     */
    @AfterAll
    static void stopHarness() {
        if (harness != null) {
            harness.close();
        }
    }

    /**
     * 每个用例前清空内存待处理队列、传输记录与计时器，确保用例间零干扰。
     */
    @BeforeEach
    void resetRuntimeQueues() {
        harness.clearPendingQueues();
        harness.transport().clear();
        harness.timer().clear();
    }

    /**
     * 覆盖 {@code INT-01}、{@code INT-02}、{@code INT-03}：
     * 验证运行中主动暂停（在途步骤平稳收尾、后续不派发）与恢复轨迹，主动暂停中终止后拒绝恢复，
     * 以及非 {@code RUNNING} 拒绝 {@code pause}、非 {@code PAUSED} 或错误 {@code taskRunId} 拒绝 {@code resume}。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void int01ToInt03_manualPauseResumeKillAndSyncInvalidStateRejections() throws Exception {
        String tenantId = "t_int01_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "ops-alice");
        String stepProbe = "p_int01_" + StringUtil.newId();

        ScenarioProbeTask.register(stepProbe, (inv, ctx, rc) -> Map.of("step", rc.render("{{ task.id }}")));

        try {
            String twoStepYaml = """
                id: manual_pause_flow
                variables:
                  concurrency:
                    limit: 1
                    behavior: QUEUE
                tasks:
                  - id: s1
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                  - id: s2
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(stepProbe, stepProbe);
            harness.flowService().create(session, twoStepYaml);

            // INT-01: s1 在途时主动 pause -> s1 平稳收尾，s2 不派发 -> resume 后经 PAUSED -> RESTARTED -> RUNNING -> SUCCESS
            Execution exec1 = harness.executionService().create(session, "manual_pause_flow", null, Map.of());
            harness.drainAdvanceOnly();
            assertThat(harness.pendingTaskCount()).isEqualTo(1);
            // 在 RUNNING 态发起主动 pause
            Execution paused1 = harness.executionService().pause(session, exec1.getId());
            assertThat(paused1.getState().getCurrent()).isEqualTo(State.Type.PAUSED);

            // INT-03: 已 PAUSED 时再次 pause 同步拒绝
            assertThatThrownBy(() -> harness.executionService().pause(session, exec1.getId()))
                .isInstanceOf(IllegalStateException.class);

            // 放行在途的 s1，s2 不得派发，实例保持 PAUSED
            harness.drainAll();
            Execution mid1 = requireExecution(session, exec1.getId());
            assertThat(mid1.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            assertThat(findSingleTaskRun(mid1, "s1").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(taskIds(mid1)).doesNotContain("s2");

            // INT-03: 对主动暂停实例传入错误的 taskRunId 同步拒绝
            assertThatThrownBy(() -> harness.executionService().resume(session, exec1.getId(), "non_existent_tr", Map.of()))
                .isInstanceOf(IllegalStateException.class);

            // 正常恢复推进 s2 至 SUCCESS
            harness.executionService().resume(session, exec1.getId(), Map.of());
            harness.drainAll();
            Execution done1 = requireExecution(session, exec1.getId());
            assertThat(done1.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(done1.getState().getHistories()).extracting(State.History::getState)
                .containsSubsequence(State.Type.RUNNING, State.Type.PAUSED, State.Type.RESTARTED, State.Type.RUNNING, State.Type.SUCCESS);
            assertThat(taskIds(done1)).contains("s1", "s2");
            harness.assertGlobalInvariants(tenantId, exec1.getId());

            // INT-03: 终态 SUCCESS 拒绝 pause 与 resume
            assertThatThrownBy(() -> harness.executionService().pause(session, exec1.getId()))
                .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> harness.executionService().resume(session, exec1.getId(), Map.of()))
                .isInstanceOf(IllegalStateException.class);

            // INT-02 & INT-03: 主动暂停中 kill -> 收敛 KILLED，后续 resume 同步拒绝；排队中实例拒绝 pause/resume
            Execution exec2 = harness.executionService().create(session, "manual_pause_flow", null, Map.of());
            harness.drainAdvanceOnly();
            // 同流程并发上限=1，再启动一个排队中实例 execQueued 验证 INT-03
            Execution execQueued = harness.executionService().create(session, "manual_pause_flow", null, Map.of());
            assertThat(execQueued.getState().getCurrent()).isEqualTo(State.Type.QUEUED);
            assertThatThrownBy(() -> harness.executionService().pause(session, execQueued.getId()))
                .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> harness.executionService().resume(session, execQueued.getId(), Map.of()))
                .isInstanceOf(IllegalStateException.class);
            // RUNNING 态的 exec2 拒绝 resume
            assertThatThrownBy(() -> harness.executionService().resume(session, exec2.getId(), Map.of()))
                .isInstanceOf(IllegalStateException.class);

            harness.executionService().pause(session, exec2.getId());
            harness.executionService().kill(session, exec2.getId());
            harness.drainAll();
            Execution killed2 = requireExecution(session, exec2.getId());
            assertThat(killed2.getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(taskIds(killed2)).doesNotContain("s2");
            assertThatThrownBy(() -> harness.executionService().resume(session, exec2.getId(), Map.of()))
                .isInstanceOf(IllegalStateException.class);
            harness.assertGlobalInvariants(tenantId, exec2.getId());
            // execQueued 出队后已自动跑完
            assertThat(requireExecution(session, execQueued.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, execQueued.getId());
        } finally {
            ScenarioProbeTask.unregister(stepProbe);
        }
    }

    /**
     * 覆盖 {@code INT-04} ~ {@code INT-09}、{@code INT-14}：
     * 验证阻塞长耗时步骤实时中断与 {@link FlowTaskRunner} 终止缓存防漏杀、刚创建即终止、单/多暂停带兜底终止防复活、
     * 并行混合态终止保护已成功分支、并行暂停展开竞态窗口终止、无尾任务并行等待在途回报收敛，以及终态重复终止幂等。
     *
     * @throws Exception 当流程解析或并发执行异常时抛出
     */
    @Test
    void int04ToInt09_int14_killAcrossRunningCreatedPausedMixedRaceAndIdempotent() throws Exception {
        String tenantId = "t_int04_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "ops-kill");
        String blockingProbe = "p_block04_" + StringUtil.newId();
        String normalProbe = "p_norm04_" + StringUtil.newId();
        String onPauseProbe = "p_onp08_" + StringUtil.newId();
        CountDownLatch startedLatch = new CountDownLatch(1);
        AtomicBoolean interruptedFlag = new AtomicBoolean(false);
        ExecutorService pool = Executors.newSingleThreadExecutor();

        ScenarioProbeTask.register(blockingProbe, (inv, ctx, rc) -> {
            startedLatch.countDown();
            try {
                Thread.sleep(30_000L);
            } catch (InterruptedException e) {
                interruptedFlag.set(true);
                Thread.currentThread().interrupt();
                throw e;
            }
            return Map.of("finished", true);
        });
        ScenarioProbeTask.register(normalProbe, (inv, ctx, rc) -> Map.of("ok", rc.render("{{ task.id }}")));
        ScenarioProbeTask.register(onPauseProbe, (inv, ctx, rc) -> Map.of("notified", true));

        try {
            // INT-04: 运行中真实阻塞步骤被 kill() + KILL 广播中断，验证 FlowTaskRunner 终止缓存与后续步不执行
            String blockingYaml = """
                id: int04_blocking
                tasks:
                  - id: long_task
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                  - id: never_after_kill
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(blockingProbe, normalProbe);
            harness.flowService().create(session, blockingYaml);
            Execution exec04 = harness.executionService().create(session, "int04_blocking", null, Map.of());
            harness.drainAdvanceOnly();
            FlowTaskDispatchEvent longEvt = harness.pollNextTask().orElseThrow();

            Future<TaskExecutionOutcome> runningFuture = pool.submit(() -> harness.taskRunner().execute(longEvt));
            assertThat(startedLatch.await(5, TimeUnit.SECONDS)).isTrue();

            Execution killing04 = harness.executionService().kill(session, exec04.getId());
            assertThat(killing04.getState().getCurrent()).isEqualTo(State.Type.KILLING);
            // 泵动 KILL 广播实时中断工作线程
            harness.drainControlOnly();
            TaskExecutionOutcome outcome = runningFuture.get(5, TimeUnit.SECONDS);
            assertThat(interruptedFlag.get()).isTrue();
            assertThat(outcome.outcomeState()).isEqualTo(State.Type.KILLED);
            assertThat(harness.taskRunner().isExecutionKilled(tenantId, exec04.getId())).isTrue();

            harness.drainAll();
            Execution done04 = requireExecution(session, exec04.getId());
            assertThat(done04.getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(taskIds(done04)).doesNotContain("never_after_kill");
            harness.assertGlobalInvariants(tenantId, exec04.getId());

            // 额外验证 FlowTaskRunner 本地终止缓存防漏杀：对已终止实例再次投递任务被直接拦截且不执行业务代码
            int countBeforeStale = ScenarioProbeTask.invocationCount(normalProbe);
            FlowTaskDispatchEvent lateDispatch = FlowTaskDispatchEvent.from(
                StringUtil.newId(),
                tenantId,
                exec04.getId(),
                "int04_blocking",
                1,
                "late_task",
                "tr_late_" + StringUtil.newId(),
                1,
                "ops-kill",
                5_000L,
                Map.of(),
                Map.of(),
                null,
                Map.of(),
                harness.clock().nowMillis()
            );
            TaskExecutionOutcome intercepted = harness.taskRunner().execute(lateDispatch);
            assertThat(intercepted.outcomeState()).isEqualTo(State.Type.KILLED);
            assertThat(ScenarioProbeTask.invocationCount(normalProbe)).isEqualTo(countBeforeStale);

            // INT-14: 对已终态 KILLED 重复 kill() 幂等无副作用（不改结束时间、不增步骤、不发新控制广播）
            int controlCountBefore = harness.transport().controlEvents().size();
            Instant endBefore = done04.getState().getEndDate().orElseThrow();
            Execution idempotentKill = harness.executionService().kill(session, exec04.getId());
            assertThat(idempotentKill.getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(idempotentKill.getState().getEndDate().orElseThrow()).isEqualTo(endBefore);
            assertThat(harness.transport().controlEvents()).hasSize(controlCountBefore);

            // INT-05: 刚创建尚未启动首个步骤（不 drainAdvance）即收到 kill() -> 不丢信号直接收敛 KILLED
            Execution exec05 = harness.executionService().create(session, "int04_blocking", null, Map.of());
            harness.executionService().kill(session, exec05.getId());
            harness.drainAll();
            Execution done05 = requireExecution(session, exec05.getId());
            assertThat(done05.getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(ListUtils.emptyOnNull(done05.getTaskRunList())).isEmpty();
            harness.assertGlobalInvariants(tenantId, exec05.getId());

            // INT-06: 并行多暂停（含 Pause 自身 errors/finally）被 kill() 收敛 KILLED，不触发 errors/finally/下游且拒绝恢复
            String int06Yaml = """
                id: int06_multi_pause_kill
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: p1
                        type: org.flow.plugin.core.flow.Pause
                        errors:
                          - id: p1_err
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                        finally:
                          - id: p1_fin
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                      - id: p2
                        type: org.flow.plugin.core.flow.Pause
                  - id: after_p
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(normalProbe, normalProbe, normalProbe);
            harness.flowService().create(session, int06Yaml);
            Execution exec06 = harness.executionService().create(session, "int06_multi_pause_kill", null, Map.of());
            harness.drainAll();
            TaskRun p1Run = findSingleTaskRun(requireExecution(session, exec06.getId()), "p1");
            harness.executionService().kill(session, exec06.getId());
            harness.drainAll();
            Execution done06 = requireExecution(session, exec06.getId());
            assertThat(done06.getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(taskIds(done06)).doesNotContain("p1_err", "p1_fin", "after_p");
            assertThatThrownBy(() -> harness.executionService().resume(session, exec06.getId(), p1Run.getId(), Map.of()))
                .isInstanceOf(IllegalStateException.class);
            harness.assertGlobalInvariants(tenantId, exec06.getId());

            // INT-07 & INT-09: 并行混合态（已成功分支 + 在途分支 + 暂停中分支，无尾任务）收到 kill()
            // 验证：在途步骤回报前保持 KILLING，回报后已成功分支保持 SUCCESS、其余收敛 KILLED
            String int07Yaml = """
                id: int07_09_mixed_par
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: fast_ok
                        type: org.flow.plugin.core.debug.Return
                        format: "already-ok"
                      - id: in_flight_branch
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                      - id: paused_branch
                        type: org.flow.plugin.core.flow.Pause
                """.formatted(normalProbe);
            harness.flowService().create(session, int07Yaml);
            Execution exec07 = harness.executionService().create(session, "int07_09_mixed_par", null, Map.of());
            harness.drainAdvanceOnly();
            // fast_ok 已内联 SUCCESS，paused_branch 已 PAUSED，in_flight_branch 仍在任务队列等待执行
            FlowTaskDispatchEvent inflightEvt = harness.pollNextTask().orElseThrow();
            Execution killing07 = harness.executionService().kill(session, exec07.getId());
            // INT-09: 在途步骤未回报前必须处于 KILLING 而不提前终结
            assertThat(killing07.getState().getCurrent()).isEqualTo(State.Type.KILLING);
            harness.drainControlOnly();
            // 此时放回并处理在途事件（命中本地终止缓存回报 KILLED）
            harness.enqueueTask(inflightEvt);
            harness.drainAll();
            Execution done07 = requireExecution(session, exec07.getId());
            assertThat(done07.getState().getCurrent()).isEqualTo(State.Type.KILLED);
            // INT-07: 已成功分支必须保持 SUCCESS 不被篡改
            assertThat(findSingleTaskRun(done07, "fast_ok").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(done07, "paused_branch").getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(findSingleTaskRun(done07, "in_flight_branch").getState().getCurrent()).isEqualTo(State.Type.KILLED);
            harness.assertGlobalInvariants(tenantId, exec07.getId());

            // INT-08: 并行竞态窗口（分支 1 已 PAUSED，分支 2 前置步尚在途后紧跟带 onPause 的 Pause）收到 kill()
            // 绝不被分支 2 反写回 PAUSED 且绝不派发分支 2 的 onPause
            String int08Yaml = """
                id: int08_pause_race
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: b1_pause
                        type: org.flow.plugin.core.flow.Pause
                      - id: b2_seq
                        type: org.flow.plugin.core.flow.Sequential
                        tasks:
                          - id: b2_pre
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                          - id: b2_pause
                            type: org.flow.plugin.core.flow.Pause
                            onPause:
                              id: b2_onpause
                              type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                              probeKey: "%s"
                """.formatted(normalProbe, onPauseProbe);
            harness.flowService().create(session, int08Yaml);
            Execution exec08 = harness.executionService().create(session, "int08_pause_race", null, Map.of());
            harness.drainAdvanceOnly();
            FlowTaskDispatchEvent preEvt = harness.pollNextTask().orElseThrow();
            // b1_pause 已 PAUSED，此时执行 b2_pre 生成 TASK_RESULT 推进事件但尚未消化，紧接着 kill()
            harness.taskRunner().execute(preEvt);
            harness.executionService().kill(session, exec08.getId());
            harness.drainAll();
            Execution done08 = requireExecution(session, exec08.getId());
            assertThat(done08.getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(taskIds(done08)).doesNotContain("b2_pause", "b2_onpause");
            assertThat(ScenarioProbeTask.invocationCount(onPauseProbe)).isZero();
            harness.assertGlobalInvariants(tenantId, exec08.getId());
        } finally {
            pool.shutdownNow();
            ScenarioProbeTask.unregister(blockingProbe);
            ScenarioProbeTask.unregister(normalProbe);
            ScenarioProbeTask.unregister(onPauseProbe);
        }
    }

    /**
     * 覆盖 {@code INT-10}、{@code INT-11}、{@code INT-12}、{@code INT-13}：
     * 验证 {@code Loop} 与 {@code LoopUntil} 中途级联终止、重试退避窗口内终止防再试、
     * 单层/并行/三层嵌套子流程级联终止零孤儿，以及反向仅终止同步子流程对父流程的传播影响。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void int10ToInt13_killCascadeLoopRetryBackoffAndSubflowsAndReverseChildKill() throws Exception {
        String tenantId = "t_int10_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "ops-cascade");
        String retryProbe = "p_ret11_" + StringUtil.newId();
        AtomicInteger retryCalls = new AtomicInteger(0);

        ScenarioProbeTask.register(retryProbe, (inv, ctx, rc) -> {
            retryCalls.incrementAndGet();
            throw FlowNodeException.retryable("TEMP", "retryable boom");
        });

        try {
            // INT-10a: Loop 中途多子实例挂起收到 kill() -> 级联终止所有子实例且不再派发后续轮次
            String loopKillYaml = """
                id: int10_loop_kill
                tasks:
                  - id: lp
                    type: org.flow.plugin.core.flow.Loop
                    values: ["a", "b", "c", "d"]
                    concurrencyLimit: 2
                    tasks:
                      - id: iter_p
                        type: org.flow.plugin.core.flow.Pause
                """;
            harness.flowService().create(session, loopKillYaml);
            Execution exec10a = harness.executionService().create(session, "int10_loop_kill", null, Map.of());
            harness.drainAll();
            List<String> openLoopKids = harness.executionRepository().findOpenChildren(tenantId, exec10a.getId());
            assertThat(openLoopKids).hasSize(2);
            harness.executionService().kill(session, exec10a.getId());
            harness.drainAll();
            assertThat(requireExecution(session, exec10a.getId()).getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(harness.executionRepository().findOpenChildren(tenantId, exec10a.getId())).isEmpty();
            for (String kidId : openLoopKids) {
                assertThat(requireExecution(session, kidId).getState().getCurrent()).isEqualTo(State.Type.KILLED);
                harness.assertGlobalInvariants(tenantId, kidId);
            }
            harness.assertGlobalInvariants(tenantId, exec10a.getId());

            // INT-10b: LoopUntil 在轮询间隔等待中收到 kill() -> 收敛 KILLED，原间隔到期后绝不开启下一轮
            String luKillYaml = """
                id: int10_lu_kill
                tasks:
                  - id: lu
                    type: org.flow.plugin.core.flow.LoopUntil
                    condition: "{{ false }}"
                    checkFrequency:
                      interval: PT10S
                      maxIterations: 5
                    tasks:
                      - id: tick
                        type: org.flow.plugin.core.debug.Return
                        format: "t={{ outputs.lu.iterationCount }}"
                """;
            harness.flowService().create(session, luKillYaml);
            Execution exec10b = harness.executionService().create(session, "int10_lu_kill", null, Map.of());
            harness.drainAll();
            harness.executionService().kill(session, exec10b.getId());
            harness.drainAll();
            harness.advanceClockAndFireDueDelays(20_000L);
            assertThat(requireExecution(session, exec10b.getId()).getState().getCurrent()).isEqualTo(State.Type.KILLED);
            harness.assertGlobalInvariants(tenantId, exec10b.getId());

            // INT-11: 长退避重试等待窗口内收到 kill() -> 收敛 KILLED，到期后绝不发起第 2 次尝试
            String retryKillYaml = """
                id: int11_retry_kill
                tasks:
                  - id: retry_step
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                    retry:
                      type: constant
                      interval: PT60S
                      maxAttempts: 3
                """.formatted(retryProbe);
            harness.flowService().create(session, retryKillYaml);
            Execution exec11 = harness.executionService().create(session, "int11_retry_kill", null, Map.of());
            harness.drainAll();
            assertThat(retryCalls.get()).isEqualTo(1);
            assertThat(findSingleTaskRun(requireExecution(session, exec11.getId()), "retry_step").getState().getCurrent())
                .isEqualTo(State.Type.RETRYING);
            harness.executionService().kill(session, exec11.getId());
            harness.drainAll();
            // 推进时钟越过原 60s 退避窗口
            harness.advanceClockAndFireDueDelays(120_000L);
            assertThat(requireExecution(session, exec11.getId()).getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(retryCalls.get()).isEqualTo(1);
            harness.assertGlobalInvariants(tenantId, exec11.getId());

            // INT-12: 三层嵌套子流程（父 -> 子 -> 孙含暂停）被父流程 kill() 逐层向下级联终止，零孤儿
            harness.flowService().create(session, """
                id: int12_grand
                tasks:
                  - id: gp
                    type: org.flow.plugin.core.flow.Pause
                """);
            harness.flowService().create(session, """
                id: int12_mid
                tasks:
                  - id: call_g
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: int12_grand
                    wait: true
                """);
            harness.flowService().create(session, """
                id: int12_top
                tasks:
                  - id: call_m
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: int12_mid
                    wait: true
                """);
            Execution top12 = harness.executionService().create(session, "int12_top", null, Map.of());
            harness.drainAll();
            String mid12Id = harness.executionRepository().findOpenChildren(tenantId, top12.getId()).getFirst();
            String grand12Id = harness.executionRepository().findOpenChildren(tenantId, mid12Id).getFirst();
            harness.executionService().kill(session, top12.getId());
            harness.drainAll();
            assertThat(requireExecution(session, top12.getId()).getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(requireExecution(session, mid12Id).getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(requireExecution(session, grand12Id).getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(harness.executionRepository().findOpenChildren(tenantId, top12.getId())).isEmpty();
            assertThat(harness.executionRepository().findOpenChildren(tenantId, mid12Id)).isEmpty();
            harness.assertGlobalInvariants(tenantId, top12.getId());
            harness.assertGlobalInvariants(tenantId, mid12Id);
            harness.assertGlobalInvariants(tenantId, grand12Id);

            // INT-13: 反向仅终止子流程 -> 父开启 transmitFailed 时收敛 FAILED 并中断 CANCEL 兄弟；关闭时父继续
            harness.flowService().create(session, """
                id: int13_parent_prop
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    onChildFailure: CANCEL
                    tasks:
                      - id: call_sub
                        type: org.flow.plugin.core.flow.Subflow
                        flowId: int12_grand
                        wait: true
                        transmitFailed: true
                      - id: sib_pause
                        type: org.flow.plugin.core.flow.Pause
                """);
            Execution parent13Prop = harness.executionService().create(session, "int13_parent_prop", null, Map.of());
            harness.drainAll();
            String sub13Id = harness.executionRepository().findOpenChildren(tenantId, parent13Prop.getId()).getFirst();
            harness.executionService().kill(session, sub13Id);
            harness.drainAll();
            assertThat(requireExecution(session, sub13Id).getState().getCurrent()).isEqualTo(State.Type.KILLED);
            Execution done13Prop = requireExecution(session, parent13Prop.getId());
            assertThat(done13Prop.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(findSingleTaskRun(done13Prop, "sib_pause").getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
            harness.assertGlobalInvariants(tenantId, parent13Prop.getId());
            harness.assertGlobalInvariants(tenantId, sub13Id);

            harness.flowService().create(session, """
                id: int13_parent_noprop
                tasks:
                  - id: call_sub
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: int12_grand
                    wait: true
                    transmitFailed: false
                  - id: after_sub_kill
                    type: org.flow.plugin.core.debug.Return
                    format: "parent-survived"
                """);
            Execution parent13NoProp = harness.executionService().create(session, "int13_parent_noprop", null, Map.of());
            harness.drainAll();
            String sub13NoPropId = harness.executionRepository().findOpenChildren(tenantId, parent13NoProp.getId()).getFirst();
            harness.executionService().kill(session, sub13NoPropId);
            harness.drainAll();
            Execution done13NoProp = requireExecution(session, parent13NoProp.getId());
            assertThat(done13NoProp.getState().getCurrent()).isIn(State.Type.SUCCESS, State.Type.WARNING);
            assertThat(taskIds(done13NoProp)).contains("after_sub_kill");
            harness.assertGlobalInvariants(tenantId, parent13NoProp.getId());
        } finally {
            ScenarioProbeTask.unregister(retryProbe);
        }
    }

    /**
     * 覆盖 {@code INT-15} ~ {@code INT-20}、{@code INT-25}：
     * 验证失败原位 {@code restart()}（原版本与兼容新版本复用编号不重跑已成功步骤）、不兼容新版本同步拒绝
     * {@link IllegalStateException}、{@code Subflow.restartBehavior} 区分 {@code RETRY_FAILED} 与
     * {@code NEW_EXECUTION}、{@code Dag} 失败重启修复、非 {@code FAILED} 拒绝重启，
     * 以及 {@code replay()} 多级血缘追溯与并行/依赖图单分支重放复用未受影响兄弟产出。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void int15ToInt20_int25_restartCompatibilitySubflowBehaviorDagRepairAndReplayLineage() throws Exception {
        String tenantId = "t_int15_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "ops-restart");
        String stableProbe = "p_stable15_" + StringUtil.newId();
        String fixableProbe = "p_fix15_" + StringUtil.newId();
        String subFixProbe = "p_subfix16_" + StringUtil.newId();
        String replayLeftProbe = "p_rleft20_" + StringUtil.newId();
        String replayRightProbe = "p_rright20_" + StringUtil.newId();
        AtomicBoolean allowFixableSuccess = new AtomicBoolean(false);
        AtomicBoolean allowSubSuccess = new AtomicBoolean(false);

        ScenarioProbeTask.register(stableProbe, (inv, ctx, rc) -> Map.of("stable", "v-" + inv));
        ScenarioProbeTask.register(fixableProbe, (inv, ctx, rc) -> {
            if (!allowFixableSuccess.get()) {
                throw FlowNodeException.permanent("FAIL_ONCE", "fail before restart");
            }
            return Map.of("fixed", true);
        });
        ScenarioProbeTask.register(subFixProbe, (inv, ctx, rc) -> {
            if (!allowSubSuccess.get()) {
                throw FlowNodeException.permanent("SUB_FAIL", "sub fails first time");
            }
            return Map.of("subFixed", true);
        });
        ScenarioProbeTask.register(replayLeftProbe, (inv, ctx, rc) -> Map.of("leftRun", inv));
        ScenarioProbeTask.register(replayRightProbe, (inv, ctx, rc) -> Map.of("rightRun", inv));

        try {
            // INT-15 & INT-25 & INT-18: 原位 restart 兼容新版本 vs 不兼容新版本同步拒绝 vs 非 FAILED 拒绝
            String v1Yaml = """
                id: restartable_flow
                tasks:
                  - id: s1_stable
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                  - id: s2_flaky
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                  - id: s3_tail
                    type: org.flow.plugin.core.debug.Return
                    format: "v1-tail:{{ outputs.s1_stable.values.stable }}"
                outputs:
                  - id: tail_out
                    type: STRING
                    value: "{{ outputs.s3_tail.value }}"
                """.formatted(stableProbe, fixableProbe);
            // v2 兼容：保留已成功步骤 s1_stable，更新 s3_tail 格式
            String v2CompatYaml = v1Yaml.replace("v1-tail:", "v2-tail:");
            // v3 不兼容：移除已成功步骤 s1_stable
            String v3IncompatYaml = """
                id: restartable_flow
                tasks:
                  - id: s2_flaky
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(fixableProbe);
            harness.flowService().create(session, v1Yaml);
            harness.flowService().update(session, "restartable_flow", 1, v2CompatYaml);
            harness.flowService().update(session, "restartable_flow", 2, v3IncompatYaml);

            Execution failedExec = harness.executionService().create(session, "restartable_flow", 1, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, failedExec.getId()).getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(ScenarioProbeTask.invocationCount(stableProbe)).isEqualTo(1);

            // INT-25: 指定不兼容新版本 v3 同步拒绝 IllegalStateException，原实例状态/版本零变更
            assertThatThrownBy(() -> harness.executionService().restart(session, failedExec.getId(), 3))
                .isInstanceOf(IllegalStateException.class);
            Execution unchangedAfterIncompat = requireExecution(session, failedExec.getId());
            assertThat(unchangedAfterIncompat.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(unchangedAfterIncompat.getFlowRevision()).isEqualTo(1);

            // INT-15: 指定兼容新版本 v2 原位重启 -> 复用原编号、更新 flowRevision=2、不重跑 s1_stable
            allowFixableSuccess.set(true);
            Execution restarted = harness.executionService().restart(session, failedExec.getId(), 2);
            assertThat(restarted.getId()).isEqualTo(failedExec.getId());
            assertThat(restarted.getFlowRevision()).isEqualTo(2);
            harness.drainAll();
            Execution doneRestart = requireExecution(session, failedExec.getId());
            assertThat(doneRestart.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(doneRestart.getState().getHistories()).extracting(State.History::getState)
                .containsSubsequence(State.Type.FAILED, State.Type.RESTARTED, State.Type.RUNNING, State.Type.SUCCESS);
            assertThat(ScenarioProbeTask.invocationCount(stableProbe)).isEqualTo(1);
            assertThat(harness.executionService().getOutputs(session, failedExec.getId()))
                .containsEntry("tail_out", "v2-tail:v-1");
            harness.assertGlobalInvariants(tenantId, failedExec.getId());

            // INT-18: 非 FAILED 态（SUCCESS）同步拒绝 restart
            assertThatThrownBy(() -> harness.executionService().restart(session, failedExec.getId(), null))
                .isInstanceOf(IllegalStateException.class);

            // INT-16: Subflow.restartBehavior 区分 RETRY_FAILED（原位重启原失败子实例）与 NEW_EXECUTION（派生新子实例）
            harness.flowService().create(session, """
                id: int16_child
                tasks:
                  - id: c_step
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(subFixProbe));
            harness.flowService().create(session, """
                id: int16_parent_retry_failed
                tasks:
                  - id: call_c
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: int16_child
                    wait: true
                    restartBehavior: RETRY_FAILED
                """);
            harness.flowService().create(session, """
                id: int16_parent_new_exec
                tasks:
                  - id: call_c
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: int16_child
                    wait: true
                    restartBehavior: NEW_EXECUTION
                """);

            allowSubSuccess.set(false);
            Execution pRetryFailed = harness.executionService().create(session, "int16_parent_retry_failed", null, Map.of());
            Execution pNewExec = harness.executionService().create(session, "int16_parent_new_exec", null, Map.of());
            harness.drainAll();
            String firstChildRetry = findChildExecutionIds(session, "int16_child", pRetryFailed.getId()).getFirst();
            String firstChildNew = findChildExecutionIds(session, "int16_child", pNewExec.getId()).getFirst();

            allowSubSuccess.set(true);
            harness.executionService().restart(session, pRetryFailed.getId(), null);
            harness.executionService().restart(session, pNewExec.getId(), null);
            harness.drainAll();
            assertThat(requireExecution(session, pRetryFailed.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(requireExecution(session, pNewExec.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            // RETRY_FAILED 仍只有原 1 个子实例且原地收敛为 SUCCESS
            List<String> afterRetryKids = findChildExecutionIds(session, "int16_child", pRetryFailed.getId());
            assertThat(afterRetryKids).containsExactly(firstChildRetry);
            assertThat(requireExecution(session, firstChildRetry).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            // NEW_EXECUTION 派生出第 2 个新子实例
            List<String> afterNewKids = findChildExecutionIds(session, "int16_child", pNewExec.getId());
            assertThat(afterNewKids).hasSize(2).contains(firstChildNew);
            String spawnedSecondChild = afterNewKids.stream().filter(id -> !id.equals(firstChildNew)).findFirst().orElseThrow();
            assertThat(requireExecution(session, spawnedSecondChild).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, pRetryFailed.getId());
            harness.assertGlobalInvariants(tenantId, pNewExec.getId());

            // INT-17: Dag 失败后原位重启修复（含 FAIL 策略中断的兄弟节点）收敛 SUCCESS
            allowFixableSuccess.set(false);
            harness.flowService().create(session, """
                id: int17_dag_restart
                tasks:
                  - id: dag
                    type: org.flow.plugin.core.flow.Dag
                    onChildFailure: FAIL
                    tasks:
                      - task:
                          id: d_fail
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                      - task:
                          id: d_sib
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                      - task:
                          id: d_join
                          type: org.flow.plugin.core.debug.Return
                          format: "dag-repaired"
                        dependsOn: [d_fail, d_sib]
                """.formatted(fixableProbe, replayLeftProbe));
            Execution exec17 = harness.executionService().create(session, "int17_dag_restart", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec17.getId()).getState().getCurrent()).isEqualTo(State.Type.FAILED);
            allowFixableSuccess.set(true);
            harness.executionService().restart(session, exec17.getId(), null);
            harness.drainAll();
            Execution done17 = requireExecution(session, exec17.getId());
            assertThat(done17.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(done17, "d_join").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, exec17.getId());

            // INT-19 & INT-20: 并行单分支 replay + 多级连续重放血缘追溯（originalExecutionId / parentExecutionId）
            // 且未受影响已完成兄弟分支（left_b）产出被继承不重跑
            int leftCountBeforeReplay = ScenarioProbeTask.invocationCount(replayLeftProbe);
            harness.flowService().create(session, """
                id: int19_20_replay_par
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: left_b
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                      - id: right_b
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                  - id: merge_b
                    type: org.flow.plugin.core.debug.Return
                    format: "L={{ outputs.left_b.values.leftRun }},R={{ outputs.right_b.values.rightRun }}"
                outputs:
                  - id: merged
                    type: STRING
                    value: "{{ outputs.merge_b.value }}"
                """.formatted(replayLeftProbe, replayRightProbe));
            Execution origExec = harness.executionService().create(session, "int19_20_replay_par", null, Map.of());
            harness.drainAll();
            Execution origDone = requireExecution(session, origExec.getId());
            assertThat(origDone.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(ScenarioProbeTask.invocationCount(replayLeftProbe)).isEqualTo(leftCountBeforeReplay + 1);
            assertThat(ScenarioProbeTask.invocationCount(replayRightProbe)).isEqualTo(1);
            TaskRun rightRun = findSingleTaskRun(origDone, "right_b");

            // 第 1 轮重放 right_b：left_b 不重跑且继承其输出，right_b 重跑为 invocation=2
            Execution replay1 = harness.executionService().replay(session, origExec.getId(), rightRun.getId(), null);
            harness.drainAll();
            assertThat(replay1.getId()).isNotEqualTo(origExec.getId());
            ExecutionEnvelope envReplay1 = harness.executionRepository().loadEnvelope(tenantId, replay1.getId()).orElseThrow();
            assertThat(envReplay1.parentExecutionId()).isEqualTo(origExec.getId());
            assertThat(envReplay1.originalExecutionId()).isEqualTo(origExec.getId());
            assertThat(ScenarioProbeTask.invocationCount(replayLeftProbe)).isEqualTo(leftCountBeforeReplay + 1);
            assertThat(ScenarioProbeTask.invocationCount(replayRightProbe)).isEqualTo(2);
            assertThat(harness.executionService().getOutputs(session, replay1.getId()))
                .containsEntry("merged", "L=" + (leftCountBeforeReplay + 1) + ",R=2");
            harness.assertGlobalInvariants(tenantId, replay1.getId());

            // 第 2 轮基于 replay1 再次重放 right_b：parentExecutionId=replay1.id，originalExecutionId 仍追溯至 origExec.id
            TaskRun rightRun2 = findSingleTaskRun(requireExecution(session, replay1.getId()), "right_b");
            Execution replay2 = harness.executionService().replay(session, replay1.getId(), rightRun2.getId(), null);
            harness.drainAll();
            ExecutionEnvelope envReplay2 = harness.executionRepository().loadEnvelope(tenantId, replay2.getId()).orElseThrow();
            assertThat(envReplay2.parentExecutionId()).isEqualTo(replay1.getId());
            assertThat(envReplay2.originalExecutionId()).isEqualTo(origExec.getId());
            assertThat(ScenarioProbeTask.invocationCount(replayLeftProbe)).isEqualTo(leftCountBeforeReplay + 1);
            assertThat(ScenarioProbeTask.invocationCount(replayRightProbe)).isEqualTo(3);
            assertThat(requireExecution(session, origExec.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, replay2.getId());
        } finally {
            ScenarioProbeTask.unregister(stableProbe);
            ScenarioProbeTask.unregister(fixableProbe);
            ScenarioProbeTask.unregister(subFixProbe);
            ScenarioProbeTask.unregister(replayLeftProbe);
            ScenarioProbeTask.unregister(replayRightProbe);
        }
    }

    /**
     * 覆盖 {@code INT-21}、{@code INT-22}、{@code INT-23}、{@code INT-24}：
     * 验证多线程并发重复恢复同一暂停节点严格仅一次成功、并行 3 暂停并发同时定向恢复无死锁无丢信号、
     * 恢复与终止并发竞态稳定收敛唯一合法终态，以及终态后迟到结果与延迟信号全部静默丢弃不覆写。
     *
     * @throws Exception 当流程解析或并发测试异常时抛出
     */
    @Test
    void int21ToInt24_concurrentResumeRacesResumeKillRaceAndLateEventGuards() throws Exception {
        String tenantId = "t_int21_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "ops-race");
        String afterProbe = "p_after21_" + StringUtil.newId();
        String joinProbe = "p_join22_" + StringUtil.newId();
        ExecutorService pool = Executors.newFixedThreadPool(4);

        ScenarioProbeTask.register(afterProbe, (inv, ctx, rc) -> Map.of("ran", inv));
        ScenarioProbeTask.register(joinProbe, (inv, ctx, rc) -> Map.of("joined", inv));

        try {
            // INT-21: 4 线程并发恢复同一 Pause 节点 -> 仅 1 次成功，其余 3 次同步抛异常，下游仅执行 1 次
            harness.flowService().create(session, """
                id: int21_single_pause
                tasks:
                  - id: p_one
                    type: org.flow.plugin.core.flow.Pause
                  - id: after_one
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(afterProbe));
            Execution exec21 = harness.executionService().create(session, "int21_single_pause", null, Map.of());
            harness.drainAll();
            TaskRun pOneRun = findSingleTaskRun(requireExecution(session, exec21.getId()), "p_one");

            CountDownLatch start21 = new CountDownLatch(1);
            AtomicInteger ok21 = new AtomicInteger(0);
            AtomicInteger rejected21 = new AtomicInteger(0);
            List<Future<?>> futures21 = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                int idx = i;
                futures21.add(pool.submit(() -> {
                    try {
                        start21.await(5, TimeUnit.SECONDS);
                        HostSession actor = RealPostgresFlowScenarioHarness.session(tenantId, "racer-" + idx);
                        harness.executionService().resume(actor, exec21.getId(), pOneRun.getId(), Map.of());
                        ok21.incrementAndGet();
                    } catch (Exception e) {
                        rejected21.incrementAndGet();
                    }
                }));
            }
            start21.countDown();
            for (Future<?> f : futures21) {
                f.get(10, TimeUnit.SECONDS);
            }
            harness.drainAll();
            assertThat(ok21.get()).isEqualTo(1);
            assertThat(rejected21.get()).isEqualTo(3);
            assertThat(ScenarioProbeTask.invocationCount(afterProbe)).isEqualTo(1);
            assertThat(requireExecution(session, exec21.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, exec21.getId());

            // INT-22: 并行 3 个 Pause 节点，3 线程同时并发分别定向恢复不同节点 -> 零死锁零丢信号，汇聚精确执行 1 次
            harness.flowService().create(session, """
                id: int22_par3_pause
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: p1
                        type: org.flow.plugin.core.flow.Pause
                      - id: p2
                        type: org.flow.plugin.core.flow.Pause
                      - id: p3
                        type: org.flow.plugin.core.flow.Pause
                  - id: join3
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(joinProbe));
            Execution exec22 = harness.executionService().create(session, "int22_par3_pause", null, Map.of());
            harness.drainAll();
            Execution mid22 = requireExecution(session, exec22.getId());
            List<String> targetRunIds = List.of(
                findSingleTaskRun(mid22, "p1").getId(),
                findSingleTaskRun(mid22, "p2").getId(),
                findSingleTaskRun(mid22, "p3").getId()
            );
            CountDownLatch start22 = new CountDownLatch(1);
            List<Future<?>> futures22 = new ArrayList<>();
            for (String runId : targetRunIds) {
                futures22.add(pool.submit(() -> {
                    try {
                        start22.await(5, TimeUnit.SECONDS);
                        // 并发 CAS 极小窗口若冲突超过 3 次允许短退避重试一次模拟客户端重试
                        try {
                            harness.executionService().resume(session, exec22.getId(), runId, Map.of());
                        } catch (org.flow.core.runtime.model.FlowConflictException retryOnce) {
                            harness.executionService().resume(session, exec22.getId(), runId, Map.of());
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            start22.countDown();
            for (Future<?> f : futures22) {
                f.get(10, TimeUnit.SECONDS);
            }
            harness.drainAll();
            assertThat(requireExecution(session, exec22.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(ScenarioProbeTask.invocationCount(joinProbe)).isEqualTo(1);
            harness.assertGlobalInvariants(tenantId, exec22.getId());

            // INT-23: resume 与 kill 并发竞态 -> 唯一合法终态（SUCCESS 或 KILLED），绝不滞留
            Execution exec23 = harness.executionService().create(session, "int21_single_pause", null, Map.of());
            harness.drainAll();
            TaskRun p23 = findSingleTaskRun(requireExecution(session, exec23.getId()), "p_one");
            CountDownLatch start23 = new CountDownLatch(1);
            Future<?> resumeFuture = pool.submit(() -> {
                try {
                    start23.await(5, TimeUnit.SECONDS);
                    harness.executionService().resume(session, exec23.getId(), p23.getId(), Map.of());
                } catch (Exception ignored) {
                    // 若 kill 胜出则 resume 同步抛异常属预期
                }
            });
            Future<?> killFuture = pool.submit(() -> {
                try {
                    start23.await(5, TimeUnit.SECONDS);
                    harness.executionService().kill(session, exec23.getId());
                } catch (Exception ignored) {
                    // 并发 CAS 冲突属预期
                }
            });
            start23.countDown();
            resumeFuture.get(10, TimeUnit.SECONDS);
            killFuture.get(10, TimeUnit.SECONDS);
            harness.drainAll();
            Execution done23 = requireExecution(session, exec23.getId());
            assertThat(done23.getState().getCurrent()).isIn(State.Type.SUCCESS, State.Type.KILLED);
            harness.assertGlobalInvariants(tenantId, exec23.getId());

            // INT-24: 终态后强行投递迟到 TASK_RESULT / DELAY_FIRED / SUBFLOW_ENDED / LOOP_ENDED -> 全部静默丢弃零覆写
            Execution terminalRef = requireExecution(session, exec21.getId());
            Instant endTimeBefore = terminalRef.getState().getEndDate().orElseThrow();
            int taskCountBefore = ListUtils.emptyOnNull(terminalRef.getTaskRunList()).size();
            long now = harness.clock().nowMillis();
            harness.enqueueAdvance(FlowAdvanceEvent.taskResult(
                StringUtil.newId(), tenantId, exec21.getId(), pOneRun.getId(), 1, State.Type.FAILED, Map.of(), "late-fail", now
            ));
            harness.enqueueAdvance(FlowAdvanceEvent.delayFired(
                StringUtil.newId(), tenantId, exec21.getId(), pOneRun.getId(), "late-delay", now
            ));
            harness.enqueueAdvance(FlowAdvanceEvent.subflowEnded(
                StringUtil.newId(), tenantId, exec21.getId(), pOneRun.getId(), "late-sub", State.Type.FAILED, Map.of(), now
            ));
            harness.enqueueAdvance(FlowAdvanceEvent.loopEnded(
                StringUtil.newId(), tenantId, exec21.getId(), pOneRun.getId(), "late-loop", State.Type.FAILED, Map.of(), now
            ));
            harness.drainAll();
            Execution afterLate = requireExecution(session, exec21.getId());
            assertThat(afterLate.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(afterLate.getState().getEndDate().orElseThrow()).isEqualTo(endTimeBefore);
            assertThat(ListUtils.emptyOnNull(afterLate.getTaskRunList())).hasSize(taskCountBefore);
            harness.assertGlobalInvariants(tenantId, exec21.getId());
        } finally {
            pool.shutdownNow();
            ScenarioProbeTask.unregister(afterProbe);
            ScenarioProbeTask.unregister(joinProbe);
        }
    }

    /**
     * 覆盖 {@code ERR-01} ~ {@code ERR-09}：
     * 验证 {@code Fail}/{@code Assert} 正反向行为、{@code task.timeout} 真实限时中断、
     * {@link FlowNodeException#permanent} 绝不重试 vs {@link FlowNodeException#retryable} 触发重试、
     * {@code constant}/{@code exponential}/{@code random} 策略与内联叶子短退避重试、
     * {@code warningOnRetry} 终态降级 {@code WARNING}、三级重试优先级（步骤 > 父容器 > 流程）绝对优先于
     * {@code errors}/{@code finally}/兄弟中断、{@code CREATE_NEW_EXECUTION} 退避进入 {@code RETRIED} 释放并发名额
     * 与中断兄弟以及退避窗口内被 {@code kill()} 取消，以及 {@code retry + allowFailure} 先耗尽重试再降级。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void err01ToErr09_failAssertTimeoutPermanentVsRetryableThreeTierAndCreateNewExecution() throws Exception {
        String tenantId = "t_err01_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "ops-err");
        String timeoutProbe = "p_to03_" + StringUtil.newId();
        String permProbe = "p_perm04_" + StringUtil.newId();
        String expProbe = "p_exp04_" + StringUtil.newId();
        String randProbe = "p_rand04_" + StringUtil.newId();
        String tierStepProbe = "p_tstep07_" + StringUtil.newId();
        String tierContProbe = "p_tcont07_" + StringUtil.newId();
        String tierFlowProbe = "p_tflow07_" + StringUtil.newId();
        String cneProbe = "p_cne08_" + StringUtil.newId();
        String cneKillProbe = "p_cnekill08_" + StringUtil.newId();
        String allowFailRetryProbe = "p_afr09_" + StringUtil.newId();
        String errHookProbe = "p_eh07_" + StringUtil.newId();

        ScenarioProbeTask.register(timeoutProbe, (inv, ctx, rc) -> {
            Thread.sleep(5_000L);
            return Map.of("never", true);
        });
        ScenarioProbeTask.register(permProbe, (inv, ctx, rc) -> {
            throw FlowNodeException.permanent("E_PERM", "permanent business error");
        });
        ScenarioProbeTask.register(expProbe, (inv, ctx, rc) -> {
            if (inv < 3) {
                throw FlowNodeException.retryable("E_TEMP", "retryable attempt " + inv);
            }
            return Map.of("attempt", inv);
        });
        ScenarioProbeTask.register(randProbe, (inv, ctx, rc) -> {
            if (inv < 2) {
                throw FlowNodeException.retryable("E_RAND", "retryable random " + inv);
            }
            return Map.of("attempt", inv);
        });
        ScenarioProbeTask.register(tierStepProbe, (inv, ctx, rc) -> {
            throw FlowNodeException.retryable("T1", "fail step tier");
        });
        ScenarioProbeTask.register(tierContProbe, (inv, ctx, rc) -> {
            throw FlowNodeException.retryable("T2", "fail container tier");
        });
        ScenarioProbeTask.register(tierFlowProbe, (inv, ctx, rc) -> {
            throw FlowNodeException.retryable("T3", "fail flow tier");
        });
        ScenarioProbeTask.register(cneProbe, (inv, ctx, rc) -> {
            if (inv == 1) {
                throw FlowNodeException.retryable("CNE1", "first exec fails");
            }
            return Map.of("cneAttempt", inv);
        });
        ScenarioProbeTask.register(cneKillProbe, (inv, ctx, rc) -> {
            throw FlowNodeException.retryable("CNE_K", "fails for kill test");
        });
        ScenarioProbeTask.register(allowFailRetryProbe, (inv, ctx, rc) -> {
            throw FlowNodeException.retryable("AFR", "always fails attempt " + inv);
        });
        ScenarioProbeTask.register(errHookProbe, (inv, ctx, rc) -> Map.of("hook", rc.render("{{ task.id }}")));

        try {
            // ERR-01 & ERR-02: Fail（条件真/假）与 Assert（全真/含假）
            String err01Yaml = """
                id: err01_02_fail_assert
                inputs:
                  - id: mode
                    type: STRING
                tasks:
                  - id: cond_fail
                    type: org.flow.plugin.core.execution.Fail
                    condition: "{{ inputs.mode == 'FAIL' }}"
                    errorMessage: "triggered-fail"
                  - id: check_ok
                    type: org.flow.plugin.core.execution.Assert
                    conditions:
                      - "{{ inputs.mode != 'BAD_ASSERT' }}"
                      - "{{ 2 + 2 == 4 }}"
                  - id: tail_ok
                    type: org.flow.plugin.core.debug.Return
                    format: "passed"
                errors:
                  - id: on_err
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                finally:
                  - id: on_fin
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(errHookProbe, errHookProbe);
            harness.flowService().create(session, err01Yaml);
            Execution okRun = harness.executionService().create(session, "err01_02_fail_assert", null, Map.of("mode", "OK"));
            Execution failRun = harness.executionService().create(session, "err01_02_fail_assert", null, Map.of("mode", "FAIL"));
            Execution assertRun = harness.executionService().create(session, "err01_02_fail_assert", null, Map.of("mode", "BAD_ASSERT"));
            harness.drainAll();
            assertThat(requireExecution(session, okRun.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(taskIds(requireExecution(session, okRun.getId()))).contains("tail_ok", "on_fin").doesNotContain("on_err");
            assertThat(requireExecution(session, failRun.getId()).getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(taskIds(requireExecution(session, failRun.getId()))).contains("on_err", "on_fin").doesNotContain("tail_ok");
            assertThat(requireExecution(session, assertRun.getId()).getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(taskIds(requireExecution(session, assertRun.getId()))).contains("on_err", "on_fin").doesNotContain("tail_ok");
            harness.assertGlobalInvariants(tenantId, okRun.getId());
            harness.assertGlobalInvariants(tenantId, failRun.getId());
            harness.assertGlobalInvariants(tenantId, assertRun.getId());

            // ERR-03: task.timeout 真实超时中断上报 FAILED
            harness.flowService().create(session, """
                id: err03_timeout
                tasks:
                  - id: slow_step
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                    timeout: PT0.15S
                """.formatted(timeoutProbe));
            Execution execTo = harness.executionService().create(session, "err03_timeout", null, Map.of());
            harness.drainAll();
            Execution doneTo = requireExecution(session, execTo.getId());
            assertThat(doneTo.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(findSingleTaskRun(doneTo, "slow_step").getState().getCurrent()).isEqualTo(State.Type.FAILED);
            harness.assertGlobalInvariants(tenantId, execTo.getId());

            // ERR-04 / ERR-05 / ERR-06: FlowNodeException.permanent 绝不重试 vs retryable（exponential + warningOnRetry + random）
            // 以及内联叶子短退避重试正确收敛
            harness.flowService().create(session, """
                id: err04_perm_no_retry
                tasks:
                  - id: perm_step
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                    retry:
                      type: constant
                      interval: PT1S
                      maxAttempts: 4
                """.formatted(permProbe));
            Execution execPerm = harness.executionService().create(session, "err04_perm_no_retry", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, execPerm.getId()).getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(ScenarioProbeTask.invocationCount(permProbe)).isEqualTo(1);
            harness.assertGlobalInvariants(tenantId, execPerm.getId());

            // Exponential + warningOnRetry=true -> 第 3 次成功且终态降级 WARNING
            harness.flowService().create(session, """
                id: err05_exp_warn
                tasks:
                  - id: exp_step
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                    retry:
                      type: exponential
                      interval: PT2S
                      maxInterval: PT10S
                      maxAttempts: 4
                      warningOnRetry: true
                """.formatted(expProbe));
            Execution execExp = harness.executionService().create(session, "err05_exp_warn", null, Map.of());
            harness.drainAll();
            harness.advanceClockAndFireDueDelays(2_000L);
            harness.advanceClockAndFireDueDelays(5_000L);
            Execution doneExp = requireExecution(session, execExp.getId());
            assertThat(doneExp.getState().getCurrent()).isEqualTo(State.Type.WARNING);
            TaskRun expRun = findSingleTaskRun(doneExp, "exp_step");
            assertThat(expRun.getState().getCurrent()).isEqualTo(State.Type.WARNING);
            assertThat(expRun.getState().getHistories()).extracting(State.History::getState).contains(State.Type.RETRYING);
            assertThat(ScenarioProbeTask.invocationCount(expProbe)).isEqualTo(3);
            harness.assertGlobalInvariants(tenantId, execExp.getId());

            // Random 退避策略重试成功 -> SUCCESS
            harness.flowService().create(session, """
                id: err04_rand_ok
                tasks:
                  - id: rand_step
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                    retry:
                      type: random
                      minInterval: PT1S
                      maxInterval: PT3S
                      maxAttempts: 3
                """.formatted(randProbe));
            Execution execRand = harness.executionService().create(session, "err04_rand_ok", null, Map.of());
            harness.drainAll();
            harness.advanceClockAndFireDueDelays(5_000L);
            assertThat(requireExecution(session, execRand.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(ScenarioProbeTask.invocationCount(randProbe)).isEqualTo(2);
            harness.assertGlobalInvariants(tenantId, execRand.getId());

            // 内联叶子（Fail）配置短退避重试 -> 走 SCHEDULE_DELAY 正确重试耗尽 maxAttempts=3 后收敛 FAILED
            harness.flowService().create(session, """
                id: err06_inline_short_retry
                tasks:
                  - id: inline_fail
                    type: org.flow.plugin.core.execution.Fail
                    errorMessage: "inline-always-fail"
                    retry:
                      type: constant
                      interval: PT2S
                      maxAttempts: 3
                """);
            Execution execInlineRetry = harness.executionService().create(session, "err06_inline_short_retry", null, Map.of());
            harness.drainAll();
            assertThat(findSingleTaskRun(requireExecution(session, execInlineRetry.getId()), "inline_fail").getState().getCurrent())
                .isEqualTo(State.Type.RETRYING);
            harness.advanceClockAndFireDueDelays(2_000L);
            assertThat(findSingleTaskRun(requireExecution(session, execInlineRetry.getId()), "inline_fail").getState().getCurrent())
                .isEqualTo(State.Type.RETRYING);
            harness.advanceClockAndFireDueDelays(2_000L);
            Execution doneInlineRetry = requireExecution(session, execInlineRetry.getId());
            assertThat(doneInlineRetry.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(findSingleTaskRun(doneInlineRetry, "inline_fail").attemptNumber()).isEqualTo(3);
            harness.assertGlobalInvariants(tenantId, execInlineRetry.getId());

            // ERR-07: 三级重试优先级（步骤级 maxAttempts=4 > 父容器级 maxAttempts=3 > 流程级 maxAttempts=2）
            // 且重试期间绝对优先于 errors/finally/兄弟中断（Parallel onChildFailure=CANCEL 在重试期间绝不中断 PAUSED 兄弟）
            harness.flowService().create(session, """
                id: err07_three_tiers
                retry:
                  type: constant
                  interval: PT1S
                  maxAttempts: 2
                tasks:
                  - id: par_tier
                    type: org.flow.plugin.core.flow.Parallel
                    onChildFailure: CANCEL
                    tasks:
                      - id: sib_pause
                        type: org.flow.plugin.core.flow.Pause
                      - id: cont_seq
                        type: org.flow.plugin.core.flow.Sequential
                        retry:
                          type: constant
                          interval: PT1S
                          maxAttempts: 3
                        tasks:
                          - id: step_override
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                            retry:
                              type: constant
                              interval: PT1S
                              maxAttempts: 4
                """.formatted(tierStepProbe));
            Execution execTier1 = harness.executionService().create(session, "err07_three_tiers", null, Map.of());
            harness.drainAll();
            // 第 1 次失败后进入重试，此时兄弟 sib_pause 仍必须保持 PAUSED（重试绝对优先于兄弟中断）
            assertThat(findSingleTaskRun(requireExecution(session, execTier1.getId()), "sib_pause").getState().getCurrent())
                .isEqualTo(State.Type.PAUSED);
            for (int i = 0; i < 3; i++) {
                harness.advanceClockAndFireDueDelays(1_000L);
            }
            Execution doneTier1 = requireExecution(session, execTier1.getId());
            assertThat(doneTier1.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(ScenarioProbeTask.invocationCount(tierStepProbe)).isEqualTo(4);
            assertThat(findSingleTaskRun(doneTier1, "sib_pause").getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
            harness.assertGlobalInvariants(tenantId, execTier1.getId());

            // 容器级继承（无步骤级 -> 用父容器 maxAttempts=3）与流程级继承（无步骤无容器 -> 用流程级 maxAttempts=2）
            harness.flowService().create(session, """
                id: err07_cont_and_flow_tier
                retry:
                  type: constant
                  interval: PT1S
                  maxAttempts: 2
                tasks:
                  - id: cont_tier
                    type: org.flow.plugin.core.flow.Sequential
                    retry:
                      type: constant
                      interval: PT1S
                      maxAttempts: 3
                    tasks:
                      - id: inherit_cont
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                """.formatted(tierContProbe));
            Execution execTier2 = harness.executionService().create(session, "err07_cont_and_flow_tier", null, Map.of());
            harness.drainAll();
            harness.advanceClockAndFireDueDelays(1_000L);
            harness.advanceClockAndFireDueDelays(1_000L);
            assertThat(requireExecution(session, execTier2.getId()).getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(ScenarioProbeTask.invocationCount(tierContProbe)).isEqualTo(3);
            harness.assertGlobalInvariants(tenantId, execTier2.getId());

            harness.flowService().create(session, """
                id: err07_flow_tier_only
                retry:
                  type: constant
                  interval: PT1S
                  maxAttempts: 2
                tasks:
                  - id: inherit_flow
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(tierFlowProbe));
            Execution execTier3 = harness.executionService().create(session, "err07_flow_tier_only", null, Map.of());
            harness.drainAll();
            harness.advanceClockAndFireDueDelays(1_000L);
            assertThat(requireExecution(session, execTier3.getId()).getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(ScenarioProbeTask.invocationCount(tierFlowProbe)).isEqualTo(2);
            harness.assertGlobalInvariants(tenantId, execTier3.getId());

            // ERR-08: CREATE_NEW_EXECUTION 进入 RETRIED 释放流程并发名额并中断兄弟，到期派生新实例成功；
            // 另验证退避窗口内被 kill() 取消转 KILLED 且到期不派生新实例
            harness.flowService().create(session, """
                id: err08_cne_flow
                variables:
                  concurrency:
                    limit: 1
                    behavior: QUEUE
                retry:
                  type: constant
                  interval: PT15S
                  maxAttempts: 2
                  behavior: CREATE_NEW_EXECUTION
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: cne_sib_pause
                        type: org.flow.plugin.core.flow.Pause
                      - id: cne_step
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                """.formatted(cneProbe));
            Execution execCne1 = harness.executionService().create(session, "err08_cne_flow", null, Map.of());
            harness.drainAll();
            Execution retried1 = requireExecution(session, execCne1.getId());
            assertThat(retried1.getState().getCurrent()).isEqualTo(State.Type.RETRIED);
            // 兄弟已被中断终结，满足全局不变式
            assertThat(findSingleTaskRun(retried1, "cne_sib_pause").getState().isTerminated()).isTrue();
            harness.assertGlobalInvariants(tenantId, execCne1.getId());

            // 推进 15s 到期派生新运行实例（因为原实例进入 RETRIED 已释放并发名额，新实例顺利运行并暂停在 cne_sib_pause，cne_step 第二次成功）
            harness.advanceClockAndFireDueDelays(15_000L);
            List<ExecutionSummary> cneRuns = harness.executionService().findByFlowId(session, "err08_cne_flow", 0, 20);
            assertThat(cneRuns).hasSize(2);
            String spawnedCneId = cneRuns.stream()
                .map(ExecutionSummary::id)
                .filter(id -> !id.equals(execCne1.getId()))
                .findFirst()
                .orElseThrow();
            Execution spawnedCne = requireExecution(session, spawnedCneId);
            assertThat(spawnedCne.getOriginalId()).isEqualTo(execCne1.getId());
            assertThat(spawnedCne.getMetadata().getAttemptNumber()).isEqualTo(2);
            assertThat(findSingleTaskRun(spawnedCne, "cne_step").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            // 恢复新实例的暂停兄弟收敛 SUCCESS
            harness.executionService().resume(session, spawnedCneId, findSingleTaskRun(spawnedCne, "cne_sib_pause").getId(), Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, spawnedCneId).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, spawnedCneId);

            // ERR-08 退避窗口内被 kill() 取消延迟转 KILLED，到期不再派生新实例
            harness.flowService().create(session, """
                id: err08_cne_kill
                retry:
                  type: constant
                  interval: PT20S
                  maxAttempts: 3
                  behavior: CREATE_NEW_EXECUTION
                tasks:
                  - id: cne_k_step
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(cneKillProbe));
            Execution execCneKill = harness.executionService().create(session, "err08_cne_kill", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, execCneKill.getId()).getState().getCurrent()).isEqualTo(State.Type.RETRIED);
            harness.executionService().kill(session, execCneKill.getId());
            harness.drainAll();
            harness.advanceClockAndFireDueDelays(30_000L);
            assertThat(requireExecution(session, execCneKill.getId()).getState().getCurrent()).isEqualTo(State.Type.KILLED);
            assertThat(harness.executionService().findByFlowId(session, "err08_cne_kill", 0, 20)).hasSize(1);
            harness.assertGlobalInvariants(tenantId, execCneKill.getId());

            // ERR-09: retry + allowFailure=true 必须先耗尽全部重试（3 次）再降级 WARNING
            harness.flowService().create(session, """
                id: err09_retry_allow_fail
                tasks:
                  - id: retry_soft
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                    allowFailure: true
                    retry:
                      type: constant
                      interval: PT1S
                      maxAttempts: 3
                  - id: after_soft
                    type: org.flow.plugin.core.debug.Return
                    format: "survived"
                """.formatted(allowFailRetryProbe));
            Execution exec09 = harness.executionService().create(session, "err09_retry_allow_fail", null, Map.of());
            harness.drainAll();
            harness.advanceClockAndFireDueDelays(1_000L);
            harness.advanceClockAndFireDueDelays(1_000L);
            Execution done09 = requireExecution(session, exec09.getId());
            assertThat(done09.getState().getCurrent()).isEqualTo(State.Type.WARNING);
            assertThat(ScenarioProbeTask.invocationCount(allowFailRetryProbe)).isEqualTo(3);
            assertThat(taskIds(done09)).contains("after_soft");
            harness.assertGlobalInvariants(tenantId, exec09.getId());
        } finally {
            ScenarioProbeTask.unregister(timeoutProbe);
            ScenarioProbeTask.unregister(permProbe);
            ScenarioProbeTask.unregister(expProbe);
            ScenarioProbeTask.unregister(randProbe);
            ScenarioProbeTask.unregister(tierStepProbe);
            ScenarioProbeTask.unregister(tierContProbe);
            ScenarioProbeTask.unregister(tierFlowProbe);
            ScenarioProbeTask.unregister(cneProbe);
            ScenarioProbeTask.unregister(cneKillProbe);
            ScenarioProbeTask.unregister(allowFailRetryProbe);
            ScenarioProbeTask.unregister(errHookProbe);
        }
    }

    /**
     * 覆盖 {@code TRG-01}、{@code TRG-02}、{@code TRG-03}、{@code TRG-04}、{@code TRG-08}：
     * 验证定时 {@code CRON_TRIGGER} 幂等触发与 {@code ScheduleOnDates}、单上游 {@code Flow} 触发器（含终态过滤与幂等）、
     * 多上游汇聚 {@code triggers(WINDOW)}（{@code ALL} 与 {@code AT_LEAST}、过期重置、{@code when=false} 不锁死桶），
     * 以及跨企业绝对零触发泄漏、跳过草稿/禁用/已删版本与前检/并发限流联动。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void trg01ToTrg04_trg08_cronScheduleOnDatesUpstreamWindowAndTenantIsolation() throws Exception {
        String tenantA = "t_trgA_" + StringUtil.newId();
        String tenantB = "t_trgB_" + StringUtil.newId();
        HostSession sessionA = RealPostgresFlowScenarioHarness.session(tenantA, "ops-a");
        HostSession sessionB = RealPostgresFlowScenarioHarness.session(tenantB, "ops-b");

        // TRG-01 & TRG-02: CRON_TRIGGER 幂等（同确定性 ID 不重复创建）+ 多规则独立触发 + ScheduleOnDates
        harness.flowService().create(sessionA, """
            id: trg01_cron_flow
            inputs:
              - id: slot
                type: STRING
                defaults: "default"
            tasks:
              - id: ret
                type: org.flow.plugin.core.debug.Return
                format: "cron:{{ inputs.slot }}"
            triggers:
              - id: sched_a
                type: org.flow.plugin.core.trigger.Schedule
                cron: "0 * * * *"
              - id: sched_dates
                type: org.flow.plugin.core.trigger.ScheduleOnDates
                dates:
                  - "2026-01-01T00:00:00Z"
                  - "2026-01-02T00:00:00Z"
            outputs:
              - id: out
                type: STRING
                value: "{{ outputs.ret.value }}"
            """);
        String detId1 = "cron_fixed_" + StringUtil.newId();
        harness.fireCron(tenantA, "trg01_cron_flow", "sched_a", detId1, Map.of("slot", "t1"));
        // 相同确定性执行编号二次投递必须幂等不重复创建
        harness.fireCron(tenantA, "trg01_cron_flow", "sched_a", detId1, Map.of("slot", "t1"));
        String detId2 = "cron_date_" + StringUtil.newId();
        harness.fireCron(tenantA, "trg01_cron_flow", "sched_dates", detId2, Map.of("slot", "d1"));
        harness.fireCron(tenantA, "trg01_cron_flow", "sched_dates", detId2, Map.of("slot", "d1"));

        List<ExecutionSummary> cronRuns = harness.executionService().findByFlowId(sessionA, "trg01_cron_flow", 0, 20);
        assertThat(cronRuns).hasSize(2);
        assertThat(harness.executionService().getOutputs(sessionA, detId1)).containsEntry("out", "cron:t1");
        assertThat(harness.executionService().getOutputs(sessionA, detId2)).containsEntry("out", "cron:d1");
        harness.assertGlobalInvariants(tenantA, detId1);
        harness.assertGlobalInvariants(tenantA, detId2);

        // TRG-03 & TRG-08: 单上游 Flow 触发器 + 跳过草稿版本 + 跨企业绝对零触发泄漏
        String upYaml = """
            id: up_single
            inputs:
              - id: fail_me
                type: BOOL
                defaults: false
              - id: payload
                type: STRING
                defaults: "hello-up"
            tasks:
              - id: maybe_fail
                type: org.flow.plugin.core.execution.Fail
                condition: "{{ inputs.fail_me }}"
              - id: emit
                type: org.flow.plugin.core.debug.Return
                format: "{{ inputs.payload }}"
            outputs:
              - id: data
                type: STRING
                value: "{{ outputs.emit.value }}"
            """;
        String downSingleYaml = """
            id: down_single
            inputs:
              - id: from_up
                type: STRING
                defaults: "none"
            tasks:
              - id: echo
                type: org.flow.plugin.core.debug.Return
                format: "v1-down:{{ inputs.from_up }}"
            outputs:
              - id: res
                type: STRING
                value: "{{ outputs.echo.value }}"
            triggers:
              - id: on_up_success
                type: org.flow.plugin.core.trigger.Flow
                inputs:
                  from_up: "{{ trigger.outputs.data }}"
                dependsOn:
                  - flowId: up_single
                    states: [SUCCESS]
            """;
        harness.flowService().create(sessionA, upYaml);
        harness.flowService().create(sessionA, downSingleYaml);
        // 在企业 A 为 down_single 新增草稿 v2 -> 自动触发必须跳过草稿仅运行正式版 v1（TRG-08）
        harness.flowService().update(
            sessionA,
            "down_single",
            1,
            GenericFlow.fromYaml(tenantA, downSingleYaml.replace("v1-down:", "draft-v2:")).toBuilder().draft(true).build()
        );
        // 企业 B 也创建同名上游与下游流程 -> 企业 A 上游完成绝不能触发企业 B 下游（TRG-08）
        harness.flowService().create(sessionB, upYaml);
        harness.flowService().create(sessionB, downSingleYaml);

        // 上游 FAILED 不满足 states:[SUCCESS] -> 不触发下游
        Execution upFail = harness.executionService().create(sessionA, "up_single", null, Map.of("fail_me", true));
        harness.drainAll();
        assertThat(harness.executionService().findByFlowId(sessionA, "down_single", 0, 20)).isEmpty();
        harness.assertGlobalInvariants(tenantA, upFail.getId());

        // 上游 SUCCESS -> 精准触发企业 A 下游正式版 v1 一次，且企业 B 零触发泄漏
        Execution upOk = harness.executionService().create(sessionA, "up_single", null, Map.of("payload", "order-99"));
        harness.drainAll();
        List<ExecutionSummary> downRunsA = harness.executionService().findByFlowId(sessionA, "down_single", 0, 20);
        assertThat(downRunsA).hasSize(1);
        Execution downExecA = requireExecution(sessionA, downRunsA.getFirst().id());
        assertThat(downExecA.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(downExecA.getFlowRevision()).isEqualTo(1);
        assertThat(harness.executionService().getOutputs(sessionA, downExecA.getId()))
            .containsEntry("res", "v1-down:order-99");
        assertThat(harness.executionService().findByFlowId(sessionB, "down_single", 0, 20)).isEmpty();
        harness.assertGlobalInvariants(tenantA, upOk.getId());
        harness.assertGlobalInvariants(tenantA, downExecA.getId());

        // TRG-04: 多上游汇聚 triggers(WINDOW) -> 滑动窗口达标触发、过期重置、when=false 不锁死桶、AT_LEAST 模式
        harness.flowService().create(sessionA, """
            id: up_a
            inputs:
              - id: flag
                type: STRING
                defaults: "GO"
            tasks:
              - id: ret
                type: org.flow.plugin.core.debug.Return
                format: "{{ inputs.flag }}"
            outputs:
              - id: a_flag
                type: STRING
                value: "{{ outputs.ret.value }}"
            """);
        harness.flowService().create(sessionA, """
            id: up_b
            inputs:
              - id: tag
                type: STRING
                defaults: "B-OK"
            tasks:
              - id: ret
                type: org.flow.plugin.core.debug.Return
                format: "{{ inputs.tag }}"
            outputs:
              - id: b_tag
                type: STRING
                value: "{{ outputs.ret.value }}"
            """);
        harness.flowService().create(sessionA, """
            id: down_window_all
            tasks:
              - id: ret
                type: org.flow.plugin.core.debug.Return
                format: "window-fired"
            triggers:
              - id: join_ab
                type: org.flow.plugin.core.trigger.Flow
                mode: ALL
                window:
                  lookback: PT10S
                when: "{{ trigger.outputs.up_a.a_flag == 'GO' }}"
                dependsOn:
                  - flowId: up_a
                    states: [SUCCESS]
                  - flowId: up_b
                    states: [SUCCESS]
            """);

        // 1) 仅 up_a(flag=WAIT) 完成，接着 up_b 完成 -> 虽集齐 2 个但 when=false，不得触发且绝不锁死桶
        harness.executionService().create(sessionA, "up_a", null, Map.of("flag", "WAIT"));
        harness.drainAll();
        assertThat(harness.executionService().findByFlowId(sessionA, "down_window_all", 0, 20)).isEmpty();
        harness.executionService().create(sessionA, "up_b", null, Map.of("tag", "B1"));
        harness.drainAll();
        assertThat(harness.executionService().findByFlowId(sessionA, "down_window_all", 0, 20)).isEmpty();

        // 2) 桶未被锁死：随后在窗口内 up_a(flag=GO) 完成覆盖 a_flag -> when=true 立即达标触发一次
        harness.executionService().create(sessionA, "up_a", null, Map.of("flag", "GO"));
        harness.drainAll();
        List<ExecutionSummary> winRuns1 = harness.executionService().findByFlowId(sessionA, "down_window_all", 0, 20);
        assertThat(winRuns1).hasSize(1);
        assertThat(requireExecution(sessionA, winRuns1.getFirst().id()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        harness.assertGlobalInvariants(tenantA, winRuns1.getFirst().id());

        // 3) 窗口过期重置：先跑 up_a(GO)，再推进时钟 15s 超过 lookback=10s，再跑 up_b -> 因旧 up_a 已过期不触发；
        //    再补跑一次 up_a(GO) -> 新窗口集齐触发第 2 次
        harness.executionService().create(sessionA, "up_a", null, Map.of("flag", "GO"));
        harness.drainAll();
        harness.advanceClockAndFireDueDelays(15_000L);
        harness.executionService().create(sessionA, "up_b", null, Map.of("tag", "B2"));
        harness.drainAll();
        assertThat(harness.executionService().findByFlowId(sessionA, "down_window_all", 0, 20)).hasSize(1);
        harness.executionService().create(sessionA, "up_a", null, Map.of("flag", "GO"));
        harness.drainAll();
        assertThat(harness.executionService().findByFlowId(sessionA, "down_window_all", 0, 20)).hasSize(2);

        // TRG-04 AT_LEAST(minSatisfied=2) 模式（3 选 2）
        harness.flowService().create(sessionA, """
            id: up_c
            tasks:
              - id: ret
                type: org.flow.plugin.core.debug.Return
                format: "C-OK"
            """);
        harness.flowService().create(sessionA, """
            id: down_at_least_2
            tasks:
              - id: ret
                type: org.flow.plugin.core.debug.Return
                format: "at-least-2"
            triggers:
              - id: join_2of3
                type: org.flow.plugin.core.trigger.Flow
                mode: AT_LEAST
                minSatisfied: 2
                window:
                  lookback: PT30S
                dependsOn:
                  - flowId: up_a
                    states: [SUCCESS]
                  - flowId: up_b
                    states: [SUCCESS]
                  - flowId: up_c
                    states: [SUCCESS]
            """);
        harness.executionService().create(sessionA, "up_c", null, Map.of());
        harness.drainAll();
        assertThat(harness.executionService().findByFlowId(sessionA, "down_at_least_2", 0, 20)).isEmpty();
        harness.executionService().create(sessionA, "up_b", null, Map.of("tag", "B3"));
        harness.drainAll();
        List<ExecutionSummary> atLeastRuns = harness.executionService().findByFlowId(sessionA, "down_at_least_2", 0, 20);
        assertThat(atLeastRuns).hasSize(1);
        harness.assertGlobalInvariants(tenantA, atLeastRuns.getFirst().id());

        // TRG-08: 自动触发受启动前检查（BLOCK_CREATION）与流程并发限流（CANCEL）约束
        harness.flowService().create(sessionA, """
            id: trg08_guarded_flow
            variables:
              concurrency:
                limit: 1
                behavior: CANCEL
            checks:
              - when: "{{ inputs.allowed == true }}"
                behavior: BLOCK_EXECUTION
                message: "blocked by check"
            inputs:
              - id: allowed
                type: BOOL
                defaults: true
            tasks:
              - id: p
                type: org.flow.plugin.core.flow.Pause
            triggers:
              - id: cron_g
                type: org.flow.plugin.core.trigger.Schedule
                cron: "0 * * * *"
            """);
        // 前检不通过 -> 定时触发静默阻断不创建实例
        harness.fireCron(tenantA, "trg08_guarded_flow", "cron_g", "cron_blk_" + StringUtil.newId(), Map.of("allowed", false));
        assertThat(harness.executionService().findByFlowId(sessionA, "trg08_guarded_flow", 0, 20)).isEmpty();
        // 第 1 个实例占位 PAUSED，第 2 个定时触发受并发限流直接 CANCELLED
        String firstSlot = "cron_ok1_" + StringUtil.newId();
        String secondSlot = "cron_cancel2_" + StringUtil.newId();
        harness.fireCron(tenantA, "trg08_guarded_flow", "cron_g", firstSlot, Map.of("allowed", true));
        harness.fireCron(tenantA, "trg08_guarded_flow", "cron_g", secondSlot, Map.of("allowed", true));
        assertThat(requireExecution(sessionA, firstSlot).getState().getCurrent()).isEqualTo(State.Type.PAUSED);
        assertThat(requireExecution(sessionA, secondSlot).getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
        harness.executionService().kill(sessionA, firstSlot);
        harness.drainAll();
        harness.assertGlobalInvariants(tenantA, firstSlot);
        harness.assertGlobalInvariants(tenantA, secondSlot);
    }

    /**
     * 覆盖 {@code TRG-05}、{@code TRG-06}、{@code TRG-07}、{@code TRG-08}：
     * 验证 {@link FlowWebhookService} 凭证常量时间校验（非法抛 {@link SecurityException}）、
     * 禁用/已删/草稿/无触发器同步拒绝、异步模式立即返回、同步 {@code wait=true} 跨线程
     * {@code ExecutionTerminalWaiter} 唤醒、渲染 {@code webhook.inputs} 模板（{@code {{ trigger.body.* }}}）、
     * 遵守 {@code returnOutputs} 开关（{@code false} 空 Map / {@code true} 流程级输出），
     * 以及 {@code QUEUED}/{@code PAUSED} 同步回调被 {@code kill()} 立即唤醒不干等超时。
     *
     * @throws Exception 当流程解析或并发等待异常时抛出
     */
    @Test
    void trg05ToTrg07_webhookAuthGuardsAsyncSyncOutputsTemplateAndKillWakeup() throws Exception {
        String tenantId = "t_wh_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "ops-wh");
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            // 1. TRG-07 拦截测试：不存在 / 仅草稿 / 已禁用 / 已删除 / 触发器禁用 / 非法凭证
            harness.flowService().create(
                session,
                GenericFlow.fromYaml(tenantId, """
                    id: wh_draft_only
                    tasks:
                      - id: ok
                        type: org.flow.plugin.core.debug.Return
                        format: "draft"
                    triggers:
                      - id: wh
                        type: org.flow.plugin.core.trigger.Webhook
                        key: "draft-secret"
                    """).toBuilder().draft(true).build()
            );
            harness.flowService().create(session, """
                id: wh_disabled_flow
                disabled: true
                tasks:
                  - id: ok
                    type: org.flow.plugin.core.debug.Return
                    format: "no"
                triggers:
                  - id: wh
                    type: org.flow.plugin.core.trigger.Webhook
                    key: "sec-dis"
                """);
            harness.flowService().create(session, """
                id: wh_deleted_flow
                tasks:
                  - id: ok
                    type: org.flow.plugin.core.debug.Return
                    format: "no"
                triggers:
                  - id: wh
                    type: org.flow.plugin.core.trigger.Webhook
                    key: "sec-del"
                """);
            harness.flowService().delete(session, "wh_deleted_flow");
            harness.flowService().create(session, """
                id: wh_disabled_trigger
                tasks:
                  - id: ok
                    type: org.flow.plugin.core.debug.Return
                    format: "no"
                triggers:
                  - id: wh_off
                    type: org.flow.plugin.core.trigger.Webhook
                    disabled: true
                    key: "sec-off"
                """);

            assertThatThrownBy(() -> harness.webhookService().handle(tenantId, "no_such_flow", "wh", "k", null))
                .isInstanceOf(NoSuchElementException.class);
            assertThatThrownBy(() -> harness.webhookService().handle(tenantId, "wh_draft_only", "wh", "draft-secret", null))
                .isInstanceOf(NoSuchElementException.class);
            assertThatThrownBy(() -> harness.webhookService().handle(tenantId, "wh_disabled_flow", "wh", "sec-dis", null))
                .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> harness.webhookService().handle(tenantId, "wh_deleted_flow", "wh", "sec-del", null))
                .isInstanceOf(NoSuchElementException.class);
            assertThatThrownBy(() -> harness.webhookService().handle(tenantId, "wh_disabled_trigger", "wh_off", "sec-off", null))
                .isInstanceOf(IllegalStateException.class);

            // 2. TRG-05 异步模式 + webhook.inputs 渲染 {{ trigger.body.* }} + 非法凭证 SecurityException
            harness.flowService().create(session, """
                id: wh_async_flow
                inputs:
                  - id: customer
                    type: STRING
                  - id: amount
                    type: INT
                tasks:
                  - id: process
                    type: org.flow.plugin.core.debug.Return
                    format: "order:{{ inputs.customer }}:{{ inputs.amount }}"
                outputs:
                  - id: receipt
                    type: STRING
                    value: "{{ outputs.process.value }}"
                triggers:
                  - id: hook_async
                    type: org.flow.plugin.core.trigger.Webhook
                    key: "secret-async-key"
                    wait: false
                    inputs:
                      customer: "{{ trigger.body.customer }}"
                      amount: "{{ trigger.body.amount }}"
                """);
            assertThatThrownBy(() -> harness.webhookService().handle(
                tenantId, "wh_async_flow", "hook_async", "wrong-secret-key", null
            )).isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> harness.webhookService().handle(
                tenantId, "wh_async_flow", "hook_async", "   ", null
            )).isInstanceOf(IllegalArgumentException.class);
            assertThat(harness.executionService().findByFlowId(session, "wh_async_flow", 0, 20)).isEmpty();

            FlowWebhookService.WebhookRequest asyncReq = FlowWebhookService.WebhookRequest.from(
                Map.of("customer", "acme", "amount", 500),
                Map.of("X-Req", List.of("r1")),
                Map.of(),
                Map.of(),
                null
            );
            FlowWebhookService.WebhookResponse asyncResp = harness.webhookService().handle(
                tenantId, "wh_async_flow", "hook_async", "secret-async-key", asyncReq
            );
            assertThat(asyncResp.executionId()).isNotBlank();
            assertThat(asyncResp.outputs()).isEmpty();
            harness.drainAll();
            assertThat(requireExecution(session, asyncResp.executionId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, asyncResp.executionId()))
                .containsEntry("receipt", "order:acme:500");
            harness.assertGlobalInvariants(tenantId, asyncResp.executionId());

            // 3. TRG-06 同步等待模式 wait=true：验证 returnOutputs=true 返回流程级 outputs，returnOutputs=false 返回空 Map
            harness.flowService().create(session, """
                id: wh_sync_flow
                inputs:
                  - id: item
                    type: STRING
                tasks:
                  - id: build
                    type: org.flow.plugin.core.debug.Return
                    format: "sync:{{ inputs.item }}"
                outputs:
                  - id: result
                    type: STRING
                    value: "{{ outputs.build.value }}"
                triggers:
                  - id: hook_with_out
                    type: org.flow.plugin.core.trigger.Webhook
                    key: "sync-key-1"
                    wait: true
                    returnOutputs: true
                    inputs:
                      item: "{{ trigger.body.item }}"
                  - id: hook_no_out
                    type: org.flow.plugin.core.trigger.Webhook
                    key: "sync-key-2"
                    wait: true
                    returnOutputs: false
                    inputs:
                      item: "{{ trigger.body.item }}"
                """);

            FlowWebhookService.WebhookRequest syncReq1 = FlowWebhookService.WebhookRequest.from(
                Map.of("item", "widget"), Map.of(), Map.of(), Map.of(), 10_000L
            );
            Future<FlowWebhookService.WebhookResponse> syncFuture1 = pool.submit(() ->
                harness.webhookService().handle(tenantId, "wh_sync_flow", "hook_with_out", "sync-key-1", syncReq1)
            );
            // 等待异步线程启动并入队事件后，主线程泵动引擎收敛并推送 EXECUTION_TERMINATED 唤醒等待器
            awaitCondition(() -> harness.pendingAdvanceCount() > 0, 5_000L);
            harness.drainAll();
            FlowWebhookService.WebhookResponse syncResp1 = syncFuture1.get(5, TimeUnit.SECONDS);
            assertThat(syncResp1.state()).isEqualTo(State.Type.SUCCESS);
            assertThat(syncResp1.outputs()).containsEntry("result", "sync:widget");
            harness.assertGlobalInvariants(tenantId, syncResp1.executionId());

            FlowWebhookService.WebhookRequest syncReq2 = FlowWebhookService.WebhookRequest.from(
                Map.of("item", "hidden"), Map.of(), Map.of(), Map.of(), 10_000L
            );
            Future<FlowWebhookService.WebhookResponse> syncFuture2 = pool.submit(() ->
                harness.webhookService().handle(tenantId, "wh_sync_flow", "hook_no_out", "sync-key-2", syncReq2)
            );
            awaitCondition(() -> harness.pendingAdvanceCount() > 0, 5_000L);
            harness.drainAll();
            FlowWebhookService.WebhookResponse syncResp2 = syncFuture2.get(5, TimeUnit.SECONDS);
            assertThat(syncResp2.state()).isEqualTo(State.Type.SUCCESS);
            assertThat(syncResp2.outputs()).isEmpty();
            harness.assertGlobalInvariants(tenantId, syncResp2.executionId());

            // 4. TRG-06 关键边界：PAUSED 与 QUEUED 同步回调被 kill() 立即唤醒返回 KILLED，绝不干等 30s 超时
            harness.flowService().create(session, """
                id: wh_sync_pause_queue
                variables:
                  concurrency:
                    limit: 1
                    behavior: QUEUE
                tasks:
                  - id: hold
                    type: org.flow.plugin.core.flow.Pause
                triggers:
                  - id: hook_wait
                    type: org.flow.plugin.core.trigger.Webhook
                    key: "sync-pq-key"
                    wait: true
                    returnOutputs: true
                """);

            FlowWebhookService.WebhookRequest longWaitReq = FlowWebhookService.WebhookRequest.from(
                Map.of(), Map.of(), Map.of(), Map.of(), 30_000L
            );
            // 同步回调 #1 进入 PAUSED
            Future<FlowWebhookService.WebhookResponse> pausedSyncFuture = pool.submit(() ->
                harness.webhookService().handle(tenantId, "wh_sync_pause_queue", "hook_wait", "sync-pq-key", longWaitReq)
            );
            awaitCondition(() -> harness.pendingAdvanceCount() > 0, 5_000L);
            harness.drainAll();
            List<ExecutionSummary> pqRuns1 = harness.executionService().findByFlowId(session, "wh_sync_pause_queue", 0, 20);
            assertThat(pqRuns1).hasSize(1);
            String pausedExecId = pqRuns1.getFirst().id();
            assertThat(requireExecution(session, pausedExecId).getState().getCurrent()).isEqualTo(State.Type.PAUSED);

            // 同步回调 #2 因并发上限=1 进入 QUEUED
            Future<FlowWebhookService.WebhookResponse> queuedSyncFuture = pool.submit(() ->
                harness.webhookService().handle(tenantId, "wh_sync_pause_queue", "hook_wait", "sync-pq-key", longWaitReq)
            );
            awaitCondition(() -> harness.executionService().findByFlowId(session, "wh_sync_pause_queue", 0, 20).size() == 2, 5_000L);
            String queuedExecId = harness.executionService().findByFlowId(session, "wh_sync_pause_queue", 0, 20).stream()
                .map(ExecutionSummary::id)
                .filter(id -> !id.equals(pausedExecId))
                .findFirst()
                .orElseThrow();
            assertThat(requireExecution(session, queuedExecId).getState().getCurrent()).isEqualTo(State.Type.QUEUED);

            // 分别 kill QUEUED 与 PAUSED 实例 -> 两条同步等待调用方必须在远小于 30s 内立即被唤醒返回 KILLED
            long startKillMs = System.currentTimeMillis();
            harness.executionService().kill(session, queuedExecId);
            harness.drainAll();
            FlowWebhookService.WebhookResponse queuedKilledResp = queuedSyncFuture.get(5, TimeUnit.SECONDS);
            assertThat(queuedKilledResp.state()).isEqualTo(State.Type.KILLED);

            harness.executionService().kill(session, pausedExecId);
            harness.drainAll();
            FlowWebhookService.WebhookResponse pausedKilledResp = pausedSyncFuture.get(5, TimeUnit.SECONDS);
            assertThat(pausedKilledResp.state()).isEqualTo(State.Type.KILLED);
            assertThat(System.currentTimeMillis() - startKillMs).isLessThan(10_000L);

            harness.assertGlobalInvariants(tenantId, queuedExecId);
            harness.assertGlobalInvariants(tenantId, pausedExecId);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 按会话与编号加载执行实例，缺失时立即断言失败。
     *
     * @param session 宿主会话
     * @param executionId 执行实例编号
     * @return 执行实例对象
     */
    private static Execution requireExecution(HostSession session, String executionId) {
        return harness.executionService().findById(session, executionId)
            .orElseThrow(() -> new AssertionError("Execution not found: " + executionId));
    }

    /**
     * 查找执行实例中指定步骤标识的唯一运行记录。
     *
     * @param execution 执行实例
     * @param taskId 步骤标识
     * @return 匹配的步骤运行记录
     */
    private static TaskRun findSingleTaskRun(Execution execution, String taskId) {
        return ListUtils.emptyOnNull(execution.getTaskRunList()).stream()
            .filter(run -> taskId.equals(run.getTaskId()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("TaskRun not found: " + taskId + " in execution " + execution.getId()));
    }

    /**
     * 提取执行实例中已落盘的全部步骤标识列表。
     *
     * @param execution 执行实例
     * @return 步骤标识列表
     */
    private static List<String> taskIds(Execution execution) {
        List<String> ids = new ArrayList<>();
        for (TaskRun run : ListUtils.emptyOnNull(execution.getTaskRunList())) {
            ids.add(run.getTaskId());
        }
        return ids;
    }

    /**
     * 查询某父实例派生出的指定子流程全部子执行编号列表（按时间顺序）。
     *
     * @param session 宿主会话
     * @param childFlowId 子流程标识
     * @param parentExecutionId 父执行实例编号
     * @return 子执行编号列表
     */
    private static List<String> findChildExecutionIds(HostSession session, String childFlowId, String parentExecutionId) {
        List<ExecutionSummary> summaries = harness.executionService().findByFlowId(session, childFlowId, 0, 50);
        List<String> matched = new ArrayList<>();
        for (ExecutionSummary summary : summaries) {
            Optional<ExecutionEnvelope> envOpt = harness.executionRepository().loadEnvelope(session.getCompanyId(), summary.id());
            if (envOpt.isPresent() && parentExecutionId.equals(envOpt.get().parentExecutionId())) {
                matched.add(summary.id());
            }
        }
        return matched;
    }

    /**
     * 在给定超时窗口内条件轮询等待断言成立，避免脆弱的固定时长休眠。
     *
     * @param condition 等待满足的布尔条件
     * @param timeoutMillis 最大等待毫秒数
     * @throws InterruptedException 当等待线程被中断时抛出
     */
    private static void awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMillis)
        throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        assertThat(condition.getAsBoolean()).as("Condition was not satisfied within %dms", timeoutMillis).isTrue();
    }
}
