package org.flow.core.scenarios;

import java.sql.Connection;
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
import java.util.stream.Collectors;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.State;
import org.flow.core.runtime.events.DelayRequest;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.events.OutboundAction;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.NodeTrace;
import org.flow.core.runtime.model.TaskOutputReceipt;
import org.flow.core.runtime.persistence.OutboundDispatchCoordinator;
import org.flow.core.runtime.runner.FlowTaskRunner;
import org.flow.core.runtime.runner.TaskExecutionOutcome;
import org.flow.core.scenarios.RealPostgresFlowScenarioHarness.HostSession;
import org.flow.core.scenarios.RealPostgresFlowScenarioHarness.ScenarioProbeTask;
import org.flow.plugin.api.exceptions.FlowNodeException;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.paas.common.util.StringUtil;

import io.micronaut.data.connection.jdbc.advice.DelegatingDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 PostgreSQL 17 崩溃恢复、C2/C4/C6/C8 故障注入、并发 {@code xmin::text} CAS 与索引/轨迹集成场景测试：
 * 完整覆盖 {@code REC-01} ~ {@code REC-05} 及架构 C2/C4/C6/C8 崩溃安全闭环。
 */
class FlowCrashRecoveryAndCasScenarioTest {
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
     * 每个用例前清除故障注入钩子与内存事件队列，保证故障注入零泄露。
     */
    @BeforeEach
    void resetFaultHooksAndQueues() {
        harness.transport().setBeforePublishHook(null);
        harness.timer().setBeforeScheduleHook(null);
        harness.clearPendingQueues();
        harness.transport().clear();
        harness.timer().clear();
    }

    /**
     * 覆盖 **C2 崩溃窗口故障注入**：
     * 模拟同步入口 {@code ExecutionService.create()} 在 PG 事务提交写入 {@code pending_actions} 后、
     * 发送 {@code START} 消息前崩溃；验证滞留时间未超 10s 时不误扫，超过 10s 后由
     * {@link OutboundDispatchCoordinator#recoverStalePendingActions()} 自动补发、CAS 销账入 {@code recent_event_ids}
     * 并完整推进至 {@code SUCCESS}。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void c2_syncEntryCrashAfterDbCommitRecoveredByStalePendingActions() throws Exception {
        String tenantId = "t_c2_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-c2");
        String flowId = "c2_recovery_flow";
        String execId = "c2_exec_" + StringUtil.newId();

        String yaml = """
            id: c2_recovery_flow
            tasks:
              - id: step1
                type: org.flow.plugin.core.debug.Return
                format: "c2-recovered"
            outputs:
              - id: val
                type: STRING
                value: "{{ outputs.step1.value }}"
            """;
        harness.flowService().create(session, yaml);

        // 注入 C2 故障：同步提交 DB 后、Pulsar publishAdvanceSync 前崩溃
        harness.transport().setBeforePublishHook(() -> {
            throw new IllegalStateException("simulated C2 crash before pulsar publish");
        });
        try {
            assertThatThrownBy(() -> harness.executionService().create(session, flowId, null, execId, Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("C2 crash");
        } finally {
            harness.transport().setBeforePublishHook(null);
        }

        // 核验 DB 已持久化 CREATED 且 pending_actions 留痕、内存队列为空
        ExecutionEnvelope crashedEnv = harness.executionRepository().loadEnvelope(tenantId, execId).orElseThrow();
        assertThat(crashedEnv.execution().getState().getCurrent()).isEqualTo(State.Type.CREATED);
        assertThat(crashedEnv.pendingActions()).hasSize(1);
        String pendingEventId = crashedEnv.pendingActions().keySet().iterator().next();
        assertThat(crashedEnv.hasCompletedEvent(pendingEventId)).isFalse();
        assertThat(harness.pendingAdvanceCount()).isZero();

        // 推进时钟仅 5s（< 10s 阈值）时不触发恢复
        harness.clock().advanceMillis(5_000L);
        assertThat(harness.runPendingActionRecovery()).isZero();
        assertThat(harness.executionRepository().loadEnvelope(tenantId, execId).orElseThrow().pendingActions())
            .containsKey(pendingEventId);

        // 推进时钟超过 DEFAULT_STALE_THRESHOLD_MILLIS（10s），自动补发、销账并推进收敛至 SUCCESS
        harness.clock().advanceMillis(OutboundDispatchCoordinator.DEFAULT_STALE_THRESHOLD_MILLIS + 1_000L);
        int recovered = harness.runPendingActionRecovery();
        assertThat(recovered).isGreaterThanOrEqualTo(1);

        ExecutionEnvelope finishedEnv = harness.executionRepository().loadEnvelope(tenantId, execId).orElseThrow();
        assertThat(finishedEnv.execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(finishedEnv.pendingActions()).isEmpty();
        assertThat(finishedEnv.hasCompletedEvent(pendingEventId)).isTrue();
        assertThat(harness.executionService().getOutputs(session, execId)).containsEntry("val", "c2-recovered");
        harness.assertGlobalInvariants(tenantId, execId);
    }

    /**
     * 覆盖 **C4 崩溃窗口故障注入（含多并行叶子任务 + {@code SPAWN_CHILD} 子执行）**：
     * 模拟 {@link org.flow.core.runtime.engine.FlowAdvanceProcessor} CAS 提交 {@code pending_actions[eventId]} 后、
     * 在发送完第 1 条外部动作时崩溃（第 2 条叶子任务与 {@code SPAWN_CHILD} 均尚未发送）；
     * 重投同一 {@code eventId} 时命中 C4 补发分支，零重算状态机、幂等补发全部动作（零重复子执行）并收敛 {@code SUCCESS}。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void c4_midDispatchCrashWithParallelTasksAndSpawnChildIdempotentlyReplaysZeroLoss() throws Exception {
        String tenantId = "t_c4_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-c4");
        String probeLeaf1 = "c4_leaf1_" + StringUtil.newId();
        String probeLeaf2 = "c4_leaf2_" + StringUtil.newId();
        String probeChild = "c4_child_" + StringUtil.newId();

        ScenarioProbeTask.register(probeLeaf1, (idx, nodeCtx, runCtx) -> Map.of("leaf", "1"));
        ScenarioProbeTask.register(probeLeaf2, (idx, nodeCtx, runCtx) -> Map.of("leaf", "2"));
        ScenarioProbeTask.register(probeChild, (idx, nodeCtx, runCtx) -> Map.of("child", "ok"));
        try {
            String childYaml = """
                id: c4_child_flow
                tasks:
                  - id: child_work
                    type: %s
                    probeKey: "%s"
                outputs:
                  - id: childOut
                    type: STRING
                    value: "{{ outputs.child_work.values.child }}"
                """.formatted(ScenarioProbeTask.class.getName(), probeChild);
            String parentYaml = """
                id: c4_parent_flow
                tasks:
                  - id: parallel_root
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: leaf_1
                        type: %s
                        probeKey: "%s"
                      - id: leaf_2
                        type: %s
                        probeKey: "%s"
                      - id: call_child
                        type: org.flow.plugin.core.flow.Subflow
                        flowId: c4_child_flow
                        wait: true
                  - id: merge_step
                    type: org.flow.plugin.core.debug.Return
                    format: "{{ outputs.leaf_1.values.leaf }}-{{ outputs.leaf_2.values.leaf }}-{{ outputs.call_child.outputs.childOut }}"
                outputs:
                  - id: merged
                    type: STRING
                    value: "{{ outputs.merge_step.value }}"
                """.formatted(
                ScenarioProbeTask.class.getName(), probeLeaf1,
                ScenarioProbeTask.class.getName(), probeLeaf2
            );

            harness.flowService().create(session, childYaml);
            harness.flowService().create(session, parentYaml);

            Execution parent = harness.executionService().create(session, "c4_parent_flow", null, Map.of());
            // 拦截初始 START 事件（不直接 drainAll）
            FlowAdvanceEvent startEvent = harness.pollNextAdvance().orElseThrow();
            assertThat(startEvent.type()).isEqualTo(FlowAdvanceEvent.Type.START);

            // 注入 C4 崩溃：允许发出第 1 条外部动作后立即崩溃，迫使第 2 条叶子与 SPAWN_CHILD 未发出
            AtomicInteger publishCalls = new AtomicInteger(0);
            harness.transport().setBeforePublishHook(() -> {
                if (publishCalls.incrementAndGet() >= 2) {
                    throw new IllegalStateException("simulated C4 crash mid outbound dispatch");
                }
            });
            try {
                assertThatThrownBy(() -> harness.advanceProcessor().process(startEvent))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("C4 crash");
            } finally {
                harness.transport().setBeforePublishHook(null);
            }

            // 验证 pending_actions[startEvent.eventId] 完整保留了 2 个 TASK + 1 个 SPAWN_CHILD 且尚未销账
            ExecutionEnvelope midCrashEnv = harness.executionRepository().loadEnvelope(tenantId, parent.getId()).orElseThrow();
            assertThat(midCrashEnv.hasPendingEvent(startEvent.eventId())).isTrue();
            List<OutboundAction> pendingList = midCrashEnv.pendingActions().get(startEvent.eventId());
            assertThat(pendingList)
                .extracting(OutboundAction::kind)
                .containsExactlyInAnyOrder(OutboundAction.Kind.TASK, OutboundAction.Kind.TASK, OutboundAction.Kind.SPAWN_CHILD);
            String expectedChildExecId = pendingList.stream()
                .filter(action -> action.kind() == OutboundAction.Kind.SPAWN_CHILD)
                .findFirst()
                .orElseThrow()
                .childExecutionId();
            assertThat(harness.executionRepository().loadEnvelope(tenantId, expectedChildExecId)).isEmpty();

            // 重投同一个 startEvent -> 命中 C4 幂等补发分支（不重算状态机），补发全部动作含 SPAWN_CHILD 并 CAS 销账
            harness.advanceProcessor().process(startEvent);
            ExecutionEnvelope afterReplayEnv = harness.executionRepository().loadEnvelope(tenantId, parent.getId()).orElseThrow();
            assertThat(afterReplayEnv.hasPendingEvent(startEvent.eventId())).isFalse();
            assertThat(afterReplayEnv.hasCompletedEvent(startEvent.eventId())).isTrue();
            assertThat(harness.executionRepository().loadEnvelope(tenantId, expectedChildExecId)).isPresent();

            // 驱动所有队列收敛（含重投产生的重复 TASK_1 也被 C8 回执幂等吸收）
            harness.drainAll();

            Execution parentDone = harness.executionService().findById(session, parent.getId()).orElseThrow();
            assertThat(parentDone.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, parent.getId()))
                .containsEntry("merged", "1-2-ok");
            // 核验全部叶子与子流程均严格只执行 1 次业务代码，且仅生成 1 条子执行
            assertThat(ScenarioProbeTask.invocationCount(probeLeaf1)).isEqualTo(1);
            assertThat(ScenarioProbeTask.invocationCount(probeLeaf2)).isEqualTo(1);
            assertThat(ScenarioProbeTask.invocationCount(probeChild)).isEqualTo(1);
            assertThat(harness.executionService().findByFlowId(session, "c4_child_flow", 0, 10)).hasSize(1);

            harness.assertGlobalInvariants(tenantId, parent.getId());
            harness.assertGlobalInvariants(tenantId, expectedChildExecId);
        } finally {
            ScenarioProbeTask.unregister(probeLeaf1);
            ScenarioProbeTask.unregister(probeLeaf2);
            ScenarioProbeTask.unregister(probeChild);
        }
    }

    /**
     * 覆盖 **C6 去重窗防护**：
     * 模拟推进事件已销账写入 {@code recent_event_ids} 后在 ACK 前崩溃重投同一 {@code eventId}，
     * 验证直接命中去重窗跳过，零状态机重算、零新 CAS 写（{@code xmin} 不变）、零重复外发动作。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void c6_redeliveredEventInRecentWindowIsSkippedWithZeroWritesAndZeroSideEffects() throws Exception {
        String tenantId = "t_c6_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-c6");
        String probeKey = "c6_probe_" + StringUtil.newId();
        ScenarioProbeTask.register(probeKey, (idx, nodeCtx, runCtx) -> Map.of("v", idx));

        try {
            String yaml = """
                id: c6_dedup_flow
                tasks:
                  - id: work
                    type: %s
                    probeKey: "%s"
                """.formatted(ScenarioProbeTask.class.getName(), probeKey);
            harness.flowService().create(session, yaml);

            Execution created = harness.executionService().create(session, "c6_dedup_flow", null, Map.of());
            FlowAdvanceEvent startEvent = harness.pollNextAdvance().orElseThrow();
            harness.advanceProcessor().process(startEvent);

            // 确认 startEvent 已销账进入 recent_event_ids，记录当前 xmin 与事件数
            ExecutionEnvelope afterFirst = harness.executionRepository().loadEnvelope(tenantId, created.getId()).orElseThrow();
            assertThat(afterFirst.hasCompletedEvent(startEvent.eventId())).isTrue();
            String xminBeforeRedeliver = afterFirst.snapshot().xmin();
            int taskEventsBefore = harness.transport().taskEvents().size();
            int taskRunsBefore = afterFirst.execution().getTaskRunList().size();

            // 模拟 ACK 丢失后消息队列重投完全相同的 startEvent
            harness.advanceProcessor().process(startEvent);

            ExecutionEnvelope afterRedeliver = harness.executionRepository().loadEnvelope(tenantId, created.getId()).orElseThrow();
            assertThat(afterRedeliver.snapshot().xmin()).isEqualTo(xminBeforeRedeliver);
            assertThat(afterRedeliver.execution().getTaskRunList()).hasSize(taskRunsBefore);
            assertThat(harness.transport().taskEvents()).hasSize(taskEventsBefore);

            // 收尾跑完并验不变式
            harness.drainAll();
            assertThat(ScenarioProbeTask.invocationCount(probeKey)).isEqualTo(1);
            harness.assertGlobalInvariants(tenantId, created.getId());
        } finally {
            ScenarioProbeTask.unregister(probeKey);
        }
    }

    /**
     * 覆盖 **C8 回执幂等与防误短路重试**：
     * <ul>
     *   <li><strong>场景 A（永久错误 {@code retryable=false} 的 C8 崩溃补发）</strong>：模拟 {@code task_outputs(tr1, attempt=1)}
     *       已落盘但在发送 {@code TASK_RESULT} 前崩溃；重投同一 {@code attempt=1} 时命中回执、跳过业务重跑，
     *       精确保留 {@code FAILED} 与 {@code retryable=false} 不误触发重试，且不泄漏内部元数据键；</li>
     *   <li><strong>场景 B（可重试 {@code attempt=2} 防误短路）</strong>：验证 {@code attempt=1} 失败回执落盘后，
     *       派发 {@code attempt=2} 绝不被 {@code attempt=1} 回执误短路，正常执行第 2 次业务动作并收敛 {@code SUCCESS}。</li>
     * </ul>
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void c8_taskOutputReceiptIdempotencyPreservesNonRetryableErrorAndDoesNotShortCircuitAttempt2() throws Exception {
        String tenantId = "t_c8_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-c8");

        // --- 场景 A：永久错误 retryable=false 的 C8 崩溃补发（即使配置了 maxAttempts=3 也不得误重试） ---
        String permProbeKey = "c8_perm_" + StringUtil.newId();
        ScenarioProbeTask.register(permProbeKey, (idx, nodeCtx, runCtx) -> {
            throw FlowNodeException.permanent("ERR_PERM_DENIED", "permanent business denial");
        });

        // --- 场景 B：可重试错误 attempt=1 失败后 attempt=2 正常执行成功 ---
        String retryProbeKey = "c8_retry_" + StringUtil.newId();
        ScenarioProbeTask.register(retryProbeKey, (idx, nodeCtx, runCtx) -> {
            if (idx == 1) {
                throw FlowNodeException.retryable("ERR_TEMP_IO", "transient network timeout");
            }
            return Map.of("attemptResult", "recovered-on-attempt-" + idx);
        });

        try {
            String permYaml = """
                id: c8_perm_error_flow
                tasks:
                  - id: perm_step
                    type: %s
                    probeKey: "%s"
                    retry:
                      type: constant
                      maxAttempts: 3
                      interval: PT1S
                """.formatted(ScenarioProbeTask.class.getName(), permProbeKey);
            harness.flowService().create(session, permYaml);

            Execution permExec = harness.executionService().create(session, "c8_perm_error_flow", null, Map.of());
            harness.drainAdvanceOnly();
            FlowTaskDispatchEvent permDispatch = harness.pollNextTask().orElseThrow();
            assertThat(permDispatch.attempt()).isEqualTo(1);

            // 模拟 task_outputs 落盘成功但 publishAdvanceSync(TASK_RESULT) 崩溃
            harness.transport().setBeforePublishHook(() -> {
                throw new IllegalStateException("simulated C8 crash after task_outputs upsert");
            });
            try {
                assertThatThrownBy(() -> harness.taskRunner().execute(permDispatch))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("C8 crash");
            } finally {
                harness.transport().setBeforePublishHook(null);
            }

            // 确认业务已跑 1 次且 task_outputs(attempt=1) 已落盘
            assertThat(ScenarioProbeTask.invocationCount(permProbeKey)).isEqualTo(1);
            Optional<TaskOutputReceipt> savedReceipt = harness.taskOutputRepository()
                .findReceipt(tenantId, permDispatch.taskRunId(), 1);
            assertThat(savedReceipt).isPresent();
            assertThat(savedReceipt.get().outcomeState()).isEqualTo(State.Type.FAILED);

            // 重投同一 attempt=1：必须命中回执跳过业务重跑，且完整保留 retryable=false 与错误码
            TaskExecutionOutcome replayedOutcome = harness.taskRunner().execute(permDispatch);
            assertThat(replayedOutcome.replayedFromReceipt()).isTrue();
            assertThat(replayedOutcome.outcomeState()).isEqualTo(State.Type.FAILED);
            assertThat(replayedOutcome.retryable()).isFalse();
            assertThat(replayedOutcome.errorCode()).isEqualTo("ERR_PERM_DENIED");
            assertThat(replayedOutcome.outputs()).doesNotContainKey(FlowTaskRunner.RECEIPT_FAILURE_META_KEY);
            assertThat(ScenarioProbeTask.invocationCount(permProbeKey)).isEqualTo(1);

            // 推进状态机：由于保留了 retryable=false，绝不进入重试而是直接收敛为 FAILED
            harness.drainAll();
            Execution permDone = harness.executionService().findById(session, permExec.getId()).orElseThrow();
            assertThat(permDone.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(harness.transport().delayedTaskEvents()).isEmpty();
            assertThat(harness.timer().activeDelays()).isEmpty();
            harness.assertGlobalInvariants(tenantId, permExec.getId());

            // --- 场景 B：attempt=2 不被 attempt=1 回执误短路 ---
            String retryYaml = """
                id: c8_retry_attempt2_flow
                tasks:
                  - id: flaky_step
                    type: %s
                    probeKey: "%s"
                    retry:
                      type: constant
                      maxAttempts: 3
                      interval: PT2S
                outputs:
                  - id: finalMsg
                    type: STRING
                    value: "{{ outputs.flaky_step.values.attemptResult }}"
                """.formatted(ScenarioProbeTask.class.getName(), retryProbeKey);
            harness.flowService().create(session, retryYaml);

            Execution retryExec = harness.executionService().create(session, "c8_retry_attempt2_flow", null, Map.of());
            harness.drainAll();

            // attempt=1 失败后进入短退避（<= 30s 走 TASK_DELAYED）
            assertThat(ScenarioProbeTask.invocationCount(retryProbeKey)).isEqualTo(1);
            assertThat(harness.transport().delayedTaskEvents()).hasSize(1);
            FlowTaskDispatchEvent attempt2Event = harness.transport().delayedTaskEvents().getFirst().event();
            assertThat(attempt2Event.attempt()).isEqualTo(2);

            // 推进时钟 2s 触发 attempt=2：绝不被 attempt=1 回执短路，真实执行第 2 次并落盘 attempt=2 成功回执
            harness.advanceClockAndFireDueDelays(2_500L);

            Execution retryDone = harness.executionService().findById(session, retryExec.getId()).orElseThrow();
            assertThat(retryDone.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(ScenarioProbeTask.invocationCount(retryProbeKey)).isEqualTo(2);
            assertThat(harness.executionService().getOutputs(session, retryExec.getId()))
                .containsEntry("finalMsg", "recovered-on-attempt-2");
            assertThat(harness.taskOutputRepository().findReceipt(tenantId, attempt2Event.taskRunId(), 1))
                .isPresent().get().extracting(TaskOutputReceipt::outcomeState).isEqualTo(State.Type.FAILED);
            assertThat(harness.taskOutputRepository().findReceipt(tenantId, attempt2Event.taskRunId(), 2))
                .isPresent().get().extracting(TaskOutputReceipt::outcomeState).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, retryExec.getId());
        } finally {
            ScenarioProbeTask.unregister(permProbeKey);
            ScenarioProbeTask.unregister(retryProbeKey);
        }
    }

    /**
     * 覆盖 {@code REC-01}、{@code REC-02}、{@code REC-03}：
     * 在真实 PostgreSQL 17 中同时保留暂停实例（{@code REC-01}）、定时暂停等待与长退避重试实例（{@code REC-02}）
     * 及并发限流排队中实例（{@code REC-03}），随后调用 {@link RealPostgresFlowScenarioHarness#restartKeepingSchema()}
     * 关闭并重建全新 Micronaut {@link io.micronaut.context.ApplicationContext} 模拟真实进程崩溃重启；
     * 验证重启后已成功步骤绝不重复执行、定时唤醒与暂停恢复无缝接续、排队实例在名额释放后严格按序出队至全量收敛。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void rec01_rec02_rec03_realContextRestartPreservesPauseTimerRetryAndQueueState() throws Exception {
        String tenantId = "t_rec_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-rec");

        String rec01Probe = "rec01_pre_" + StringUtil.newId();
        String rec02RetryProbe = "rec02_retry_" + StringUtil.newId();
        ScenarioProbeTask.register(rec01Probe, (idx, nodeCtx, runCtx) -> Map.of("pre", "ran-once"));
        ScenarioProbeTask.register(rec02RetryProbe, (idx, nodeCtx, runCtx) -> {
            if (idx == 1) {
                throw FlowNodeException.retryable("TEMP", "fail-before-restart");
            }
            return Map.of("retried", "succeeded-after-restart");
        });

        try {
            // REC-01 流程：step_pre -> pause_node -> step_post
            String rec01Yaml = """
                id: rec01_pause_flow
                tasks:
                  - id: step_pre
                    type: %s
                    probeKey: "%s"
                  - id: pause_node
                    type: org.flow.plugin.core.flow.Pause
                  - id: step_post
                    type: org.flow.plugin.core.debug.Return
                    format: "{{ outputs.step_pre.values.pre }}-resumed"
                outputs:
                  - id: result
                    type: STRING
                    value: "{{ outputs.step_post.value }}"
                """.formatted(ScenarioProbeTask.class.getName(), rec01Probe);

            // REC-02 流程 A：带暂停时长超时的 Pause（PT60S 到期自动恢复）
            String rec02TimedPauseYaml = """
                id: rec02_timed_pause_flow
                tasks:
                  - id: timed_pause
                    type: org.flow.plugin.core.flow.Pause
                    pauseDuration: PT60S
                  - id: after_timeout
                    type: org.flow.plugin.core.debug.Return
                    format: "auto-resumed"
                outputs:
                  - id: status
                    type: STRING
                    value: "{{ outputs.after_timeout.value }}"
                """;

            // REC-02 流程 B：长退避重试（PT45S > 30s 走耐用 Temporal Delay）
            String rec02LongRetryYaml = """
                id: rec02_long_retry_flow
                tasks:
                  - id: long_retry_step
                    type: %s
                    probeKey: "%s"
                    retry:
                      type: constant
                      maxAttempts: 2
                      interval: PT45S
                outputs:
                  - id: status
                    type: STRING
                    value: "{{ outputs.long_retry_step.values.retried }}"
                """.formatted(ScenarioProbeTask.class.getName(), rec02RetryProbe);

            // REC-03 流程：并发上限 1 排队模式
            String rec03QueueYaml = """
                id: rec03_queue_flow
                variables:
                  concurrency:
                    limit: 1
                    behavior: QUEUE
                tasks:
                  - id: hold_gate
                    type: org.flow.plugin.core.flow.Pause
                  - id: done_step
                    type: org.flow.plugin.core.debug.Return
                    format: "dequeued-ok"
                """;

            harness.flowService().create(session, rec01Yaml);
            harness.flowService().create(session, rec02TimedPauseYaml);
            harness.flowService().create(session, rec02LongRetryYaml);
            harness.flowService().create(session, rec03QueueYaml);

            // 启动全部 4 类实例并推进至崩溃前稳态
            Execution rec01Exec = harness.executionService().create(session, "rec01_pause_flow", null, Map.of());
            Execution rec02PauseExec = harness.executionService().create(session, "rec02_timed_pause_flow", null, Map.of());
            Execution rec02RetryExec = harness.executionService().create(session, "rec02_long_retry_flow", null, Map.of());
            Execution rec03Active = harness.executionService().create(session, "rec03_queue_flow", null, Map.of());
            Execution rec03Queued = harness.executionService().create(session, "rec03_queue_flow", null, Map.of());
            harness.drainAll();

            // 记录重启前的耐用计时器请求（模拟外部 Temporal 持久保存的未到期定时器）
            Map<String, DelayRequest> externalDurableDelays = Map.copyOf(harness.timer().activeDelays());
            assertThat(externalDurableDelays).hasSize(2);
            assertThat(ScenarioProbeTask.invocationCount(rec01Probe)).isEqualTo(1);
            assertThat(ScenarioProbeTask.invocationCount(rec02RetryProbe)).isEqualTo(1);
            assertThat(harness.executionRepository().loadEnvelope(tenantId, rec03Queued.getId()).orElseThrow()
                .execution().getState().getCurrent()).isEqualTo(State.Type.QUEUED);

            // 真实关闭并重启全新 Micronaut ApplicationContext（彻底清空内存态，仅留 PG 17 数据）
            harness.restartKeepingSchema();

            // 将外部 Temporal 持久保存的未到期延迟重新挂回新上下文的计时端口
            for (DelayRequest durableDelay : externalDurableDelays.values()) {
                harness.timer().scheduleDelaySync(durableDelay);
            }

            // 1. REC-01：仅凭 executionId 查回并恢复，step_pre 绝不重复执行
            Execution rec01Reloaded = harness.executionService().findById(session, rec01Exec.getId()).orElseThrow();
            assertThat(rec01Reloaded.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            String rec01PauseRunId = findTaskRun(rec01Reloaded, "pause_node").getId();
            harness.executionService().resume(session, rec01Exec.getId(), rec01PauseRunId, Map.of());
            harness.drainAll();
            assertThat(harness.executionService().findById(session, rec01Exec.getId()).orElseThrow()
                .getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, rec01Exec.getId()))
                .containsEntry("result", "ran-once-resumed");
            assertThat(ScenarioProbeTask.invocationCount(rec01Probe)).isEqualTo(1);

            // 2. REC-02：推进时钟 65 秒触发长退避重试与定时暂停自动恢复，二者全部收敛 SUCCESS
            harness.advanceClockAndFireDueDelays(65_000L);
            assertThat(harness.executionService().findById(session, rec02PauseExec.getId()).orElseThrow()
                .getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, rec02PauseExec.getId()))
                .containsEntry("status", "auto-resumed");
            assertThat(harness.executionService().findById(session, rec02RetryExec.getId()).orElseThrow()
                .getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, rec02RetryExec.getId()))
                .containsEntry("status", "succeeded-after-restart");
            assertThat(ScenarioProbeTask.invocationCount(rec02RetryProbe)).isEqualTo(2);

            // 3. REC-03：重启后恢复队头活跃实例 -> 排队实例自动出队进入 PAUSED -> 恢复后全量收敛
            Execution rec03ActiveReloaded = harness.executionService().findById(session, rec03Active.getId()).orElseThrow();
            harness.executionService().resume(session, rec03Active.getId(), findTaskRun(rec03ActiveReloaded, "hold_gate").getId(), Map.of());
            harness.drainAll();

            Execution rec03QueuedPromoted = harness.executionService().findById(session, rec03Queued.getId()).orElseThrow();
            assertThat(rec03QueuedPromoted.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            harness.executionService().resume(session, rec03Queued.getId(), findTaskRun(rec03QueuedPromoted, "hold_gate").getId(), Map.of());
            harness.drainAll();
            assertThat(harness.executionService().findById(session, rec03Queued.getId()).orElseThrow()
                .getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionRepository().countActiveForFlow(tenantId, "rec03_queue_flow")).isEqualTo(0);

            harness.assertGlobalInvariants(tenantId, rec01Exec.getId());
            harness.assertGlobalInvariants(tenantId, rec02PauseExec.getId());
            harness.assertGlobalInvariants(tenantId, rec02RetryExec.getId());
            harness.assertGlobalInvariants(tenantId, rec03Active.getId());
            harness.assertGlobalInvariants(tenantId, rec03Queued.getId());
        } finally {
            ScenarioProbeTask.unregister(rec01Probe);
            ScenarioProbeTask.unregister(rec02RetryProbe);
        }
    }

    /**
     * 覆盖 {@code REC-04}、{@code REC-05}、并发 {@code xmin::text} CAS 竞争收敛、
     * {@code task_outputs} 单 SQL 节点轨迹装配与真实 PostgreSQL 核心部分索引存在性核验。
     *
     * @throws Exception 当数据库查询、并发线程或流程操作异常时抛出
     */
    @Test
    void rec04_rec05_concurrentXminCasTerminalImmutabilityNodeTracesAndPgIndexes() throws Exception {
        String tenantId = "t_rec04_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-rec04");

        // 1. REC-04：执行节点失联后，由另一存活节点（独立接入同一 schema 的新 Harness）接管执行未 ACK 任务并推进收敛
        String takeoverProbe = "rec04_takeover_" + StringUtil.newId();
        ScenarioProbeTask.register(takeoverProbe, (idx, nodeCtx, runCtx) -> Map.of("worker", "survivor-" + idx));
        try {
            String takeoverYaml = """
                id: rec04_takeover_flow
                tasks:
                  - id: worker_step
                    type: %s
                    probeKey: "%s"
                outputs:
                  - id: handledBy
                    type: STRING
                    value: "{{ outputs.worker_step.values.worker }}"
                """.formatted(ScenarioProbeTask.class.getName(), takeoverProbe);
            harness.flowService().create(session, takeoverYaml);

            Execution takeoverExec = harness.executionService().create(session, "rec04_takeover_flow", null, Map.of());
            harness.drainAdvanceOnly();
            FlowTaskDispatchEvent unackedTask = harness.pollNextTask().orElseThrow();
            // 模拟原工作节点在执行前失联，由另一存活节点接入同一 PG schema 接管消费该任务
            try (RealPostgresFlowScenarioHarness survivorNode = RealPostgresFlowScenarioHarness.openExistingSchema(
                harness.schemaName(),
                harness.clock().nowMillis()
            )) {
                survivorNode.enqueueTask(unackedTask);
                survivorNode.drainAll();
                Execution finished = survivorNode.executionService().findById(session, takeoverExec.getId()).orElseThrow();
                assertThat(finished.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
                assertThat(survivorNode.executionService().getOutputs(session, takeoverExec.getId()))
                    .containsEntry("handledBy", "survivor-1");
                survivorNode.assertGlobalInvariants(tenantId, takeoverExec.getId());
            }

            // 2. REC-05：终态不可变守卫 —— 重启后投递迟到失败结果/延迟信号/重复 kill 全部静默丢弃且终态/endDate/outputs 零变更
            ExecutionEnvelope terminalBefore = harness.executionRepository().loadEnvelope(tenantId, takeoverExec.getId()).orElseThrow();
            String workerTaskRunId = findTaskRun(terminalBefore.execution(), "worker_step").getId();
            Long originalEndDate = terminalBefore.endDate();
            String originalXmin = terminalBefore.snapshot().xmin();

            harness.restartKeepingSchema();
            harness.enqueueAdvance(FlowAdvanceEvent.taskResult(
                StringUtil.newId(), tenantId, takeoverExec.getId(), workerTaskRunId, 1,
                State.Type.FAILED, Map.of("hack", true), "late failure", harness.clock().nowMillis() + 5_000L
            ));
            harness.enqueueAdvance(FlowAdvanceEvent.delayFired(
                StringUtil.newId(), tenantId, takeoverExec.getId(), workerTaskRunId, "late_delay",
                harness.clock().nowMillis() + 6_000L
            ));
            harness.drainAll();
            Execution idempotentKill = harness.executionService().kill(session, takeoverExec.getId());
            assertThat(idempotentKill.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);

            ExecutionEnvelope terminalAfter = harness.executionRepository().loadEnvelope(tenantId, takeoverExec.getId()).orElseThrow();
            assertThat(terminalAfter.execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(terminalAfter.endDate()).isEqualTo(originalEndDate);
            assertThat(terminalAfter.snapshot().xmin()).isEqualTo(originalXmin);
            assertThat(harness.executionService().getOutputs(session, takeoverExec.getId()))
                .containsEntry("handledBy", "survivor-1");
        } finally {
            ScenarioProbeTask.unregister(takeoverProbe);
        }

        // 3. 并发 xmin::text CAS 竞争收敛：多线程同时对同一暂停实例发起 1 次 resume 与 3 次并发控制（重复 resume + kill）
        String raceYaml = """
            id: cas_race_flow
            tasks:
              - id: p_race
                type: org.flow.plugin.core.flow.Pause
              - id: after_race
                type: org.flow.plugin.core.debug.Return
                format: "race-ok"
            """;
        harness.flowService().create(session, raceYaml);
        Execution raceExec = harness.executionService().create(session, "cas_race_flow", null, Map.of());
        harness.drainAll();
        Execution racePaused = harness.executionService().findById(session, raceExec.getId()).orElseThrow();
        String racePauseRunId = findTaskRun(racePaused, "p_race").getId();

        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        AtomicInteger resumeSuccesses = new AtomicInteger(0);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    try {
                        harness.executionService().resume(session, raceExec.getId(), racePauseRunId, Map.of());
                        resumeSuccesses.incrementAndGet();
                    } catch (IllegalStateException ignored) {
                        // 并发重复恢复或已被 kill 时的预期同步拒绝
                    }
                    return null;
                }));
            }
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                harness.executionService().kill(session, raceExec.getId());
                return null;
            }));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        harness.drainAll();

        // 无论竞态胜者是谁，resume 最多成功 1 次且最终收敛至单一合法终态（SUCCESS 或 KILLED），绝无死锁与脏写
        assertThat(resumeSuccesses.get()).isLessThanOrEqualTo(1);
        Execution raceFinal = harness.executionService().findById(session, raceExec.getId()).orElseThrow();
        assertThat(raceFinal.getState().getCurrent()).isIn(State.Type.SUCCESS, State.Type.KILLED);
        harness.assertGlobalInvariants(tenantId, raceExec.getId());

        // 4. 验证 task_outputs 多步含重试轨迹装配（单 SQL 读取最新尝试）
        String traceProbe = "trace_probe_" + StringUtil.newId();
        ScenarioProbeTask.register(traceProbe, (idx, nodeCtx, runCtx) -> {
            if (idx == 1) {
                throw FlowNodeException.retryable("RETRY_ME", "first-attempt-err");
            }
            return Map.of("stepOut", "ok-attempt-2");
        });
        try {
            String traceYaml = """
                id: trace_assembly_flow
                tasks:
                  - id: t_first
                    type: org.flow.plugin.core.debug.Return
                    format: "first"
                  - id: t_retry
                    type: %s
                    probeKey: "%s"
                    retry:
                      type: constant
                      maxAttempts: 2
                      interval: PT1S
                """.formatted(ScenarioProbeTask.class.getName(), traceProbe);
            harness.flowService().create(session, traceYaml);
            Execution traceExec = harness.executionService().create(session, "trace_assembly_flow", null, Map.of());
            harness.drainAll();
            harness.advanceClockAndFireDueDelays(1_500L);

            List<NodeTrace> traces = harness.executionService().findNodeTraces(session, traceExec.getId());
            assertThat(traces).hasSize(2);
            assertThat(traces.get(0).taskId()).isEqualTo("t_first");
            assertThat(traces.get(0).state()).isEqualTo(State.Type.SUCCESS);
            assertThat(traces.get(0).outputs()).containsEntry("value", "first");
            assertThat(traces.get(0).durationMillis()).isNotNull().isGreaterThanOrEqualTo(0L);

            assertThat(traces.get(1).taskId()).isEqualTo("t_retry");
            assertThat(traces.get(1).state()).isEqualTo(State.Type.SUCCESS);
            assertThat(traces.get(1).attempt()).isEqualTo(2);
            assertThat(traces.get(1).outputs()).containsEntry("invocation", 2);
            harness.assertGlobalInvariants(tenantId, traceExec.getId());
        } finally {
            ScenarioProbeTask.unregister(traceProbe);
        }

        // 5. 核验真实 PostgreSQL 17 当前 schema 中 executions 核心部分索引与 fillfactor=75 存在
        try (Connection connection = DelegatingDataSource.unwrapDataSource(harness.dataSource()).getConnection()) {
            DSLContext sql = DSL.using(connection, SQLDialect.POSTGRES);
            Set<String> execIndexes = sql.fetch(
                "SELECT indexname FROM pg_indexes WHERE schemaname = ? AND tablename = 'executions'",
                harness.schemaName()
            ).stream().map(row -> row.get(0, String.class)).collect(Collectors.toSet());

            assertThat(execIndexes).contains(
                "executions_pkey",
                "uq_executions_tenant_id",
                "idx_executions_active_for_flow",
                "idx_executions_queued_for_flow",
                "idx_executions_parent",
                "idx_executions_pending_actions",
                "idx_executions_tenant_flow_start",
                "idx_executions_end_date"
            );

            String relOptions = sql.fetchSingle("""
                SELECT COALESCE(array_to_string(c.reloptions, ','), '')
                FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = ? AND c.relname = 'executions'
                """, harness.schemaName()).get(0, String.class);
            assertThat(relOptions).contains("fillfactor=75");
        }
    }

    /**
     * 在执行快照中查找指定步骤标识对应的 {@link TaskRun}。
     *
     * @param execution 执行快照
     * @param taskId 步骤标识
     * @return 匹配的 {@link TaskRun}
     */
    private static TaskRun findTaskRun(Execution execution, String taskId) {
        return execution.getTaskRunList().stream()
            .filter(run -> taskId.equals(run.getTaskId()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("Missing taskRun for taskId=" + taskId));
    }
}
