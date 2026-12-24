package org.flow.core.scenarios;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.flow.core.models.Label;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.State;
import org.flow.core.runtime.events.DelayRequest;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.scenarios.RealPostgresFlowScenarioHarness.HostSession;
import org.flow.core.scenarios.RealPostgresFlowScenarioHarness.ScenarioProbeTask;
import org.flow.core.utils.ListUtils;
import org.flow.plugin.api.exceptions.FlowNodeException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.paas.common.util.StringUtil;

import jakarta.validation.ConstraintViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 PostgreSQL 17 持久化场景测试（域 C 单原语控制流核心行为 与 域 D 流程编排正交排列组合全矩阵）：
 * 完整覆盖 {@code CTL-01} ~ {@code CTL-35}、{@code CMB-01} ~ {@code CMB-37}。
 */
class FlowControlAndCombinationScenarioTest {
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
     * 覆盖 {@code CTL-01} ~ {@code CTL-07}：
     * 验证 {@code Sequential}、{@code If}（真分支/假分支/无假分支）、{@code Switch}（命中/默认/无默认无匹配）、
     * {@code SetVariables}/{@code UnsetVariables}/{@code Labels}/{@code Assert}/{@code Return}/{@code OutputValues}/
     * {@code Log}/{@code AllowFailure}/{@code WorkingDirectory}，以及外部 {@link ScenarioProbeTask} 准确读取
     * 内联步骤输出（{@code Return}、{@code OutputValues}、{@code Pause.onResume} 与 {@code resumed.by}）。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void ctl01ToCtl07_basicFlowPrimitivesInlineOutputsAndExternalProbeConsumption() throws Exception {
        String tenantId = "t_ctl01_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "approver-alice");
        String probeKey = "probe_ctl01_" + StringUtil.newId();
        String wdProbeKey = "probe_wd_" + StringUtil.newId();
        List<String> orderLog = new CopyOnWriteArrayList<>();
        AtomicReference<Map<String, Object>> capturedFromInline = new AtomicReference<>();

        ScenarioProbeTask.register(probeKey, (invocation, nodeContext, runContext) -> {
            orderLog.add("external_probe");
            Map<String, Object> captured = new LinkedHashMap<>();
            captured.put("retVal", runContext.render("{{ outputs.inline_ret.value }}"));
            captured.put("ovName", runContext.render("{{ outputs.inline_ov.values.project }}"));
            captured.put("ovCount", runContext.render("{{ outputs.inline_ov.values.count }}"));
            captured.put("pauseDecision", runContext.render("{{ outputs.gate_pause.onResume.decision }}"));
            captured.put("resumedBy", runContext.render("{{ outputs.gate_pause.resumed.by }}"));
            captured.put("varKept", runContext.render("{{ vars.kept }}"));
            captured.put("varRemoved", runContext.render("{{ vars.temp ?? 'REMOVED' }}"));
            capturedFromInline.set(captured);
            return captured;
        });
        ScenarioProbeTask.register(wdProbeKey, (invocation, nodeContext, runContext) -> {
            orderLog.add("wd_step_" + invocation);
            return Map.of("wdStep", invocation);
        });

        try {
            String yaml = """
                id: basic_primitives_flow
                inputs:
                  - id: take_then
                    type: BOOL
                    defaults: true
                  - id: switch_key
                    type: STRING
                    defaults: "ALPHA"
                  - id: trigger_else_empty
                    type: BOOL
                    defaults: false
                variables:
                  kept: "initial"
                  temp: "ephemeral"
                tasks:
                  - id: seq_container
                    type: org.flow.plugin.core.flow.Sequential
                    tasks:
                      - id: set_vars
                        type: org.flow.plugin.core.execution.SetVariables
                        variables:
                          kept: "updated-by-seq"
                          extra: "v1"
                      - id: unset_vars
                        type: org.flow.plugin.core.execution.UnsetVariables
                        variables:
                          - temp
                      - id: set_labels
                        type: org.flow.plugin.core.execution.Labels
                        labels:
                          env: "scenario"
                          stage: "ctl"
                      - id: check_assert
                        type: org.flow.plugin.core.execution.Assert
                        conditions:
                          - "{{ vars.kept == 'updated-by-seq' }}"
                      - id: inline_ret
                        type: org.flow.plugin.core.debug.Return
                        format: "ret-{{ vars.kept }}"
                      - id: inline_ov
                        type: org.flow.plugin.core.output.OutputValues
                        values:
                          project: "flow-v3"
                          count: 42
                      - id: inline_log
                        type: org.flow.plugin.core.log.Log
                        message: "Inline output ready: {{ outputs.inline_ret.value }}"
                  - id: if_with_else
                    type: org.flow.plugin.core.flow.If
                    condition: "{{ inputs.take_then }}"
                    then:
                      - id: then_step
                        type: org.flow.plugin.core.debug.Return
                        format: "hit-then"
                    else:
                      - id: else_step
                        type: org.flow.plugin.core.debug.Return
                        format: "hit-else"
                  - id: if_no_else
                    type: org.flow.plugin.core.flow.If
                    condition: "{{ inputs.trigger_else_empty }}"
                    then:
                      - id: never_run_then
                        type: org.flow.plugin.core.debug.Return
                        format: "never"
                  - id: switch_with_default
                    type: org.flow.plugin.core.flow.Switch
                    value: "{{ inputs.switch_key }}"
                    cases:
                      ALPHA:
                        - id: case_alpha
                          type: org.flow.plugin.core.debug.Return
                          format: "sw-alpha"
                      BETA:
                        - id: case_beta
                          type: org.flow.plugin.core.debug.Return
                          format: "sw-beta"
                    defaults:
                      - id: case_default
                        type: org.flow.plugin.core.debug.Return
                        format: "sw-default"
                  - id: switch_no_default
                    type: org.flow.plugin.core.flow.Switch
                    value: "UNMATCHED_KEY"
                    cases:
                      ONLY_ONE:
                        - id: only_one_step
                          type: org.flow.plugin.core.debug.Return
                          format: "only-one"
                  - id: allow_fail_block
                    type: org.flow.plugin.core.flow.AllowFailure
                    allowWarning: true
                    tasks:
                      - id: inner_fail_absorbed
                        type: org.flow.plugin.core.execution.Fail
                        errorMessage: "expected-absorbed"
                  - id: wd_block
                    type: org.flow.plugin.core.flow.WorkingDirectory
                    tasks:
                      - id: wd_task_1
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                      - id: wd_task_2
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                  - id: gate_pause
                    type: org.flow.plugin.core.flow.Pause
                    onResume:
                      - id: decision
                        type: STRING
                  - id: external_reader
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                outputs:
                  - id: final_ret
                    type: STRING
                    value: "{{ outputs.external_reader.values.retVal }}"
                  - id: final_decision
                    type: STRING
                    value: "{{ outputs.external_reader.values.pauseDecision }}"
                  - id: final_actor
                    type: STRING
                    value: "{{ outputs.external_reader.values.resumedBy }}"
                """.formatted(wdProbeKey, wdProbeKey, probeKey);

            harness.flowService().create(session, yaml);

            // 路径 1：take_then=true, switch_key=ALPHA -> CTL-01/02/04/05/07 + WorkingDirectory + AllowFailure + 外部读内联输出
            Execution exec1 = harness.executionService().create(
                session,
                "basic_primitives_flow",
                null,
                Map.of("take_then", true, "switch_key", "ALPHA", "trigger_else_empty", false)
            );
            harness.drainAll();

            Execution paused1 = requireExecution(session, exec1.getId());
            assertThat(paused1.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            TaskRun pauseRun1 = findSingleTaskRun(paused1, "gate_pause");
            harness.executionService().resume(session, exec1.getId(), pauseRun1.getId(), Map.of("decision", "APPROVED"));
            harness.drainAll();

            Execution done1 = requireExecution(session, exec1.getId());
            assertThat(done1.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(taskIds(done1)).contains("then_step", "case_alpha", "wd_task_1", "wd_task_2", "external_reader");
            assertThat(taskIds(done1)).doesNotContain("else_step", "never_run_then", "case_beta", "case_default", "only_one_step");
            assertThat(done1.getLabels()).extracting(Label::key, Label::value)
                .contains(org.assertj.core.groups.Tuple.tuple("env", "scenario"), org.assertj.core.groups.Tuple.tuple("stage", "ctl"));
            assertThat(orderLog).containsExactly("wd_step_1", "wd_step_2", "external_probe");
            assertThat(capturedFromInline.get())
                .containsEntry("retVal", "ret-updated-by-seq")
                .containsEntry("ovName", "flow-v3")
                .containsEntry("ovCount", "42")
                .containsEntry("pauseDecision", "APPROVED")
                .containsEntry("resumedBy", "approver-alice")
                .containsEntry("varKept", "updated-by-seq")
                .containsEntry("varRemoved", "REMOVED");
            assertThat(harness.executionService().getOutputs(session, exec1.getId()))
                .containsEntry("final_ret", "ret-updated-by-seq")
                .containsEntry("final_decision", "APPROVED")
                .containsEntry("final_actor", "approver-alice");
            harness.assertGlobalInvariants(tenantId, exec1.getId());

            // 路径 2：take_then=false, switch_key=OTHER -> CTL-03（走 else）与 CTL-06（走 defaults）
            Execution exec2 = harness.executionService().create(
                session,
                "basic_primitives_flow",
                null,
                Map.of("take_then", false, "switch_key", "UNKNOWN_KEY", "trigger_else_empty", false)
            );
            harness.drainAll();
            Execution paused2 = requireExecution(session, exec2.getId());
            TaskRun pauseRun2 = findSingleTaskRun(paused2, "gate_pause");
            harness.executionService().resume(session, exec2.getId(), pauseRun2.getId(), Map.of("decision", "OK-ELSE"));
            harness.drainAll();

            Execution done2 = requireExecution(session, exec2.getId());
            assertThat(done2.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(taskIds(done2)).contains("else_step", "case_default");
            assertThat(taskIds(done2)).doesNotContain("then_step", "case_alpha", "case_beta");
            harness.assertGlobalInvariants(tenantId, exec2.getId());
        } finally {
            ScenarioProbeTask.unregister(probeKey);
            ScenarioProbeTask.unregister(wdProbeKey);
        }
    }

    /**
     * 覆盖 {@code CTL-08}、{@code CTL-09}、{@code CTL-10}、{@code CTL-11}：
     * 验证 {@code Parallel} 不限并发与上限并发（{@code concurrent: 2}）、
     * {@code Dag} 多起点菱形汇聚与上限并发（{@code concurrent: 2}）的精确派发时序与并发槽位约束。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void ctl08ToCtl11_parallelAndDagConcurrencyLimitsAndDiamondTopology() throws Exception {
        String tenantId = "t_ctl08_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-par");
        String unlimitedProbe = "p_unlim_" + StringUtil.newId();
        String cappedProbe = "p_cap_" + StringUtil.newId();
        String dagProbe = "p_dag_" + StringUtil.newId();
        List<String> dagOrder = new CopyOnWriteArrayList<>();

        ScenarioProbeTask.register(unlimitedProbe, (inv, ctx, rc) -> Map.of("idx", inv));
        ScenarioProbeTask.register(cappedProbe, (inv, ctx, rc) -> Map.of("idx", inv));
        ScenarioProbeTask.register(dagProbe, (inv, ctx, rc) -> {
            String tid = rc.render("{{ task.id }}");
            dagOrder.add(tid);
            return Map.of("done", tid);
        });

        try {
            // CTL-08: Parallel 不限并发，4 分支同时派发，全结束后才触发 join_after
            String unlimitedYaml = """
                id: par_unlimited
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: b1
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                      - id: b2
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                      - id: b3
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                      - id: b4
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                  - id: join_after
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(unlimitedProbe, unlimitedProbe, unlimitedProbe, unlimitedProbe, unlimitedProbe);
            harness.flowService().create(session, unlimitedYaml);
            Execution execUnlim = harness.executionService().create(session, "par_unlimited", null, Map.of());
            harness.drainAdvanceOnly();
            assertThat(harness.pendingTaskCount()).isEqualTo(4);
            // 仅执行前 3 个，汇聚步骤不得提前启动
            for (int i = 0; i < 3; i++) {
                FlowTaskDispatchEvent taskEvt = harness.pollNextTask().orElseThrow();
                harness.taskRunner().execute(taskEvt);
                harness.drainAdvanceOnly();
            }
            assertThat(taskIds(requireExecution(session, execUnlim.getId()))).doesNotContain("join_after");
            harness.drainAll();
            Execution doneUnlim = requireExecution(session, execUnlim.getId());
            assertThat(doneUnlim.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(taskIds(doneUnlim)).contains("join_after");
            harness.assertGlobalInvariants(tenantId, execUnlim.getId());

            // CTL-09: Parallel concurrent=2，4 分支任意时刻在途不超过 2
            String cappedYaml = unlimitedYaml
                .replace("id: par_unlimited", "id: par_capped")
                .replace("type: org.flow.plugin.core.flow.Parallel", "type: org.flow.plugin.core.flow.Parallel\n    concurrent: 2")
                .replace(unlimitedProbe, cappedProbe);
            harness.flowService().create(session, cappedYaml);
            Execution execCap = harness.executionService().create(session, "par_capped", null, Map.of());
            harness.drainAdvanceOnly();
            assertThat(harness.pendingTaskCount()).isEqualTo(2);
            int maxObservedInFlight = harness.pendingTaskCount();
            while (harness.pendingTaskCount() > 0 || harness.pendingAdvanceCount() > 0) {
                Optional<FlowTaskDispatchEvent> next = harness.pollNextTask();
                if (next.isPresent()) {
                    harness.taskRunner().execute(next.get());
                }
                harness.drainAdvanceOnly();
                maxObservedInFlight = Math.max(maxObservedInFlight, harness.pendingTaskCount());
            }
            assertThat(maxObservedInFlight).isLessThanOrEqualTo(2);
            assertThat(requireExecution(session, execCap.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, execCap.getId());

            // CTL-10 & CTL-11: Dag 多起点 + 菱形汇聚 + concurrent=2
            String dagYaml = """
                id: dag_diamond
                tasks:
                  - id: dag
                    type: org.flow.plugin.core.flow.Dag
                    concurrent: 2
                    tasks:
                      - task:
                          id: root_a
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                      - task:
                          id: root_b
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                      - task:
                          id: root_c
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                      - task:
                          id: mid_left
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                        dependsOn: [root_a]
                      - task:
                          id: mid_right
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                        dependsOn: [root_a, root_b]
                      - task:
                          id: sink
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                        dependsOn: [mid_left, mid_right, root_c]
                """.formatted(dagProbe, dagProbe, dagProbe, dagProbe, dagProbe, dagProbe);
            harness.flowService().create(session, dagYaml);
            Execution execDag = harness.executionService().create(session, "dag_diamond", null, Map.of());
            harness.drainAdvanceOnly();
            // 3 个就绪起点受 concurrent=2 限制仅派发 2 个
            assertThat(harness.pendingTaskCount()).isEqualTo(2);
            int maxDagInFlight = harness.pendingTaskCount();
            while (harness.pendingTaskCount() > 0 || harness.pendingAdvanceCount() > 0) {
                Optional<FlowTaskDispatchEvent> next = harness.pollNextTask();
                if (next.isPresent()) {
                    harness.taskRunner().execute(next.get());
                }
                harness.drainAdvanceOnly();
                maxDagInFlight = Math.max(maxDagInFlight, harness.pendingTaskCount());
            }
            assertThat(maxDagInFlight).isLessThanOrEqualTo(2);
            assertThat(requireExecution(session, execDag.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(dagOrder).hasSize(6);
            assertThat(dagOrder.indexOf("root_a")).isLessThan(dagOrder.indexOf("mid_left"));
            assertThat(dagOrder.indexOf("root_a")).isLessThan(dagOrder.indexOf("mid_right"));
            assertThat(dagOrder.indexOf("root_b")).isLessThan(dagOrder.indexOf("mid_right"));
            assertThat(dagOrder.indexOf("mid_left")).isLessThan(dagOrder.indexOf("sink"));
            assertThat(dagOrder.indexOf("mid_right")).isLessThan(dagOrder.indexOf("sink"));
            assertThat(dagOrder.indexOf("root_c")).isLessThan(dagOrder.indexOf("sink"));
            harness.assertGlobalInvariants(tenantId, execDag.getId());
        } finally {
            ScenarioProbeTask.unregister(unlimitedProbe);
            ScenarioProbeTask.unregister(cappedProbe);
            ScenarioProbeTask.unregister(dagProbe);
        }
    }

    /**
     * 覆盖 {@code CMB-04}、{@code CMB-05}、{@code CMB-06}、{@code CMB-07}、{@code CMB-25}、{@code CMB-26}：
     * 完整实证 {@code Parallel} 与 {@code Dag} 在默认 {@code CONTINUE}、显式 {@code CANCEL}、显式 {@code FAIL}
     * 三种 {@code onChildFailure} 策略下对暂停中兄弟、运行中兄弟与下游阻断、{@code errors}/{@code finally} 收敛的真实行为。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void cmb04ToCmb07_cmb25_cmb26_parallelAndDagFailureStrategiesMatrix() throws Exception {
        String tenantId = "t_cmb04_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-fail-pol");
        String slowProbe = "p_slow_" + StringUtil.newId();
        String failProbe = "p_fail_" + StringUtil.newId();
        String cleanupProbe = "p_clean_" + StringUtil.newId();
        List<String> trace = new CopyOnWriteArrayList<>();

        ScenarioProbeTask.register(slowProbe, (inv, ctx, rc) -> {
            trace.add("slow:" + rc.render("{{ task.id }}"));
            return Map.of("ok", true);
        });
        ScenarioProbeTask.register(failProbe, (inv, ctx, rc) -> {
            trace.add("fail:" + rc.render("{{ task.id }}"));
            throw FlowNodeException.permanent("BOOM", "branch failure");
        });
        ScenarioProbeTask.register(cleanupProbe, (inv, ctx, rc) -> {
            String tid = rc.render("{{ task.id }}");
            trace.add("cleanup:" + tid);
            return Map.of("cleaned", tid);
        });

        try {
            // CMB-04: Parallel 默认 CONTINUE + 兄弟 A 处于 PAUSED + 兄弟 B 失败
            String parContinuePauseYaml = """
                id: par_continue_pause
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: branch_pause
                        type: org.flow.plugin.core.flow.Sequential
                        tasks:
                          - id: p_wait
                            type: org.flow.plugin.core.flow.Pause
                          - id: after_p_wait
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                      - id: branch_fail
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                    errors:
                      - id: par_err
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                    finally:
                      - id: par_fin
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                  - id: normal_downstream
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(slowProbe, failProbe, cleanupProbe, cleanupProbe, slowProbe);
            harness.flowService().create(session, parContinuePauseYaml);
            Execution exec04 = harness.executionService().create(session, "par_continue_pause", null, Map.of());
            harness.drainAll();

            // B 已失败，A 仍保持 PAUSED 且可被恢复
            Execution mid04 = requireExecution(session, exec04.getId());
            assertThat(mid04.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            assertThat(findSingleTaskRun(mid04, "branch_fail").getState().getCurrent()).isEqualTo(State.Type.FAILED);
            TaskRun pWaitRun = findSingleTaskRun(mid04, "p_wait");
            assertThat(pWaitRun.getState().getCurrent()).isEqualTo(State.Type.PAUSED);

            harness.executionService().resume(session, exec04.getId(), pWaitRun.getId(), Map.of());
            harness.drainAll();
            Execution done04 = requireExecution(session, exec04.getId());
            assertThat(done04.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(findSingleTaskRun(done04, "after_p_wait").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(done04, "par_err").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(done04, "par_fin").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(taskIds(done04)).doesNotContain("normal_downstream");
            assertThat(trace.indexOf("slow:after_p_wait")).isLessThan(trace.indexOf("cleanup:par_err"));
            assertThat(trace.indexOf("cleanup:par_err")).isLessThan(trace.indexOf("cleanup:par_fin"));
            harness.assertGlobalInvariants(tenantId, exec04.getId());

            // CMB-05: Parallel 默认 CONTINUE + 兄弟 A 运行中 + 兄弟 B 先失败
            trace.clear();
            String parContinueRunningYaml = """
                id: par_continue_running
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: sibling_running
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                      - id: sibling_failing
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                    errors:
                      - id: par_err_5
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                    finally:
                      - id: par_fin_5
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                  - id: downstream_5
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(slowProbe, failProbe, cleanupProbe, cleanupProbe, slowProbe);
            harness.flowService().create(session, parContinueRunningYaml);
            Execution exec05 = harness.executionService().create(session, "par_continue_running", null, Map.of());
            harness.drainAdvanceOnly();
            // 先让 sibling_failing 执行并失败，保持 sibling_running 仍在队列中
            FlowTaskDispatchEvent t1 = harness.pollNextTask().orElseThrow();
            FlowTaskDispatchEvent t2 = harness.pollNextTask().orElseThrow();
            FlowTaskDispatchEvent failEvt = "sibling_failing".equals(t1.taskId()) ? t1 : t2;
            FlowTaskDispatchEvent slowEvt = "sibling_running".equals(t1.taskId()) ? t1 : t2;
            harness.taskRunner().execute(failEvt);
            harness.drainAdvanceOnly();
            // 此时 sibling_running 尚未结束，errors 不得提前启动
            assertThat(taskIds(requireExecution(session, exec05.getId()))).doesNotContain("par_err_5");
            // 放行 sibling_running
            harness.enqueueTask(slowEvt);
            harness.drainAll();
            Execution done05 = requireExecution(session, exec05.getId());
            assertThat(done05.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(findSingleTaskRun(done05, "sibling_running").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(done05, "par_err_5").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(done05, "par_fin_5").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(taskIds(done05)).doesNotContain("downstream_5");
            harness.assertGlobalInvariants(tenantId, exec05.getId());

            // CMB-06 (CANCEL) & CMB-07 (FAIL): 显式立即中断 PAUSED 与在途兄弟
            for (String policy : List.of("CANCEL", "FAIL")) {
                State.Type expectedSiblingState = "CANCEL".equals(policy) ? State.Type.CANCELLED : State.Type.FAILED;
                String flowId = "par_policy_" + policy.toLowerCase();
                String policyYaml = """
                    id: %s
                    tasks:
                      - id: par
                        type: org.flow.plugin.core.flow.Parallel
                        onChildFailure: %s
                        tasks:
                          - id: p_sibling
                            type: org.flow.plugin.core.flow.Pause
                          - id: run_sibling
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                          - id: fail_sibling
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                        errors:
                          - id: policy_err
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                        finally:
                          - id: policy_fin
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                      - id: skipped_down
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                    """.formatted(flowId, policy, slowProbe, failProbe, cleanupProbe, cleanupProbe, slowProbe);
                harness.flowService().create(session, policyYaml);
                Execution execPol = harness.executionService().create(session, flowId, null, Map.of());
                harness.drainAdvanceOnly();
                // 取出 fail_sibling 与 run_sibling，先让 fail_sibling 失败
                FlowTaskDispatchEvent d1 = harness.pollNextTask().orElseThrow();
                FlowTaskDispatchEvent d2 = harness.pollNextTask().orElseThrow();
                FlowTaskDispatchEvent fEvt = "fail_sibling".equals(d1.taskId()) ? d1 : d2;
                FlowTaskDispatchEvent rEvt = "run_sibling".equals(d1.taskId()) ? d1 : d2;
                harness.taskRunner().execute(fEvt);
                // 再把 run_sibling 放回队列让控制流与终止机制收敛
                harness.enqueueTask(rEvt);
                harness.drainAll();

                Execution donePol = requireExecution(session, execPol.getId());
                assertThat(donePol.getState().getCurrent()).isEqualTo(State.Type.FAILED);
                assertThat(findSingleTaskRun(donePol, "p_sibling").getState().getCurrent()).isEqualTo(expectedSiblingState);
                assertThat(findSingleTaskRun(donePol, "run_sibling").getState().getCurrent()).isEqualTo(expectedSiblingState);
                assertThat(findSingleTaskRun(donePol, "policy_err").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
                assertThat(findSingleTaskRun(donePol, "policy_fin").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
                assertThat(taskIds(donePol)).doesNotContain("skipped_down");
                harness.assertGlobalInvariants(tenantId, execPol.getId());
            }

            // CMB-25: Dag 默认 CONTINUE（仅阻断依赖失败节点下游，独立分支仍成功）
            String dagContinueYaml = """
                id: dag_continue_policy
                tasks:
                  - id: dag
                    type: org.flow.plugin.core.flow.Dag
                    tasks:
                      - task:
                          id: path_a_fail
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                      - task:
                          id: path_a_down
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                        dependsOn: [path_a_fail]
                      - task:
                          id: path_b_ok
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                      - task:
                          id: path_b_down
                          type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                          probeKey: "%s"
                        dependsOn: [path_b_ok]
                    errors:
                      - id: dag_err
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                    finally:
                      - id: dag_fin
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                """.formatted(failProbe, slowProbe, slowProbe, slowProbe, cleanupProbe, cleanupProbe);
            harness.flowService().create(session, dagContinueYaml);
            Execution execDag25 = harness.executionService().create(session, "dag_continue_policy", null, Map.of());
            harness.drainAll();
            Execution doneDag25 = requireExecution(session, execDag25.getId());
            assertThat(doneDag25.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(taskIds(doneDag25)).doesNotContain("path_a_down");
            assertThat(findSingleTaskRun(doneDag25, "path_b_ok").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(doneDag25, "path_b_down").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(doneDag25, "dag_err").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(doneDag25, "dag_fin").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, execDag25.getId());

            // CMB-26: Dag 显式 CANCEL 与 FAIL（立即中断暂停中的独立路径 B）
            for (String policy : List.of("CANCEL", "FAIL")) {
                State.Type expectedState = "CANCEL".equals(policy) ? State.Type.CANCELLED : State.Type.FAILED;
                String dagId = "dag_policy_" + policy.toLowerCase();
                String dagPolicyYaml = """
                    id: %s
                    tasks:
                      - id: dag
                        type: org.flow.plugin.core.flow.Dag
                        onChildFailure: %s
                        tasks:
                          - task:
                              id: dag_a_fail
                              type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                              probeKey: "%s"
                          - task:
                              id: dag_a_blocked
                              type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                              probeKey: "%s"
                            dependsOn: [dag_a_fail]
                          - task:
                              id: dag_b_pause
                              type: org.flow.plugin.core.flow.Pause
                        errors:
                          - id: dag_pol_err
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                        finally:
                          - id: dag_pol_fin
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                    """.formatted(dagId, policy, failProbe, slowProbe, cleanupProbe, cleanupProbe);
                harness.flowService().create(session, dagPolicyYaml);
                Execution execDag26 = harness.executionService().create(session, dagId, null, Map.of());
                harness.drainAll();
                Execution doneDag26 = requireExecution(session, execDag26.getId());
                assertThat(doneDag26.getState().getCurrent()).isEqualTo(State.Type.FAILED);
                assertThat(taskIds(doneDag26)).doesNotContain("dag_a_blocked");
                assertThat(findSingleTaskRun(doneDag26, "dag_b_pause").getState().getCurrent()).isEqualTo(expectedState);
                assertThat(findSingleTaskRun(doneDag26, "dag_pol_err").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
                assertThat(findSingleTaskRun(doneDag26, "dag_pol_fin").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
                harness.assertGlobalInvariants(tenantId, execDag26.getId());
            }
        } finally {
            ScenarioProbeTask.unregister(slowProbe);
            ScenarioProbeTask.unregister(failProbe);
            ScenarioProbeTask.unregister(cleanupProbe);
        }
    }

    /**
     * 覆盖 {@code CTL-12} ~ {@code CTL-18}：
     * 验证 {@code Loop} 保留重复元素（不隐式去重）、Map 键值迭代、空集合直接成功、
     * {@code concurrencyLimit=1} 严格串行与 {@code concurrencyLimit=2} 并发槽位上限、
     * {@code breakWhen} 中途跳出，以及 {@code transmitFailed=true/false} 两种失败传播模式。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void ctl12ToCtl18_loopDuplicatesMapEmptyConcurrencyBreakWhenAndTransmitFailed() throws Exception {
        String tenantId = "t_ctl12_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-loop");
        String dupProbe = "p_loop_dup_" + StringUtil.newId();
        String serialProbe = "p_loop_ser_" + StringUtil.newId();
        String concProbe = "p_loop_conc_" + StringUtil.newId();
        List<String> dupObserved = new CopyOnWriteArrayList<>();
        List<String> serialObserved = new CopyOnWriteArrayList<>();

        ScenarioProbeTask.register(dupProbe, (inv, ctx, rc) -> {
            String v = rc.render("{{ item.value }}");
            String idx = rc.render("{{ item.index }}");
            dupObserved.add(idx + ":" + v);
            return Map.of("val", v, "idx", idx);
        });
        ScenarioProbeTask.register(serialProbe, (inv, ctx, rc) -> {
            String v = rc.render("{{ item.value }}");
            serialObserved.add(v);
            return Map.of("val", v);
        });
        ScenarioProbeTask.register(concProbe, (inv, ctx, rc) -> Map.of("val", rc.render("{{ item.value }}")));

        try {
            // CTL-12: 重复列表 ["a", "a", "b"] 执行 3 轮绝不去重 + Map 键值对迭代
            String dupAndMapYaml = """
                id: loop_dup_map
                tasks:
                  - id: dup_loop
                    type: org.flow.plugin.core.flow.Loop
                    values: ["a", "a", "b"]
                    concurrencyLimit: 1
                    outputs:
                      - id: val
                        type: STRING
                        value: "{{ outputs.dup_step.values.val }}"
                    tasks:
                      - id: dup_step
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                  - id: map_loop
                    type: org.flow.plugin.core.flow.Loop
                    values:
                      k1: "v1"
                      k2: "v2"
                    concurrencyLimit: 1
                    outputs:
                      - id: pair
                        type: STRING
                        value: "{{ item.key }}={{ item.value }}"
                    tasks:
                      - id: map_ret
                        type: org.flow.plugin.core.debug.Return
                        format: "{{ item.key }}={{ item.value }}"
                outputs:
                  - id: dup_count
                    type: INT
                    value: "{{ outputs.dup_loop.iterationCount }}"
                  - id: map_count
                    type: INT
                    value: "{{ outputs.map_loop.iterationCount }}"
                """.formatted(dupProbe);
            harness.flowService().create(session, dupAndMapYaml);
            Execution exec12 = harness.executionService().create(session, "loop_dup_map", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec12.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(dupObserved).containsExactly("0:a", "1:a", "2:b");
            assertThat(harness.executionService().getOutputs(session, exec12.getId()))
                .containsEntry("dup_count", 3)
                .containsEntry("map_count", 2);
            harness.assertGlobalInvariants(tenantId, exec12.getId());

            // CTL-13: 空集合 -> 零子实例、iterationCount=0、推进下游
            String emptyYaml = """
                id: loop_empty
                tasks:
                  - id: empty_loop
                    type: org.flow.plugin.core.flow.Loop
                    values: []
                    tasks:
                      - id: never_body
                        type: org.flow.plugin.core.debug.Return
                        format: "never"
                  - id: after_empty
                    type: org.flow.plugin.core.debug.Return
                    format: "count={{ outputs.empty_loop.iterationCount }}"
                outputs:
                  - id: msg
                    type: STRING
                    value: "{{ outputs.after_empty.value }}"
                """;
            harness.flowService().create(session, emptyYaml);
            Execution exec13 = harness.executionService().create(session, "loop_empty", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec13.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionRepository().findOpenChildren(tenantId, exec13.getId())).isEmpty();
            assertThat(harness.executionService().getOutputs(session, exec13.getId()))
                .containsEntry("msg", "count=0");
            harness.assertGlobalInvariants(tenantId, exec13.getId());

            // CTL-14: concurrencyLimit=1 严格串行（每次仅 1 个活跃子实例）
            String serialYaml = """
                id: loop_serial
                tasks:
                  - id: ser_loop
                    type: org.flow.plugin.core.flow.Loop
                    values: ["x1", "x2", "x3"]
                    concurrencyLimit: 1
                    tasks:
                      - id: ser_step
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                """.formatted(serialProbe);
            harness.flowService().create(session, serialYaml);
            Execution exec14 = harness.executionService().create(session, "loop_serial", null, Map.of());
            int maxSerialOpen = 0;
            harness.drainAdvanceOnly();
            while (harness.pendingTaskCount() > 0 || harness.pendingAdvanceCount() > 0) {
                int openNow = harness.executionRepository().findOpenChildren(tenantId, exec14.getId()).size();
                maxSerialOpen = Math.max(maxSerialOpen, openNow);
                Optional<FlowTaskDispatchEvent> next = harness.pollNextTask();
                if (next.isPresent()) {
                    harness.taskRunner().execute(next.get());
                }
                harness.drainAdvanceOnly();
            }
            assertThat(maxSerialOpen).isEqualTo(1);
            assertThat(serialObserved).containsExactly("x1", "x2", "x3");
            assertThat(requireExecution(session, exec14.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, exec14.getId());

            // CTL-15: concurrencyLimit=2 并发槽位限制 + 循环输出汇总读取
            String concYaml = """
                id: loop_conc
                tasks:
                  - id: conc_loop
                    type: org.flow.plugin.core.flow.Loop
                    values: ["c1", "c2", "c3", "c4"]
                    concurrencyLimit: 2
                    outputs:
                      - id: out
                        type: STRING
                        value: "done-{{ outputs.conc_step.values.val }}"
                    tasks:
                      - id: conc_step
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                  - id: read_summary
                    type: org.flow.plugin.core.debug.Return
                    format: "{{ outputs.conc_loop.outputs[0].outputs.out }}|{{ outputs.conc_loop.outputs[3].outputs.out }}"
                outputs:
                  - id: summary
                    type: STRING
                    value: "{{ outputs.read_summary.value }}"
                """.formatted(concProbe);
            harness.flowService().create(session, concYaml);
            Execution exec15 = harness.executionService().create(session, "loop_conc", null, Map.of());
            int maxConcOpen = 0;
            harness.drainAdvanceOnly();
            while (harness.pendingTaskCount() > 0 || harness.pendingAdvanceCount() > 0) {
                int openNow = harness.executionRepository().findOpenChildren(tenantId, exec15.getId()).size();
                maxConcOpen = Math.max(maxConcOpen, openNow);
                Optional<FlowTaskDispatchEvent> next = harness.pollNextTask();
                if (next.isPresent()) {
                    harness.taskRunner().execute(next.get());
                }
                harness.drainAdvanceOnly();
            }
            assertThat(maxConcOpen).isEqualTo(2);
            assertThat(requireExecution(session, exec15.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, exec15.getId()))
                .containsEntry("summary", "done-c1|done-c4");
            harness.assertGlobalInvariants(tenantId, exec15.getId());

            // CTL-16: breakWhen 在第 2 轮命中停止派发后续元素
            String breakYaml = """
                id: loop_break
                tasks:
                  - id: brk_loop
                    type: org.flow.plugin.core.flow.Loop
                    values: ["n1", "STOP", "n3", "n4"]
                    concurrencyLimit: 1
                    breakWhen: "{{ item.value == 'STOP' }}"
                    tasks:
                      - id: body
                        type: org.flow.plugin.core.debug.Return
                        format: "{{ item.value }}"
                  - id: after_brk
                    type: org.flow.plugin.core.debug.Return
                    format: "iters={{ outputs.brk_loop.iterationCount }}"
                outputs:
                  - id: result
                    type: STRING
                    value: "{{ outputs.after_brk.value }}"
                """;
            harness.flowService().create(session, breakYaml);
            Execution exec16 = harness.executionService().create(session, "loop_break", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec16.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, exec16.getId()))
                .containsEntry("result", "iters=2");
            harness.assertGlobalInvariants(tenantId, exec16.getId());

            // CTL-17 (transmitFailed=true) & CTL-18 (transmitFailed=false)
            String tfTrueYaml = """
                id: loop_tf_true
                tasks:
                  - id: tf_loop
                    type: org.flow.plugin.core.flow.Loop
                    values: ["ok1", "bad", "ok2"]
                    concurrencyLimit: 1
                    transmitFailed: true
                    tasks:
                      - id: maybe_fail
                        type: org.flow.plugin.core.execution.Fail
                        condition: "{{ item.value == 'bad' }}"
                  - id: after_tf
                    type: org.flow.plugin.core.debug.Return
                    format: "reached"
                """;
            harness.flowService().create(session, tfTrueYaml);
            Execution exec17 = harness.executionService().create(session, "loop_tf_true", null, Map.of());
            harness.drainAll();
            Execution done17 = requireExecution(session, exec17.getId());
            assertThat(done17.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(taskIds(done17)).doesNotContain("after_tf");
            harness.assertGlobalInvariants(tenantId, exec17.getId());

            String tfFalseYaml = tfTrueYaml
                .replace("id: loop_tf_true", "id: loop_tf_false")
                .replace("transmitFailed: true", "transmitFailed: false");
            harness.flowService().create(session, tfFalseYaml);
            Execution exec18 = harness.executionService().create(session, "loop_tf_false", null, Map.of());
            harness.drainAll();
            Execution done18 = requireExecution(session, exec18.getId());
            assertThat(done18.getState().getCurrent()).isIn(State.Type.SUCCESS, State.Type.WARNING);
            assertThat(taskIds(done18)).contains("after_tf");
            harness.assertGlobalInvariants(tenantId, exec18.getId());
        } finally {
            ScenarioProbeTask.unregister(dupProbe);
            ScenarioProbeTask.unregister(serialProbe);
            ScenarioProbeTask.unregister(concProbe);
        }
    }

    /**
     * 覆盖 {@code CMB-16}、{@code CMB-17}、{@code CMB-18}、{@code CMB-19}、{@code CMB-20}：
     * 验证 3 层嵌套 {@code Loop} 祖先上下文穿透与输出回传、{@code Loop × Parallel + If}、
     * {@code Loop × Pause} 串行与并发模式、{@code Loop × Pause} 恢复输入触发 {@code breakWhen}，
     * 以及 {@code Loop × 同步 Subflow} 汇总输出。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void cmb16ToCmb20_nestedLoopsParallelPauseBreakWhenAndSubflow() throws Exception {
        String tenantId = "t_cmb16_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-nested-loop");
        String leafProbe = "p_nest3_" + StringUtil.newId();
        List<String> triples = new CopyOnWriteArrayList<>();

        ScenarioProbeTask.register(leafProbe, (inv, ctx, rc) -> {
            String triple = rc.render("{{ item.parents[0].value }}-{{ item.parent.value }}-{{ item.value }}");
            triples.add(triple);
            return Map.of("triple", triple);
        });

        try {
            // CMB-16: 3 层嵌套 Loop 祖先上下文穿透（2 × 2 × 2 = 8）
            String nested3Yaml = """
                id: loop_3_levels
                tasks:
                  - id: l1
                    type: org.flow.plugin.core.flow.Loop
                    values: ["A", "B"]
                    concurrencyLimit: 1
                    outputs:
                      - id: l2_count
                        type: INT
                        value: "{{ outputs.l2.iterationCount }}"
                    tasks:
                      - id: l2
                        type: org.flow.plugin.core.flow.Loop
                        values: ["1", "2"]
                        concurrencyLimit: 1
                        outputs:
                          - id: l3_count
                            type: INT
                            value: "{{ outputs.l3.iterationCount }}"
                        tasks:
                          - id: l3
                            type: org.flow.plugin.core.flow.Loop
                            values: ["x", "y"]
                            concurrencyLimit: 1
                            tasks:
                              - id: leaf
                                type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                                probeKey: "%s"
                outputs:
                  - id: outer_count
                    type: INT
                    value: "{{ outputs.l1.iterationCount }}"
                """.formatted(leafProbe);
            harness.flowService().create(session, nested3Yaml);
            Execution exec16 = harness.executionService().create(session, "loop_3_levels", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec16.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(triples).containsExactly("A-1-x", "A-1-y", "A-2-x", "A-2-y", "B-1-x", "B-1-y", "B-2-x", "B-2-y");
            assertThat(harness.executionService().getOutputs(session, exec16.getId())).containsEntry("outer_count", 2);
            harness.assertGlobalInvariants(tenantId, exec16.getId());

            // CMB-17: Loop(concurrencyLimit=2) × Parallel + If
            String loopParIfYaml = """
                id: loop_par_if
                tasks:
                  - id: lp
                    type: org.flow.plugin.core.flow.Loop
                    values: ["odd", "even", "odd2"]
                    concurrencyLimit: 2
                    outputs:
                      - id: tag
                        type: STRING
                        value: "{{ outputs.left.value }}:{{ outputs.right_out.value }}"
                    tasks:
                      - id: par_in
                        type: org.flow.plugin.core.flow.Parallel
                        tasks:
                          - id: left
                            type: org.flow.plugin.core.debug.Return
                            format: "L-{{ item.value }}"
                          - id: right_if
                            type: org.flow.plugin.core.flow.If
                            condition: "{{ item.value == 'even' }}"
                            then:
                              - id: r_even
                                type: org.flow.plugin.core.debug.Return
                                format: "EVEN"
                            else:
                              - id: r_odd
                                type: org.flow.plugin.core.debug.Return
                                format: "ODD"
                      - id: right_out
                        type: org.flow.plugin.core.debug.Return
                        format: "{{ outputs.r_even.value ?? outputs.r_odd.value }}"
                outputs:
                  - id: first_tag
                    type: STRING
                    value: "{{ outputs.lp.outputs[0].outputs.tag }}"
                  - id: second_tag
                    type: STRING
                    value: "{{ outputs.lp.outputs[1].outputs.tag }}"
                """;
            harness.flowService().create(session, loopParIfYaml);
            Execution exec17 = harness.executionService().create(session, "loop_par_if", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec17.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, exec17.getId()))
                .containsEntry("first_tag", "L-odd:ODD")
                .containsEntry("second_tag", "L-even:EVEN");
            harness.assertGlobalInvariants(tenantId, exec17.getId());

            // CMB-18: Loop × Pause 并发模式（concurrencyLimit=2，2 轮同时暂停逐一恢复）
            String loopPauseConcYaml = """
                id: loop_pause_conc
                tasks:
                  - id: lp_pause
                    type: org.flow.plugin.core.flow.Loop
                    values: ["p1", "p2", "p3"]
                    concurrencyLimit: 2
                    outputs:
                      - id: note
                        type: STRING
                        value: "{{ item.value }}={{ outputs.iter_pause.onResume.note }}"
                    tasks:
                      - id: iter_pause
                        type: org.flow.plugin.core.flow.Pause
                        onResume:
                          - id: note
                            type: STRING
                outputs:
                  - id: total
                    type: INT
                    value: "{{ outputs.lp_pause.iterationCount }}"
                """;
            harness.flowService().create(session, loopPauseConcYaml);
            Execution exec18 = harness.executionService().create(session, "loop_pause_conc", null, Map.of());
            harness.drainAll();
            List<String> openKids18 = harness.executionRepository().findOpenChildren(tenantId, exec18.getId());
            assertThat(openKids18).hasSize(2);
            // 逐个恢复全部挂起循环子实例，直至外层收敛
            int resumedKids = 0;
            while (!harness.executionRepository().findOpenChildren(tenantId, exec18.getId()).isEmpty()) {
                for (String childId : harness.executionRepository().findOpenChildren(tenantId, exec18.getId())) {
                    Execution childExec = requireExecution(session, childId);
                    if (childExec.getState().getCurrent() == State.Type.PAUSED) {
                        TaskRun pRun = findSingleTaskRun(childExec, "iter_pause");
                        harness.executionService().resume(session, childId, pRun.getId(), Map.of("note", "ok-" + resumedKids));
                        resumedKids++;
                    }
                }
                harness.drainAll();
            }
            assertThat(resumedKids).isEqualTo(3);
            assertThat(requireExecution(session, exec18.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, exec18.getId())).containsEntry("total", 3);
            harness.assertGlobalInvariants(tenantId, exec18.getId());

            // CMB-19: Loop × Pause 恢复输入触发 breakWhen 中途跳出
            String loopPauseBreakYaml = """
                id: loop_pause_break
                tasks:
                  - id: lp_brk
                    type: org.flow.plugin.core.flow.Loop
                    values: ["i1", "i2", "i3"]
                    concurrencyLimit: 1
                    breakWhen: "{{ iteration.outputs.stop == true }}"
                    outputs:
                      - id: stop
                        type: BOOL
                        value: "{{ outputs.p_gate.onResume.stop }}"
                    tasks:
                      - id: p_gate
                        type: org.flow.plugin.core.flow.Pause
                        onResume:
                          - id: stop
                            type: BOOL
                outputs:
                  - id: ran
                    type: INT
                    value: "{{ outputs.lp_brk.iterationCount }}"
                """;
            harness.flowService().create(session, loopPauseBreakYaml);
            Execution exec19 = harness.executionService().create(session, "loop_pause_break", null, Map.of());
            harness.drainAll();
            // 第 1 轮返回 stop=false，第 2 轮返回 stop=true 跳出不再派发第 3 轮
            String kid1 = harness.executionRepository().findOpenChildren(tenantId, exec19.getId()).getFirst();
            harness.executionService().resume(
                session, kid1, findSingleTaskRun(requireExecution(session, kid1), "p_gate").getId(), Map.of("stop", false)
            );
            harness.drainAll();
            String kid2 = harness.executionRepository().findOpenChildren(tenantId, exec19.getId()).getFirst();
            harness.executionService().resume(
                session, kid2, findSingleTaskRun(requireExecution(session, kid2), "p_gate").getId(), Map.of("stop", true)
            );
            harness.drainAll();
            assertThat(requireExecution(session, exec19.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, exec19.getId())).containsEntry("ran", 2);
            harness.assertGlobalInvariants(tenantId, exec19.getId());

            // CMB-20: Loop × 同步 Subflow 汇总输出
            String childSubYaml = """
                id: loop_child_sub
                inputs:
                  - id: elem
                    type: STRING
                tasks:
                  - id: echo
                    type: org.flow.plugin.core.debug.Return
                    format: "sub:{{ inputs.elem }}"
                outputs:
                  - id: echoed
                    type: STRING
                    value: "{{ outputs.echo.value }}"
                """;
            String loopSubYaml = """
                id: loop_with_subflow
                tasks:
                  - id: ls
                    type: org.flow.plugin.core.flow.Loop
                    values: ["m1", "m2"]
                    concurrencyLimit: 1
                    outputs:
                      - id: sub_val
                        type: STRING
                        value: "{{ outputs.call_sub.outputs.echoed }}"
                    tasks:
                      - id: call_sub
                        type: org.flow.plugin.core.flow.Subflow
                        flowId: loop_child_sub
                        wait: true
                        transmitFailed: true
                        inputs:
                          elem: "{{ item.value }}"
                outputs:
                  - id: first_sub
                    type: STRING
                    value: "{{ outputs.ls.outputs[0].outputs.sub_val }}"
                  - id: second_sub
                    type: STRING
                    value: "{{ outputs.ls.outputs[1].outputs.sub_val }}"
                """;
            harness.flowService().create(session, childSubYaml);
            harness.flowService().create(session, loopSubYaml);
            Execution exec20 = harness.executionService().create(session, "loop_with_subflow", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec20.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, exec20.getId()))
                .containsEntry("first_sub", "sub:m1")
                .containsEntry("second_sub", "sub:m2");
            harness.assertGlobalInvariants(tenantId, exec20.getId());
        } finally {
            ScenarioProbeTask.unregister(leafProbe);
        }
    }

    /**
     * 覆盖 {@code CTL-19}、{@code CTL-20}、{@code CTL-21}、{@code CMB-21}、{@code CMB-22}：
     * 验证条件轮询 {@code LoopUntil} 达标退出、最后一轮退出条件求值优先于超限失败、超限失败触发自身
     * {@code errors}/{@code finally}、关闭超限失败正常退出、内嵌 {@code If}/{@code Pause}/{@code Subflow}，
     * 以及 {@code Pause} 导致累计超过 {@code maxDuration} 时的超限收敛行为。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void ctl19ToCtl21_cmb21_cmb22_loopUntilConditionPriorityMaxDurationAndNestedPrimitives() throws Exception {
        String tenantId = "t_ctl19_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-loop-until");
        String pollProbe = "p_lu_" + StringUtil.newId();
        String cleanupProbe = "p_lu_clean_" + StringUtil.newId();
        List<String> cleanupHits = new CopyOnWriteArrayList<>();

        ScenarioProbeTask.register(pollProbe, (inv, ctx, rc) -> Map.of("count", inv));
        ScenarioProbeTask.register(cleanupProbe, (inv, ctx, rc) -> {
            cleanupHits.add(rc.render("{{ task.id }}"));
            return Map.of("ok", true);
        });

        try {
            // CTL-19 & CTL-20（最后一轮退出条件求值优先于 maxIterations 超限失败）
            String hitOnMaxYaml = """
                id: lu_hit_on_max
                tasks:
                  - id: lu
                    type: org.flow.plugin.core.flow.LoopUntil
                    condition: "{{ outputs.probe.values.count == 3 }}"
                    failOnMaxReached: true
                    checkFrequency:
                      interval: PT5S
                      maxIterations: 3
                    tasks:
                      - id: probe
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                  - id: after_lu
                    type: org.flow.plugin.core.debug.Return
                    format: "iters={{ outputs.lu.iterationCount }}"
                outputs:
                  - id: result
                    type: STRING
                    value: "{{ outputs.after_lu.value }}"
                """.formatted(pollProbe);
            harness.flowService().create(session, hitOnMaxYaml);
            Execution exec19 = harness.executionService().create(session, "lu_hit_on_max", null, Map.of());
            harness.drainAll();
            // 推进 2 次 5s 轮询间隔到达第 3 轮：刚好满足 condition 且命中 maxIterations=3 -> 优先 SUCCESS
            harness.advanceClockAndFireDueDelays(5_000L);
            harness.advanceClockAndFireDueDelays(5_000L);
            Execution done19 = requireExecution(session, exec19.getId());
            assertThat(done19.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, exec19.getId())).containsEntry("result", "iters=3");
            harness.assertGlobalInvariants(tenantId, exec19.getId());

            // CTL-20（超限失败走自身 errors -> finally 并阻断下游）
            String exceedFailYaml = """
                id: lu_exceed_fail
                tasks:
                  - id: lu
                    type: org.flow.plugin.core.flow.LoopUntil
                    condition: "{{ false }}"
                    failOnMaxReached: true
                    checkFrequency:
                      interval: PT2S
                      maxIterations: 2
                    tasks:
                      - id: body
                        type: org.flow.plugin.core.debug.Return
                        format: "try-{{ outputs.lu.iterationCount }}"
                    errors:
                      - id: lu_err
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                    finally:
                      - id: lu_fin
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                  - id: blocked_after
                    type: org.flow.plugin.core.debug.Return
                    format: "never"
                """.formatted(cleanupProbe, cleanupProbe);
            harness.flowService().create(session, exceedFailYaml);
            Execution exec20 = harness.executionService().create(session, "lu_exceed_fail", null, Map.of());
            harness.drainAll();
            harness.advanceClockAndFireDueDelays(2_000L);
            Execution done20 = requireExecution(session, exec20.getId());
            assertThat(done20.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(cleanupHits).containsExactly("lu_err", "lu_fin");
            assertThat(taskIds(done20)).doesNotContain("blocked_after");
            harness.assertGlobalInvariants(tenantId, exec20.getId());

            // CTL-21: failOnMaxReached=false 超限正常退出收敛 SUCCESS 并推进下游
            String exceedOkYaml = exceedFailYaml
                .replace("id: lu_exceed_fail", "id: lu_exceed_ok")
                .replace("failOnMaxReached: true", "failOnMaxReached: false");
            harness.flowService().create(session, exceedOkYaml);
            Execution exec21 = harness.executionService().create(session, "lu_exceed_ok", null, Map.of());
            harness.drainAll();
            harness.advanceClockAndFireDueDelays(2_000L);
            Execution done21 = requireExecution(session, exec21.getId());
            assertThat(done21.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(taskIds(done21)).contains("blocked_after");
            harness.assertGlobalInvariants(tenantId, exec21.getId());

            // CMB-21: LoopUntil 内嵌 If + Pause + 同步 Subflow
            String luSubYaml = """
                id: lu_helper_sub
                inputs:
                  - id: approve
                    type: BOOL
                tasks:
                  - id: ret
                    type: org.flow.plugin.core.debug.Return
                    format: "{{ inputs.approve ? 'DONE' : 'WAIT' }}"
                outputs:
                  - id: status
                    type: STRING
                    value: "{{ outputs.ret.value }}"
                """;
            String luNestedYaml = """
                id: lu_nested_all
                tasks:
                  - id: lu
                    type: org.flow.plugin.core.flow.LoopUntil
                    condition: "{{ outputs.sub_step.outputs.status == 'DONE' }}"
                    checkFrequency:
                      interval: PT3S
                      maxIterations: 5
                    tasks:
                      - id: gate
                        type: org.flow.plugin.core.flow.Pause
                        onResume:
                          - id: done
                            type: BOOL
                      - id: branch
                        type: org.flow.plugin.core.flow.If
                        condition: "{{ outputs.gate.onResume.done }}"
                        then:
                          - id: log_yes
                            type: org.flow.plugin.core.debug.Return
                            format: "yes"
                      - id: sub_step
                        type: org.flow.plugin.core.flow.Subflow
                        flowId: lu_helper_sub
                        wait: true
                        inputs:
                          approve: "{{ outputs.gate.onResume.done }}"
                outputs:
                  - id: loops
                    type: INT
                    value: "{{ outputs.lu.iterationCount }}"
                """;
            harness.flowService().create(session, luSubYaml);
            harness.flowService().create(session, luNestedYaml);
            Execution execCmb21 = harness.executionService().create(session, "lu_nested_all", null, Map.of());
            harness.drainAll();
            // 第 1 轮恢复 done=false -> 走子流程返回 WAIT -> 进入 3s 轮询等待
            TaskRun gate1 = findLatestPausedTaskRun(requireExecution(session, execCmb21.getId()), "gate");
            harness.executionService().resume(session, execCmb21.getId(), gate1.getId(), Map.of("done", false));
            harness.drainAll();
            harness.advanceClockAndFireDueDelays(3_000L);
            // 第 2 轮恢复 done=true -> 子流程返回 DONE -> 条件满足收敛 SUCCESS
            TaskRun gate2 = findLatestPausedTaskRun(requireExecution(session, execCmb21.getId()), "gate");
            harness.executionService().resume(session, execCmb21.getId(), gate2.getId(), Map.of("done", true));
            harness.drainAll();
            Execution doneCmb21 = requireExecution(session, execCmb21.getId());
            assertThat(doneCmb21.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, execCmb21.getId())).containsEntry("loops", 2);
            harness.assertGlobalInvariants(tenantId, execCmb21.getId());

            // CMB-22: LoopUntil 内含 Pause 导致累计耗时超过 maxDuration
            String luMaxDurYaml = """
                id: lu_max_duration
                tasks:
                  - id: lu
                    type: org.flow.plugin.core.flow.LoopUntil
                    condition: "{{ false }}"
                    failOnMaxReached: true
                    checkFrequency:
                      interval: PT2S
                      maxDuration: PT10S
                    tasks:
                      - id: slow_pause
                        type: org.flow.plugin.core.flow.Pause
                """;
            harness.flowService().create(session, luMaxDurYaml);
            Execution execCmb22 = harness.executionService().create(session, "lu_max_duration", null, Map.of());
            harness.drainAll();
            // 推进时钟 15s 超过 maxDuration=10s 后再恢复暂停，检测超时立即收敛 FAILED 不再开第 2 轮
            harness.advanceClockAndFireDueDelays(15_000L);
            TaskRun p22 = findLatestPausedTaskRun(requireExecution(session, execCmb22.getId()), "slow_pause");
            harness.executionService().resume(session, execCmb22.getId(), p22.getId(), Map.of());
            harness.drainAll();
            Execution doneCmb22 = requireExecution(session, execCmb22.getId());
            assertThat(doneCmb22.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            harness.assertGlobalInvariants(tenantId, execCmb22.getId());
        } finally {
            ScenarioProbeTask.unregister(pollProbe);
            ScenarioProbeTask.unregister(cleanupProbe);
        }
    }

    /**
     * 覆盖 {@code CTL-22} ~ {@code CTL-29}：
     * 验证 {@code Pause} 的 {@code onPause} 单次派发、{@code onResume} 必填与类型校验、恢复轨迹与 {@code resumed.by}、
     * {@code pauseDuration} 四类超时行为（{@code RESUME}/{@code WARN}/{@code FAIL}/{@code CANCEL}）、
     * 提前人工恢复后过期 {@code DELAY_FIRED} 幂等丢弃，以及 {@code Sleep} 定时推进。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void ctl22ToCtl29_pauseOnPauseValidationTimeoutBehaviorsStaleDelayAndSleep() throws Exception {
        String tenantId = "t_ctl22_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "reviewer-bob");
        String onPauseProbe = "p_onpause_" + StringUtil.newId();
        String errProbe = "p_perr_" + StringUtil.newId();

        ScenarioProbeTask.register(onPauseProbe, (inv, ctx, rc) -> Map.of("notified", inv));
        ScenarioProbeTask.register(errProbe, (inv, ctx, rc) -> Map.of("handled", rc.render("{{ task.id }}")));

        try {
            // CTL-22/23/24/29: onPause + onResume 校验 + 提前人工恢复 + 过期 DELAY_FIRED 幂等丢弃
            String pauseFullYaml = """
                id: pause_full
                tasks:
                  - id: p_gate
                    type: org.flow.plugin.core.flow.Pause
                    pauseDuration: PT30S
                    behavior: FAIL
                    onPause:
                      id: notify_pause
                      type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                      probeKey: "%s"
                    onResume:
                      - id: score
                        type: INT
                        required: true
                      - id: comment
                        type: STRING
                        defaults: "default-note"
                  - id: after_pause
                    type: org.flow.plugin.core.debug.Return
                    format: "{{ outputs.p_gate.onResume.score }}:{{ outputs.p_gate.onResume.comment }}:{{ outputs.p_gate.resumed.by }}"
                outputs:
                  - id: summary
                    type: STRING
                    value: "{{ outputs.after_pause.value }}"
                """.formatted(onPauseProbe);
            harness.flowService().create(session, pauseFullYaml);
            Execution exec22 = harness.executionService().create(session, "pause_full", null, Map.of());
            harness.drainAll();

            Execution paused = requireExecution(session, exec22.getId());
            assertThat(paused.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            assertThat(ScenarioProbeTask.invocationCount(onPauseProbe)).isEqualTo(1);
            TaskRun pRun = findSingleTaskRun(paused, "p_gate");
            // 记录即将被取消的原超时延迟以便后续测试过期 DELAY_FIRED 幂等丢弃
            DelayRequest scheduledDelay = harness.timer().activeDelays().values().stream()
                .filter(d -> exec22.getId().equals(d.executionId()))
                .findFirst()
                .orElseThrow();

            // CTL-24: 缺失必填项与类型不匹配均同步抛 ConstraintViolationException，保持 PAUSED
            assertThatThrownBy(() -> harness.executionService().resume(session, exec22.getId(), pRun.getId(), Map.of()))
                .isInstanceOf(ConstraintViolationException.class);
            assertThatThrownBy(() -> harness.executionService().resume(session, exec22.getId(), pRun.getId(), Map.of("score", "not-an-int")))
                .isInstanceOf(ConstraintViolationException.class);
            assertThat(requireExecution(session, exec22.getId()).getState().getCurrent()).isEqualTo(State.Type.PAUSED);

            // CTL-23: 合法恢复，经 PAUSED -> RESTARTED -> RUNNING -> SUCCESS，不重跑 onPause
            harness.executionService().resume(session, exec22.getId(), pRun.getId(), Map.of("score", 95));
            harness.drainAll();
            Execution done22 = requireExecution(session, exec22.getId());
            assertThat(done22.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(ScenarioProbeTask.invocationCount(onPauseProbe)).isEqualTo(1);
            assertThat(done22.getState().getHistories()).extracting(State.History::getState)
                .containsSubsequence(State.Type.PAUSED, State.Type.RESTARTED, State.Type.RUNNING, State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, exec22.getId()))
                .containsEntry("summary", "95:default-note:reviewer-bob");

            // CTL-29: 推进时钟并强行投递原过期 DELAY_FIRED，必须幂等丢弃不得覆写 SUCCESS
            harness.advanceClockAndFireDueDelays(60_000L);
            harness.enqueueAdvance(FlowAdvanceEvent.delayFired(
                StringUtil.newId(),
                tenantId,
                exec22.getId(),
                scheduledDelay.taskRunId(),
                scheduledDelay.delayId(),
                harness.clock().nowMillis()
            ));
            harness.drainAll();
            assertThat(requireExecution(session, exec22.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, exec22.getId());

            // CTL-25/26/27/28: 四类超时行为（RESUME -> SUCCESS, WARN -> WARNING, FAIL -> FAILED+errors, CANCEL -> CANCELLED）
            Map<String, State.Type> behaviors = new LinkedHashMap<>();
            behaviors.put("RESUME", State.Type.SUCCESS);
            behaviors.put("WARN", State.Type.WARNING);
            behaviors.put("FAIL", State.Type.FAILED);
            behaviors.put("CANCEL", State.Type.CANCELLED);

            for (Map.Entry<String, State.Type> entry : behaviors.entrySet()) {
                String behavior = entry.getKey();
                State.Type expectedFinal = entry.getValue();
                String flowId = "pause_timeout_" + behavior.toLowerCase();
                String timeoutYaml = """
                    id: %s
                    tasks:
                      - id: p_to
                        type: org.flow.plugin.core.flow.Pause
                        pauseDuration: PT10S
                        behavior: %s
                        errors:
                          - id: p_err
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                      - id: down_step
                        type: org.flow.plugin.core.debug.Return
                        format: "after-timeout"
                    """.formatted(flowId, behavior, errProbe);
                harness.flowService().create(session, timeoutYaml);
                Execution execTo = harness.executionService().create(session, flowId, null, Map.of());
                harness.drainAll();
                assertThat(requireExecution(session, execTo.getId()).getState().getCurrent()).isEqualTo(State.Type.PAUSED);

                harness.advanceClockAndFireDueDelays(10_000L);
                Execution doneTo = requireExecution(session, execTo.getId());
                assertThat(doneTo.getState().getCurrent()).isEqualTo(expectedFinal);
                if ("RESUME".equals(behavior) || "WARN".equals(behavior)) {
                    assertThat(taskIds(doneTo)).contains("down_step");
                } else {
                    assertThat(taskIds(doneTo)).doesNotContain("down_step");
                }
                if ("FAIL".equals(behavior)) {
                    assertThat(taskIds(doneTo)).contains("p_err");
                }
                harness.assertGlobalInvariants(tenantId, execTo.getId());
            }

            // Sleep 定时推进
            String sleepYaml = """
                id: sleep_flow
                tasks:
                  - id: nap
                    type: org.flow.plugin.core.flow.Sleep
                    duration: PT15S
                  - id: awake
                    type: org.flow.plugin.core.debug.Return
                    format: "woke-up"
                outputs:
                  - id: msg
                    type: STRING
                    value: "{{ outputs.awake.value }}"
                """;
            harness.flowService().create(session, sleepYaml);
            Execution execSleep = harness.executionService().create(session, "sleep_flow", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, execSleep.getId()).getState().getCurrent()).isEqualTo(State.Type.RUNNING);
            assertThat(taskIds(requireExecution(session, execSleep.getId()))).doesNotContain("awake");
            harness.advanceClockAndFireDueDelays(15_000L);
            Execution doneSleep = requireExecution(session, execSleep.getId());
            assertThat(doneSleep.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, execSleep.getId())).containsEntry("msg", "woke-up");
            harness.assertGlobalInvariants(tenantId, execSleep.getId());
        } finally {
            ScenarioProbeTask.unregister(onPauseProbe);
            ScenarioProbeTask.unregister(errProbe);
        }
    }

    /**
     * 覆盖 {@code CMB-01}、{@code CMB-02}、{@code CMB-03}、{@code CMB-08}、{@code CMB-09}、{@code CMB-12}：
     * 验证并行多暂停乱序定向恢复与并发重复恢复保护、浅深不对称嵌套并行含暂停、并行×顺序连续多暂停防重复、
     * 并行暂停+兄弟重试退避期间外层保持 {@code PAUSED}、并行×条件混合路径，以及多层嵌套并行并发上限叠加。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void cmb01ToCmb03_cmb08_cmb09_cmb12_parallelMultiPauseAsymmetricRetryAndNestedConcurrency() throws Exception {
        String tenantId = "t_cmb01_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-par-cmb");
        String onPause2Probe = "p_onp2_" + StringUtil.newId();
        String flakyProbe = "p_flaky8_" + StringUtil.newId();
        String nestedCapProbe = "p_ncap12_" + StringUtil.newId();
        AtomicInteger flakyCounter = new AtomicInteger(0);

        ScenarioProbeTask.register(onPause2Probe, (inv, ctx, rc) -> Map.of("hit", inv));
        ScenarioProbeTask.register(flakyProbe, (inv, ctx, rc) -> {
            if (flakyCounter.incrementAndGet() == 1) {
                throw FlowNodeException.retryable("TEMP", "first attempt fails");
            }
            return Map.of("recovered", true);
        });
        ScenarioProbeTask.register(nestedCapProbe, (inv, ctx, rc) -> Map.of("id", rc.render("{{ task.id }}")));

        try {
            // CMB-01: 并行多暂停乱序定向恢复（先恢复 B 再恢复 A，单分支恢复期间外层保持 PAUSED）
            String cmb01Yaml = """
                id: cmb01_par_pauses
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: seq_a
                        type: org.flow.plugin.core.flow.Sequential
                        tasks:
                          - id: pause_a
                            type: org.flow.plugin.core.flow.Pause
                            onResume:
                              - id: val
                                type: STRING
                          - id: after_a
                            type: org.flow.plugin.core.debug.Return
                            format: "A:{{ outputs.pause_a.onResume.val }}"
                      - id: seq_b
                        type: org.flow.plugin.core.flow.Sequential
                        tasks:
                          - id: pause_b
                            type: org.flow.plugin.core.flow.Pause
                            onResume:
                              - id: val
                                type: STRING
                          - id: after_b
                            type: org.flow.plugin.core.debug.Return
                            format: "B:{{ outputs.pause_b.onResume.val }}"
                  - id: join_step
                    type: org.flow.plugin.core.debug.Return
                    format: "{{ outputs.after_a.value }}+{{ outputs.after_b.value }}"
                outputs:
                  - id: joined
                    type: STRING
                    value: "{{ outputs.join_step.value }}"
                """;
            harness.flowService().create(session, cmb01Yaml);
            Execution exec01 = harness.executionService().create(session, "cmb01_par_pauses", null, Map.of());
            harness.drainAll();
            Execution mid01 = requireExecution(session, exec01.getId());
            TaskRun pA = findSingleTaskRun(mid01, "pause_a");
            TaskRun pB = findSingleTaskRun(mid01, "pause_b");
            // 先恢复 B
            harness.executionService().resume(session, exec01.getId(), pB.getId(), Map.of("val", "two"));
            harness.drainAll();
            Execution afterB = requireExecution(session, exec01.getId());
            assertThat(afterB.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            assertThat(findSingleTaskRun(afterB, "after_b").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(afterB, "pause_a").getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            assertThat(taskIds(afterB)).doesNotContain("after_a", "join_step");
            // 重复恢复已恢复的 B 同步拒绝
            assertThatThrownBy(() -> harness.executionService().resume(session, exec01.getId(), pB.getId(), Map.of("val", "dup")))
                .isInstanceOf(IllegalStateException.class);
            // 再恢复 A -> 触发 join_step 收敛 SUCCESS
            harness.executionService().resume(session, exec01.getId(), pA.getId(), Map.of("val", "one"));
            harness.drainAll();
            assertThat(requireExecution(session, exec01.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionService().getOutputs(session, exec01.getId()))
                .containsEntry("joined", "A:one+B:two");
            harness.assertGlobalInvariants(tenantId, exec01.getId());

            // CMB-02: 浅深不对称嵌套并行含暂停（浅层单暂停不冻结深层并行暂停展开）
            String cmb02Yaml = """
                id: cmb02_asym_par
                tasks:
                  - id: outer_par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: shallow_pause
                        type: org.flow.plugin.core.flow.Pause
                      - id: deep_seq
                        type: org.flow.plugin.core.flow.Sequential
                        tasks:
                          - id: inner_par
                            type: org.flow.plugin.core.flow.Parallel
                            tasks:
                              - id: deep_p1
                                type: org.flow.plugin.core.flow.Pause
                              - id: deep_p2
                                type: org.flow.plugin.core.flow.Pause
                  - id: final_join
                    type: org.flow.plugin.core.debug.Return
                    format: "all-done"
                """;
            harness.flowService().create(session, cmb02Yaml);
            Execution exec02 = harness.executionService().create(session, "cmb02_asym_par", null, Map.of());
            harness.drainAll();
            Execution mid02 = requireExecution(session, exec02.getId());
            assertThat(findSingleTaskRun(mid02, "shallow_pause").getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            assertThat(findSingleTaskRun(mid02, "deep_p1").getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            assertThat(findSingleTaskRun(mid02, "deep_p2").getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            for (String pId : List.of("deep_p2", "shallow_pause", "deep_p1")) {
                TaskRun pr = findSingleTaskRun(requireExecution(session, exec02.getId()), pId);
                harness.executionService().resume(session, exec02.getId(), pr.getId(), Map.of());
                harness.drainAll();
            }
            assertThat(requireExecution(session, exec02.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(taskIds(requireExecution(session, exec02.getId()))).contains("final_join");
            harness.assertGlobalInvariants(tenantId, exec02.getId());

            // CMB-03: 并行 × 顺序连续多暂停防重复创建与防重复 onPause
            String cmb03Yaml = """
                id: cmb03_seq_pauses
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: side_pause
                        type: org.flow.plugin.core.flow.Pause
                      - id: chain
                        type: org.flow.plugin.core.flow.Sequential
                        tasks:
                          - id: chain_p1
                            type: org.flow.plugin.core.flow.Pause
                          - id: chain_p2
                            type: org.flow.plugin.core.flow.Pause
                            onPause:
                              id: chain_p2_onpause
                              type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                              probeKey: "%s"
                """.formatted(onPause2Probe);
            harness.flowService().create(session, cmb03Yaml);
            Execution exec03 = harness.executionService().create(session, "cmb03_seq_pauses", null, Map.of());
            harness.drainAll();
            TaskRun cp1 = findSingleTaskRun(requireExecution(session, exec03.getId()), "chain_p1");
            harness.executionService().resume(session, exec03.getId(), cp1.getId(), Map.of());
            harness.drainAll();
            Execution mid03 = requireExecution(session, exec03.getId());
            long chainP2Count = mid03.getTaskRunList().stream().filter(t -> "chain_p2".equals(t.getTaskId())).count();
            assertThat(chainP2Count).isEqualTo(1);
            assertThat(ScenarioProbeTask.invocationCount(onPause2Probe)).isEqualTo(1);
            harness.executionService().resume(session, exec03.getId(), findSingleTaskRun(mid03, "chain_p2").getId(), Map.of());
            harness.drainAll();
            harness.executionService().resume(session, exec03.getId(), findSingleTaskRun(requireExecution(session, exec03.getId()), "side_pause").getId(), Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec03.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(ScenarioProbeTask.invocationCount(onPause2Probe)).isEqualTo(1);
            harness.assertGlobalInvariants(tenantId, exec03.getId());

            // CMB-08: 并行暂停 + 兄弟重试退避期间外层持续保持 PAUSED 不被覆写
            String cmb08Yaml = """
                id: cmb08_pause_retry
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: p_hold
                        type: org.flow.plugin.core.flow.Pause
                      - id: seq_retry
                        type: org.flow.plugin.core.flow.Sequential
                        tasks:
                          - id: p_trigger
                            type: org.flow.plugin.core.flow.Pause
                          - id: flaky_step
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                            retry:
                              type: constant
                              interval: PT5S
                              maxAttempts: 2
                """.formatted(flakyProbe);
            harness.flowService().create(session, cmb08Yaml);
            Execution exec08 = harness.executionService().create(session, "cmb08_pause_retry", null, Map.of());
            harness.drainAll();
            TaskRun pTrig = findSingleTaskRun(requireExecution(session, exec08.getId()), "p_trigger");
            harness.executionService().resume(session, exec08.getId(), pTrig.getId(), Map.of());
            harness.drainAll();
            // flaky_step 首次失败进入 RETRYING 退避，外层必须保持 PAUSED
            Execution retrying08 = requireExecution(session, exec08.getId());
            assertThat(retrying08.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            assertThat(findSingleTaskRun(retrying08, "flaky_step").getState().getCurrent()).isEqualTo(State.Type.RETRYING);
            // 推进 5s 让重试成功，外层仍因 p_hold 保持 PAUSED
            harness.advanceClockAndFireDueDelays(5_000L);
            Execution afterRetry08 = requireExecution(session, exec08.getId());
            assertThat(afterRetry08.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            assertThat(findSingleTaskRun(afterRetry08, "flaky_step").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            // 恢复 p_hold -> 汇聚 SUCCESS
            harness.executionService().resume(session, exec08.getId(), findSingleTaskRun(afterRetry08, "p_hold").getId(), Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec08.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, exec08.getId());

            // CMB-09: 并行 × 条件分支混合路径（直接完成 + 空假分支 + 暂停分支）
            String cmb09Yaml = """
                id: cmb09_par_if_mix
                tasks:
                  - id: par
                    type: org.flow.plugin.core.flow.Parallel
                    tasks:
                      - id: if_direct
                        type: org.flow.plugin.core.flow.If
                        condition: "true"
                        then:
                          - id: direct_ok
                            type: org.flow.plugin.core.debug.Return
                            format: "ok"
                      - id: if_empty
                        type: org.flow.plugin.core.flow.If
                        condition: "false"
                        then:
                          - id: skipped_empty
                            type: org.flow.plugin.core.debug.Return
                            format: "skip"
                      - id: if_pause
                        type: org.flow.plugin.core.flow.If
                        condition: "true"
                        then:
                          - id: branch_p
                            type: org.flow.plugin.core.flow.Pause
                  - id: mix_join
                    type: org.flow.plugin.core.debug.Return
                    format: "mix-joined"
                """;
            harness.flowService().create(session, cmb09Yaml);
            Execution exec09 = harness.executionService().create(session, "cmb09_par_if_mix", null, Map.of());
            harness.drainAll();
            Execution mid09 = requireExecution(session, exec09.getId());
            assertThat(mid09.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            assertThat(findSingleTaskRun(mid09, "if_direct").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(mid09, "if_empty").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(taskIds(mid09)).doesNotContain("skipped_empty", "mix_join");
            harness.executionService().resume(session, exec09.getId(), findSingleTaskRun(mid09, "branch_p").getId(), Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec09.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(taskIds(requireExecution(session, exec09.getId()))).contains("mix_join");
            harness.assertGlobalInvariants(tenantId, exec09.getId());

            // CMB-12: 多层嵌套并行并发上限叠加（外层 concurrent=1，内层 concurrent=2）
            String cmb12Yaml = """
                id: cmb12_nested_par_cap
                tasks:
                  - id: outer
                    type: org.flow.plugin.core.flow.Parallel
                    concurrent: 1
                    tasks:
                      - id: inner_1
                        type: org.flow.plugin.core.flow.Parallel
                        concurrent: 2
                        tasks:
                          - id: i1_a
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                          - id: i1_b
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                          - id: i1_c
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                      - id: inner_2
                        type: org.flow.plugin.core.flow.Parallel
                        concurrent: 2
                        tasks:
                          - id: i2_a
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                          - id: i2_b
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                """.formatted(nestedCapProbe, nestedCapProbe, nestedCapProbe, nestedCapProbe, nestedCapProbe);
            harness.flowService().create(session, cmb12Yaml);
            Execution exec12 = harness.executionService().create(session, "cmb12_nested_par_cap", null, Map.of());
            harness.drainAdvanceOnly();
            // 外层 concurrent=1 -> 仅 inner_1 展开；内层 concurrent=2 -> 仅 2 个叶子任务在途
            assertThat(harness.pendingTaskCount()).isEqualTo(2);
            assertThat(taskIds(requireExecution(session, exec12.getId()))).doesNotContain("inner_2");
            int maxObserved = harness.pendingTaskCount();
            while (harness.pendingTaskCount() > 0 || harness.pendingAdvanceCount() > 0) {
                Optional<FlowTaskDispatchEvent> next = harness.pollNextTask();
                if (next.isPresent()) {
                    harness.taskRunner().execute(next.get());
                }
                harness.drainAdvanceOnly();
                maxObserved = Math.max(maxObserved, harness.pendingTaskCount());
            }
            assertThat(maxObserved).isLessThanOrEqualTo(2);
            assertThat(requireExecution(session, exec12.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, exec12.getId());
        } finally {
            ScenarioProbeTask.unregister(onPause2Probe);
            ScenarioProbeTask.unregister(flakyProbe);
            ScenarioProbeTask.unregister(nestedCapProbe);
        }
    }

    /**
     * 覆盖 {@code CMB-10}、{@code CMB-11}、{@code CMB-13}、{@code CMB-14}、{@code CMB-15}、{@code CMB-23}、{@code CMB-24}：
     * 验证并行×多同步子流程含暂停、并行×含暂停集合循环、顺序多阶段连续暂停接力、暂停恢复输入路由条件分支与短路、
     * 多层条件嵌套×内嵌并行循环、{@code Dag} 菱形含暂停阻断汇聚，以及 {@code Dag} 节点嵌套顺序/并行/子流程。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void cmb10_cmb11_cmb13ToCmb15_cmb23_cmb24_crossPrimitiveCombinations() throws Exception {
        String tenantId = "t_cmb10_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-cross");

        // 公共含暂停子流程
        String pauseSubYaml = """
            id: sub_with_pause
            inputs:
              - id: tag
                type: STRING
            tasks:
              - id: sub_p
                type: org.flow.plugin.core.flow.Pause
                onResume:
                  - id: ack
                    type: STRING
              - id: sub_ret
                type: org.flow.plugin.core.debug.Return
                format: "{{ inputs.tag }}={{ outputs.sub_p.onResume.ack }}"
            outputs:
              - id: res
                type: STRING
                value: "{{ outputs.sub_ret.value }}"
            """;
        harness.flowService().create(session, pauseSubYaml);

        // CMB-10: 并行 × 多同步子流程含暂停
        String cmb10Yaml = """
            id: cmb10_par_subs
            tasks:
              - id: par
                type: org.flow.plugin.core.flow.Parallel
                tasks:
                  - id: s1
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: sub_with_pause
                    wait: true
                    inputs:
                      tag: "S1"
                  - id: s2
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: sub_with_pause
                    wait: true
                    inputs:
                      tag: "S2"
              - id: combine
                type: org.flow.plugin.core.debug.Return
                format: "{{ outputs.s1.outputs.res }}|{{ outputs.s2.outputs.res }}"
            outputs:
              - id: all
                type: STRING
                value: "{{ outputs.combine.value }}"
            """;
        harness.flowService().create(session, cmb10Yaml);
        Execution exec10 = harness.executionService().create(session, "cmb10_par_subs", null, Map.of());
        harness.drainAll();
        List<String> subIds10 = harness.executionRepository().findOpenChildren(tenantId, exec10.getId());
        assertThat(subIds10).hasSize(2);
        for (String subId : subIds10) {
            Execution subExec = requireExecution(session, subId);
            assertThat(subExec.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
            harness.executionService().resume(session, subId, findSingleTaskRun(subExec, "sub_p").getId(), Map.of("ack", "OK"));
        }
        harness.drainAll();
        assertThat(requireExecution(session, exec10.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(harness.executionService().getOutputs(session, exec10.getId())).containsEntry("all", "S1=OK|S2=OK");
        harness.assertGlobalInvariants(tenantId, exec10.getId());

        // CMB-11: 并行一侧 Pause + 另一侧含 Pause 的集合循环
        String cmb11Yaml = """
            id: cmb11_par_pause_loop
            tasks:
              - id: par
                type: org.flow.plugin.core.flow.Parallel
                tasks:
                  - id: side_p
                    type: org.flow.plugin.core.flow.Pause
                  - id: side_loop
                    type: org.flow.plugin.core.flow.Loop
                    values: ["k1"]
                    tasks:
                      - id: loop_p
                        type: org.flow.plugin.core.flow.Pause
              - id: after_11
                type: org.flow.plugin.core.debug.Return
                format: "joined-11"
            """;
        harness.flowService().create(session, cmb11Yaml);
        Execution exec11 = harness.executionService().create(session, "cmb11_par_pause_loop", null, Map.of());
        harness.drainAll();
        String loopKid11 = harness.executionRepository().findOpenChildren(tenantId, exec11.getId()).getFirst();
        harness.executionService().resume(session, loopKid11, findSingleTaskRun(requireExecution(session, loopKid11), "loop_p").getId(), Map.of());
        harness.drainAll();
        // 另一侧 side_p 仍 PAUSED，汇聚步未执行
        assertThat(taskIds(requireExecution(session, exec11.getId()))).doesNotContain("after_11");
        harness.executionService().resume(session, exec11.getId(), findSingleTaskRun(requireExecution(session, exec11.getId()), "side_p").getId(), Map.of());
        harness.drainAll();
        assertThat(requireExecution(session, exec11.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(taskIds(requireExecution(session, exec11.getId()))).contains("after_11");
        harness.assertGlobalInvariants(tenantId, exec11.getId());

        // CMB-13: 顺序 3 阶段连续暂停接力（不同操作者恢复并最终引用全部历史恢复输入与恢复者身份）
        HostSession actorA = RealPostgresFlowScenarioHarness.session(tenantId, "stage-user-1");
        HostSession actorB = RealPostgresFlowScenarioHarness.session(tenantId, "stage-user-2");
        HostSession actorC = RealPostgresFlowScenarioHarness.session(tenantId, "stage-user-3");
        String cmb13Yaml = """
            id: cmb13_3stage_relay
            tasks:
              - id: p1
                type: org.flow.plugin.core.flow.Pause
                onResume:
                  - id: v1
                    type: STRING
              - id: p2
                type: org.flow.plugin.core.flow.Pause
                onResume:
                  - id: v2
                    type: STRING
              - id: p3
                type: org.flow.plugin.core.flow.Pause
                onResume:
                  - id: v3
                    type: STRING
              - id: summary
                type: org.flow.plugin.core.debug.Return
                format: "{{ outputs.p1.onResume.v1 }}/{{ outputs.p1.resumed.by }}|{{ outputs.p2.onResume.v2 }}/{{ outputs.p2.resumed.by }}|{{ outputs.p3.onResume.v3 }}/{{ outputs.p3.resumed.by }}"
            outputs:
              - id: trail
                type: STRING
                value: "{{ outputs.summary.value }}"
            """;
        harness.flowService().create(session, cmb13Yaml);
        Execution exec13 = harness.executionService().create(session, "cmb13_3stage_relay", null, Map.of());
        harness.drainAll();
        harness.executionService().resume(actorA, exec13.getId(), findSingleTaskRun(requireExecution(session, exec13.getId()), "p1").getId(), Map.of("v1", "s1"));
        harness.drainAll();
        harness.executionService().resume(actorB, exec13.getId(), findSingleTaskRun(requireExecution(session, exec13.getId()), "p2").getId(), Map.of("v2", "s2"));
        harness.drainAll();
        harness.executionService().resume(actorC, exec13.getId(), findSingleTaskRun(requireExecution(session, exec13.getId()), "p3").getId(), Map.of("v3", "s3"));
        harness.drainAll();
        assertThat(requireExecution(session, exec13.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(harness.executionService().getOutputs(session, exec13.getId()))
            .containsEntry("trail", "s1/stage-user-1|s2/stage-user-2|s3/stage-user-3");
        harness.assertGlobalInvariants(tenantId, exec13.getId());

        // CMB-14: 暂停恢复输入路由条件分支并短路 Exit(CANCELLED)
        String cmb14Yaml = """
            id: cmb14_pause_route
            tasks:
              - id: review
                type: org.flow.plugin.core.flow.Pause
                onResume:
                  - id: action
                    type: STRING
              - id: route
                type: org.flow.plugin.core.flow.Switch
                value: "{{ outputs.review.onResume.action }}"
                cases:
                  APPROVE:
                    - id: do_approve
                      type: org.flow.plugin.core.debug.Return
                      format: "approved"
                  REJECT:
                    - id: do_reject
                      type: org.flow.plugin.core.execution.Exit
                      state: CANCELLED
              - id: post_route
                type: org.flow.plugin.core.debug.Return
                format: "finished"
            """;
        harness.flowService().create(session, cmb14Yaml);
        Execution exec14Rej = harness.executionService().create(session, "cmb14_pause_route", null, Map.of());
        harness.drainAll();
        harness.executionService().resume(session, exec14Rej.getId(), findSingleTaskRun(requireExecution(session, exec14Rej.getId()), "review").getId(), Map.of("action", "REJECT"));
        harness.drainAll();
        Execution done14Rej = requireExecution(session, exec14Rej.getId());
        assertThat(done14Rej.getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
        assertThat(taskIds(done14Rej)).doesNotContain("do_approve", "post_route");
        harness.assertGlobalInvariants(tenantId, exec14Rej.getId());

        // CMB-15: 多层条件嵌套（Switch -> If -> Parallel + Loop），未命中分支零记录
        String cmb15Yaml = """
            id: cmb15_nested_cond
            tasks:
              - id: sw
                type: org.flow.plugin.core.flow.Switch
                value: "HIT"
                cases:
                  MISS:
                    - id: miss_pause
                      type: org.flow.plugin.core.flow.Pause
                  HIT:
                    - id: inner_if
                      type: org.flow.plugin.core.flow.If
                      condition: "true"
                      then:
                        - id: inner_par
                          type: org.flow.plugin.core.flow.Parallel
                          tasks:
                            - id: ip_1
                              type: org.flow.plugin.core.debug.Return
                              format: "p1"
                            - id: ip_loop
                              type: org.flow.plugin.core.flow.Loop
                              values: ["a", "b"]
                              tasks:
                                - id: ip_l_body
                                  type: org.flow.plugin.core.debug.Return
                                  format: "{{ item.value }}"
            """;
        harness.flowService().create(session, cmb15Yaml);
        Execution exec15 = harness.executionService().create(session, "cmb15_nested_cond", null, Map.of());
        harness.drainAll();
        Execution done15 = requireExecution(session, exec15.getId());
        assertThat(done15.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(taskIds(done15)).contains("ip_1", "ip_loop").doesNotContain("miss_pause");
        harness.assertGlobalInvariants(tenantId, exec15.getId());

        // CMB-23 & CMB-24: Dag 菱形含 Pause 阻断汇聚 + 节点嵌套 Sequential / Parallel / Subflow
        String fastSubYaml = """
            id: dag_fast_sub
            tasks:
              - id: s_ret
                type: org.flow.plugin.core.debug.Return
                format: "from-dag-sub"
            outputs:
              - id: val
                type: STRING
                value: "{{ outputs.s_ret.value }}"
            """;
        String cmb23Yaml = """
            id: cmb23_24_dag_complex
            tasks:
              - id: dag
                type: org.flow.plugin.core.flow.Dag
                tasks:
                  - task:
                      id: left_seq
                      type: org.flow.plugin.core.flow.Sequential
                      tasks:
                        - id: dag_p
                          type: org.flow.plugin.core.flow.Pause
                        - id: left_ret
                          type: org.flow.plugin.core.debug.Return
                          format: "L-OK"
                  - task:
                      id: right_par
                      type: org.flow.plugin.core.flow.Parallel
                      tasks:
                        - id: rp_1
                          type: org.flow.plugin.core.debug.Return
                          format: "R1"
                        - id: rp_sub
                          type: org.flow.plugin.core.flow.Subflow
                          flowId: dag_fast_sub
                          wait: true
                  - task:
                      id: join_node
                      type: org.flow.plugin.core.debug.Return
                      format: "{{ outputs.left_ret.value }}+{{ outputs.rp_sub.outputs.val }}"
                    dependsOn: [left_seq, right_par]
            outputs:
              - id: dag_out
                type: STRING
                value: "{{ outputs.join_node.value }}"
            """;
        harness.flowService().create(session, fastSubYaml);
        harness.flowService().create(session, cmb23Yaml);
        Execution exec23 = harness.executionService().create(session, "cmb23_24_dag_complex", null, Map.of());
        harness.drainAll();
        Execution mid23 = requireExecution(session, exec23.getId());
        // right_par 已完成，但因 left_seq 停在 dag_p，join_node 绝不能提前启动
        assertThat(findSingleTaskRun(mid23, "right_par").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(taskIds(mid23)).doesNotContain("join_node");
        harness.executionService().resume(session, exec23.getId(), findSingleTaskRun(mid23, "dag_p").getId(), Map.of());
        harness.drainAll();
        assertThat(requireExecution(session, exec23.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(harness.executionService().getOutputs(session, exec23.getId()))
            .containsEntry("dag_out", "L-OK+from-dag-sub");
        harness.assertGlobalInvariants(tenantId, exec23.getId());
    }

    /**
     * 覆盖 {@code CTL-30} ~ {@code CTL-35}、{@code CMB-27}、{@code CMB-28}、{@code CMB-29}：
     * 验证同步/异步子流程执行与输出透传、子流程失败/终止/取消在开启与关闭 {@code transmitFailed} 下的传播、
     * 历史版本指定、标签继承、{@code scheduleDate} 延迟启动到期唤醒与提前 {@code kill()} 取消、
     * 非法/禁用/已删/跨企业子流程步骤失败，以及三层子流程链式嵌套含暂停与子流程内含并行多暂停+集合循环。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void ctl30ToCtl35_cmb27ToCmb29_subflowMatrixDelayedStartAndThreeLevelNesting() throws Exception {
        String tenantId = "t_ctl30_" + StringUtil.newId();
        String otherTenant = "t_ctl30_other_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-sub");
        HostSession otherSession = RealPostgresFlowScenarioHarness.session(otherTenant, "actor-other");

        // 版本化子流程：v1 返回 v1-val，v2 返回 v2-val
        String childV1Yaml = """
            id: ver_child
            inputs:
              - id: who
                type: STRING
                defaults: "world"
            tasks:
              - id: ret
                type: org.flow.plugin.core.debug.Return
                format: "v1:{{ inputs.who }}"
            outputs:
              - id: ans
                type: STRING
                value: "{{ outputs.ret.value }}"
            """;
        harness.flowService().create(session, childV1Yaml);
        harness.flowService().update(session, "ver_child", 1, childV1Yaml.replace("v1:", "v2:"));

        // CTL-30 & CTL-34（指定历史版本 + 继承标签 + scheduleDate 延迟启动到期唤醒）
        long scheduleAtMillis = harness.clock().nowMillis() + 20_000L;
        String scheduleIso = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
            Instant.ofEpochMilli(scheduleAtMillis).atOffset(ZoneOffset.UTC)
        );
        String parentSyncYaml = """
            id: parent_sync_delayed
            labels:
              biz: "order-42"
            tasks:
              - id: call_hist_delayed
                type: org.flow.plugin.core.flow.Subflow
                flowId: ver_child
                revision: 1
                inheritLabels: true
                scheduleDate: "%s"
                wait: true
                transmitFailed: true
                inputs:
                  who: "alice"
              - id: after_call
                type: org.flow.plugin.core.debug.Return
                format: "{{ outputs.call_hist_delayed.outputs.ans }}|{{ outputs.call_hist_delayed.state }}"
            outputs:
              - id: final_ans
                type: STRING
                value: "{{ outputs.after_call.value }}"
            """.formatted(scheduleIso);
        harness.flowService().create(session, parentSyncYaml);
        Execution exec30 = harness.executionService().create(session, "parent_sync_delayed", null, Map.of());
        harness.drainAll();

        // 延迟启动到期前，子流程未派发任何业务步骤
        List<String> delayedChildren = harness.executionRepository().findOpenChildren(tenantId, exec30.getId());
        assertThat(delayedChildren).hasSize(1);
        String delayedChildId = delayedChildren.getFirst();
        Execution delayedChildBefore = requireExecution(session, delayedChildId);
        assertThat(delayedChildBefore.getFlowRevision()).isEqualTo(1);
        assertThat(delayedChildBefore.getLabels()).extracting(Label::key, Label::value)
            .contains(org.assertj.core.groups.Tuple.tuple("biz", "order-42"));
        assertThat(ListUtils.emptyOnNull(delayedChildBefore.getTaskRunList())).isEmpty();

        // 到期唤醒后子流程执行完毕并向父流程透传输出
        harness.advanceClockAndFireDueDelays(20_000L);
        Execution done30 = requireExecution(session, exec30.getId());
        assertThat(done30.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(harness.executionService().getOutputs(session, exec30.getId()))
            .containsEntry("final_ans", "v1:alice|SUCCESS");
        harness.assertGlobalInvariants(tenantId, exec30.getId());
        harness.assertGlobalInvariants(tenantId, delayedChildId);

        // CTL-34 补充 + CTL-31：延迟启动子流程在到期前被提前 kill() 取消 -> 同步父流程（transmitFailed=true）向上收敛 FAILED
        long futureSchedule = harness.clock().nowMillis() + 30_000L;
        String futureIso = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
            Instant.ofEpochMilli(futureSchedule).atOffset(ZoneOffset.UTC)
        );
        harness.flowService().create(session, parentSyncYaml
            .replace("id: parent_sync_delayed", "id: parent_delayed_kill")
            .replace(scheduleIso, futureIso));
        Execution execKillDelay = harness.executionService().create(session, "parent_delayed_kill", null, Map.of());
        harness.drainAll();
        String killChildId = harness.executionRepository().findOpenChildren(tenantId, execKillDelay.getId()).getFirst();
        harness.executionService().kill(session, killChildId);
        harness.drainAll();
        // 推进时钟越过原 scheduleDate，子流程不得复活
        harness.advanceClockAndFireDueDelays(35_000L);
        assertThat(requireExecution(session, killChildId).getState().getCurrent()).isEqualTo(State.Type.KILLED);
        assertThat(ListUtils.emptyOnNull(requireExecution(session, killChildId).getTaskRunList())).isEmpty();
        assertThat(requireExecution(session, execKillDelay.getId()).getState().getCurrent()).isEqualTo(State.Type.FAILED);
        harness.assertGlobalInvariants(tenantId, killChildId);
        harness.assertGlobalInvariants(tenantId, execKillDelay.getId());

        // CTL-32: transmitFailed=false 吞并子流程失败继续推进父下游
        String failChildYaml = """
            id: always_fail_child
            tasks:
              - id: boom
                type: org.flow.plugin.core.execution.Fail
                errorMessage: "child-boom"
            """;
        String parentSwallowYaml = """
            id: parent_swallow_sub
            tasks:
              - id: call_bad
                type: org.flow.plugin.core.flow.Subflow
                flowId: always_fail_child
                wait: true
                transmitFailed: false
              - id: after_bad
                type: org.flow.plugin.core.debug.Return
                format: "childState={{ outputs.call_bad.state }}"
            outputs:
              - id: info
                type: STRING
                value: "{{ outputs.after_bad.value }}"
            """;
        harness.flowService().create(session, failChildYaml);
        harness.flowService().create(session, parentSwallowYaml);
        Execution exec32 = harness.executionService().create(session, "parent_swallow_sub", null, Map.of());
        harness.drainAll();
        assertThat(requireExecution(session, exec32.getId()).getState().getCurrent()).isIn(State.Type.SUCCESS, State.Type.WARNING);
        assertThat(harness.executionService().getOutputs(session, exec32.getId()))
            .containsEntry("info", "childState=FAILED");
        harness.assertGlobalInvariants(tenantId, exec32.getId());

        // CTL-33 & CMB-29: 异步子流程（wait=false），父流程先成功终结后子流程仍独立挂起并可恢复至 SUCCESS
        String asyncChildYaml = """
            id: async_child_pause
            tasks:
              - id: ap
                type: org.flow.plugin.core.flow.Pause
              - id: done_a
                type: org.flow.plugin.core.debug.Return
                format: "async-ok"
            """;
        String parentAsyncYaml = """
            id: parent_async
            tasks:
              - id: fire_sub
                type: org.flow.plugin.core.flow.Subflow
                flowId: async_child_pause
                wait: false
              - id: parent_done
                type: org.flow.plugin.core.debug.Return
                format: "launched={{ outputs.fire_sub.executionId }}"
            outputs:
              - id: sub_id
                type: STRING
                value: "{{ outputs.fire_sub.executionId }}"
            """;
        harness.flowService().create(session, asyncChildYaml);
        harness.flowService().create(session, parentAsyncYaml);
        Execution exec33 = harness.executionService().create(session, "parent_async", null, Map.of());
        harness.drainAll();
        assertThat(requireExecution(session, exec33.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        String asyncChildId = String.valueOf(harness.executionService().getOutputs(session, exec33.getId()).get("sub_id"));
        Execution asyncChildPaused = requireExecution(session, asyncChildId);
        assertThat(asyncChildPaused.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
        harness.executionService().resume(session, asyncChildId, findSingleTaskRun(asyncChildPaused, "ap").getId(), Map.of());
        harness.drainAll();
        assertThat(requireExecution(session, asyncChildId).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        harness.assertGlobalInvariants(tenantId, exec33.getId());
        harness.assertGlobalInvariants(tenantId, asyncChildId);

        // CTL-35: 不存在 / 已禁用 / 已删除 / 跨企业子流程 -> 步骤失败且不产生子实例
        harness.flowService().create(otherSession, """
            id: other_tenant_child
            tasks:
              - id: ok
                type: org.flow.plugin.core.debug.Return
                format: "secret"
            """);
        harness.flowService().create(session, """
            id: disabled_child
            disabled: true
            tasks:
              - id: ok
                type: org.flow.plugin.core.debug.Return
                format: "no"
            """);
        harness.flowService().create(session, """
            id: deleted_child
            tasks:
              - id: ok
                type: org.flow.plugin.core.debug.Return
                format: "no"
            """);
        harness.flowService().delete(session, "deleted_child");

        for (String targetChild : List.of("missing_child", "disabled_child", "deleted_child", "other_tenant_child")) {
            String callerId = "caller_invalid_" + targetChild;
            harness.flowService().create(session, """
                id: %s
                tasks:
                  - id: bad_call
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: %s
                    wait: true
                """.formatted(callerId, targetChild));
            Execution execBad = harness.executionService().create(session, callerId, null, Map.of());
            harness.drainAll();
            Execution doneBad = requireExecution(session, execBad.getId());
            assertThat(doneBad.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(harness.executionRepository().findOpenChildren(tenantId, execBad.getId())).isEmpty();
            harness.assertGlobalInvariants(tenantId, execBad.getId());
        }

        // CMB-27: 三层嵌套父 -> 子 -> 孙含暂停
        harness.flowService().create(session, """
            id: grand_child_p
            tasks:
              - id: gp
                type: org.flow.plugin.core.flow.Pause
                onResume:
                  - id: token
                    type: STRING
            outputs:
              - id: grand_out
                type: STRING
                value: "G:{{ outputs.gp.onResume.token }}"
            """);
        harness.flowService().create(session, """
            id: mid_child_p
            tasks:
              - id: call_grand
                type: org.flow.plugin.core.flow.Subflow
                flowId: grand_child_p
                wait: true
            outputs:
              - id: mid_out
                type: STRING
                value: "M[{{ outputs.call_grand.outputs.grand_out }}]"
            """);
        harness.flowService().create(session, """
            id: top_parent_p
            tasks:
              - id: call_mid
                type: org.flow.plugin.core.flow.Subflow
                flowId: mid_child_p
                wait: true
            outputs:
              - id: top_out
                type: STRING
                value: "T[{{ outputs.call_mid.outputs.mid_out }}]"
            """);
        Execution topExec = harness.executionService().create(session, "top_parent_p", null, Map.of());
        harness.drainAll();
        String midId = harness.executionRepository().findOpenChildren(tenantId, topExec.getId()).getFirst();
        String grandId = harness.executionRepository().findOpenChildren(tenantId, midId).getFirst();
        Execution grandExec = requireExecution(session, grandId);
        assertThat(grandExec.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
        harness.executionService().resume(session, grandId, findSingleTaskRun(grandExec, "gp").getId(), Map.of("token", "DEEP"));
        harness.drainAll();
        assertThat(requireExecution(session, topExec.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(harness.executionService().getOutputs(session, topExec.getId()))
            .containsEntry("top_out", "T[M[G:DEEP]]");
        harness.assertGlobalInvariants(tenantId, topExec.getId());
        harness.assertGlobalInvariants(tenantId, midId);
        harness.assertGlobalInvariants(tenantId, grandId);

        // CMB-28: 子流程内部含并行多暂停与集合循环
        harness.flowService().create(session, """
            id: complex_sub_28
            tasks:
              - id: par_sub
                type: org.flow.plugin.core.flow.Parallel
                tasks:
                  - id: sp1
                    type: org.flow.plugin.core.flow.Pause
                  - id: sp2
                    type: org.flow.plugin.core.flow.Pause
              - id: sub_loop
                type: org.flow.plugin.core.flow.Loop
                values: ["u1", "u2"]
                tasks:
                  - id: ul
                    type: org.flow.plugin.core.debug.Return
                    format: "{{ item.value }}"
            outputs:
              - id: cnt
                type: INT
                value: "{{ outputs.sub_loop.iterationCount }}"
            """);
        harness.flowService().create(session, """
            id: parent_28
            tasks:
              - id: call_28
                type: org.flow.plugin.core.flow.Subflow
                flowId: complex_sub_28
                wait: true
            outputs:
              - id: final_cnt
                type: INT
                value: "{{ outputs.call_28.outputs.cnt }}"
            """);
        Execution exec28 = harness.executionService().create(session, "parent_28", null, Map.of());
        harness.drainAll();
        String sub28Id = harness.executionRepository().findOpenChildren(tenantId, exec28.getId()).getFirst();
        Execution sub28Paused = requireExecution(session, sub28Id);
        harness.executionService().resume(session, sub28Id, findSingleTaskRun(sub28Paused, "sp1").getId(), Map.of());
        harness.drainAll();
        harness.executionService().resume(session, sub28Id, findSingleTaskRun(requireExecution(session, sub28Id), "sp2").getId(), Map.of());
        harness.drainAll();
        assertThat(requireExecution(session, exec28.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(harness.executionService().getOutputs(session, exec28.getId())).containsEntry("final_cnt", 2);
        harness.assertGlobalInvariants(tenantId, exec28.getId());
        harness.assertGlobalInvariants(tenantId, sub28Id);
    }

    /**
     * 覆盖 {@code CMB-30} ~ {@code CMB-37}：
     * 验证多层 {@code errors}/{@code finally} 由内向外执行顺序、外部 {@link ScenarioProbeTask} 类型
     * {@code afterExecution} 尾步在主流程终态后正常执行（{@code forceExecution=true}）且循环子实例不执行顶层
     * {@code afterExecution}、{@code allowFailure}/{@code allowWarning} 冒泡、循环内与并行分支内
     * {@code Exit(SUCCESS/CANCELLED/KILLED)} 穿透与兄弟中断收敛，以及同步子流程内 {@code Exit} 向上传播。
     *
     * @throws Exception 当流程解析或执行异常时抛出
     */
    @Test
    void cmb30ToCmb37_errorsFinallyAfterExecutionAllowFailureAndExitMatrix() throws Exception {
        String tenantId = "t_cmb30_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-exit");
        String orderProbe = "p_ord30_" + StringUtil.newId();
        String afterExecProbe = "p_ae31_" + StringUtil.newId();
        List<String> hookOrder = new CopyOnWriteArrayList<>();
        List<ExecutionKind> afterExecKinds = new CopyOnWriteArrayList<>();

        ScenarioProbeTask.register(orderProbe, (inv, ctx, rc) -> {
            String tid = rc.render("{{ task.id }}");
            hookOrder.add(tid);
            return Map.of("hit", tid);
        });
        ScenarioProbeTask.register(afterExecProbe, (inv, ctx, rc) -> {
            ExecutionEnvelope env = harness.executionRepository().loadEnvelope(ctx.tenantId(), ctx.executionId()).orElseThrow();
            afterExecKinds.add(env.kind());
            // afterExecution 运行时主实例必须已进入终态（验证 forceExecution=true 放行外部 RunnableTask）
            assertThat(env.execution().getState().isTerminated()).isTrue();
            hookOrder.add("afterExecution:" + rc.render("{{ task.id }}"));
            return Map.of("tail", true);
        });

        try {
            // CMB-30: 多层 errors / finally 由内向外执行，且兜底成功不掩盖主实例 FAILED
            String cmb30Yaml = """
                id: cmb30_nested_hooks
                tasks:
                  - id: outer_seq
                    type: org.flow.plugin.core.flow.Sequential
                    tasks:
                      - id: inner_seq
                        type: org.flow.plugin.core.flow.Sequential
                        tasks:
                          - id: boom
                            type: org.flow.plugin.core.execution.Fail
                            errorMessage: "inner-fail"
                        errors:
                          - id: inner_err
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                        finally:
                          - id: inner_fin
                            type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                            probeKey: "%s"
                    errors:
                      - id: outer_err
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                    finally:
                      - id: outer_fin
                        type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                        probeKey: "%s"
                errors:
                  - id: flow_err
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                finally:
                  - id: flow_fin
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(orderProbe, orderProbe, orderProbe, orderProbe, orderProbe, orderProbe);
            harness.flowService().create(session, cmb30Yaml);
            Execution exec30 = harness.executionService().create(session, "cmb30_nested_hooks", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec30.getId()).getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(hookOrder).containsExactly(
                "inner_err", "inner_fin", "outer_err", "outer_fin", "flow_err", "flow_fin"
            );
            harness.assertGlobalInvariants(tenantId, exec30.getId());

            // CMB-31: 成功路径跳过 errors、执行 finally、终态后执行外部 RunnableTask afterExecution，且循环子实例不跑顶层 afterExecution
            hookOrder.clear();
            String cmb31Yaml = """
                id: cmb31_after_exec
                tasks:
                  - id: loop_top
                    type: org.flow.plugin.core.flow.Loop
                    values: ["a", "b"]
                    tasks:
                      - id: body
                        type: org.flow.plugin.core.debug.Return
                        format: "{{ item.value }}"
                errors:
                  - id: skipped_err
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                finally:
                  - id: top_fin
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                afterExecution:
                  - id: tail_probe
                    type: org.flow.core.scenarios.RealPostgresFlowScenarioHarness$ScenarioProbeTask
                    probeKey: "%s"
                """.formatted(orderProbe, orderProbe, afterExecProbe);
            harness.flowService().create(session, cmb31Yaml);
            Execution exec31 = harness.executionService().create(session, "cmb31_after_exec", null, Map.of());
            harness.drainAll();
            Execution done31 = requireExecution(session, exec31.getId());
            assertThat(done31.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(hookOrder).containsExactly("top_fin", "afterExecution:tail_probe");
            assertThat(ScenarioProbeTask.invocationCount(afterExecProbe)).isEqualTo(1);
            assertThat(afterExecKinds).containsExactly(ExecutionKind.NORMAL);
            assertThat(findSingleTaskRun(done31, "tail_probe").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, exec31.getId());

            // CMB-32 (allowFailure=true -> WARNING) & CMB-33 (allowFailure=true + allowWarning=true -> SUCCESS)
            String cmb32Yaml = """
                id: cmb32_allow_fail
                tasks:
                  - id: soft_fail
                    type: org.flow.plugin.core.execution.Fail
                    allowFailure: true
                  - id: next_ok
                    type: org.flow.plugin.core.debug.Return
                    format: "continued"
                """;
            harness.flowService().create(session, cmb32Yaml);
            Execution exec32 = harness.executionService().create(session, "cmb32_allow_fail", null, Map.of());
            harness.drainAll();
            Execution done32 = requireExecution(session, exec32.getId());
            assertThat(done32.getState().getCurrent()).isEqualTo(State.Type.WARNING);
            assertThat(findSingleTaskRun(done32, "soft_fail").getState().getCurrent()).isEqualTo(State.Type.WARNING);
            assertThat(findSingleTaskRun(done32, "next_ok").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, exec32.getId());

            String cmb33Yaml = cmb32Yaml
                .replace("id: cmb32_allow_fail", "id: cmb33_allow_warn")
                .replace("allowFailure: true", "allowFailure: true\n    allowWarning: true");
            harness.flowService().create(session, cmb33Yaml);
            Execution exec33 = harness.executionService().create(session, "cmb33_allow_warn", null, Map.of());
            harness.drainAll();
            Execution done33 = requireExecution(session, exec33.getId());
            assertThat(done33.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(findSingleTaskRun(done33, "soft_fail").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            harness.assertGlobalInvariants(tenantId, exec33.getId());

            // CMB-34: 循环内 Exit(SUCCESS / CANCELLED / KILLED) 穿透终止父循环与父执行，并级联停止其余迭代
            for (State.Type exitState : List.of(State.Type.SUCCESS, State.Type.CANCELLED, State.Type.KILLED)) {
                String flowId = "cmb34_loop_exit_" + exitState.name().toLowerCase();
                String loopExitYaml = """
                    id: %s
                    tasks:
                      - id: lp
                        type: org.flow.plugin.core.flow.Loop
                        values: ["pause_sibling", "exit_now", "never_started"]
                        concurrencyLimit: 2
                        tasks:
                          - id: branch_decide
                            type: org.flow.plugin.core.flow.If
                            condition: "{{ item.value == 'exit_now' }}"
                            then:
                              - id: do_exit
                                type: org.flow.plugin.core.execution.Exit
                                state: %s
                            else:
                              - id: wait_forever
                                type: org.flow.plugin.core.flow.Pause
                      - id: after_loop_exit
                        type: org.flow.plugin.core.debug.Return
                        format: "should-not-run"
                    """.formatted(flowId, exitState.name());
                harness.flowService().create(session, loopExitYaml);
                Execution exec34 = harness.executionService().create(session, flowId, null, Map.of());
                harness.drainAll();
                Execution done34 = requireExecution(session, exec34.getId());
                assertThat(done34.getState().getCurrent()).isEqualTo(exitState);
                assertThat(taskIds(done34)).doesNotContain("after_loop_exit");
                assertThat(harness.executionRepository().findOpenChildren(tenantId, exec34.getId())).isEmpty();
                harness.assertGlobalInvariants(tenantId, exec34.getId());
            }

            // CMB-35 (并行内 Exit(KILLED) -> 全树中断收敛 KILLED) & CMB-36 (并行内 Exit(CANCELLED/SUCCESS) -> 兄弟收敛 CANCELLED，主实例收敛指定终态)
            for (State.Type exitState : List.of(State.Type.KILLED, State.Type.CANCELLED, State.Type.SUCCESS)) {
                String flowId = "cmb35_36_par_exit_" + exitState.name().toLowerCase();
                String parExitYaml = """
                    id: %s
                    tasks:
                      - id: par
                        type: org.flow.plugin.core.flow.Parallel
                        tasks:
                          - id: p_sibling
                            type: org.flow.plugin.core.flow.Pause
                          - id: exit_branch
                            type: org.flow.plugin.core.execution.Exit
                            state: %s
                      - id: after_par_exit
                        type: org.flow.plugin.core.debug.Return
                        format: "never"
                    """.formatted(flowId, exitState.name());
                harness.flowService().create(session, parExitYaml);
                Execution execParExit = harness.executionService().create(session, flowId, null, Map.of());
                harness.drainAll();
                Execution doneParExit = requireExecution(session, execParExit.getId());
                assertThat(doneParExit.getState().getCurrent()).isEqualTo(exitState);
                State.Type expectedSibling = exitState == State.Type.KILLED ? State.Type.KILLED : State.Type.CANCELLED;
                assertThat(findSingleTaskRun(doneParExit, "p_sibling").getState().getCurrent()).isEqualTo(expectedSibling);
                assertThat(taskIds(doneParExit)).doesNotContain("after_par_exit");
                harness.assertGlobalInvariants(tenantId, execParExit.getId());
            }

            // CMB-37: 同步子流程内 Exit(CANCELLED / KILLED) 向上传播（transmitFailed=true -> FAILED, false -> 继续）
            harness.flowService().create(session, """
                id: sub_exit_cancelled
                tasks:
                  - id: cancel_me
                    type: org.flow.plugin.core.execution.Exit
                    state: CANCELLED
                """);
            harness.flowService().create(session, """
                id: parent_sub_exit_prop
                tasks:
                  - id: call_c
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: sub_exit_cancelled
                    wait: true
                    transmitFailed: true
                  - id: after_c
                    type: org.flow.plugin.core.debug.Return
                    format: "never"
                """);
            Execution exec37Prop = harness.executionService().create(session, "parent_sub_exit_prop", null, Map.of());
            harness.drainAll();
            Execution done37Prop = requireExecution(session, exec37Prop.getId());
            assertThat(done37Prop.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            assertThat(taskIds(done37Prop)).doesNotContain("after_c");
            harness.assertGlobalInvariants(tenantId, exec37Prop.getId());

            harness.flowService().create(session, """
                id: parent_sub_exit_noprop
                tasks:
                  - id: call_c
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: sub_exit_cancelled
                    wait: true
                    transmitFailed: false
                  - id: after_c
                    type: org.flow.plugin.core.debug.Return
                    format: "sub={{ outputs.call_c.state }}"
                outputs:
                  - id: state_seen
                    type: STRING
                    value: "{{ outputs.after_c.value }}"
                """);
            Execution exec37NoProp = harness.executionService().create(session, "parent_sub_exit_noprop", null, Map.of());
            harness.drainAll();
            assertThat(requireExecution(session, exec37NoProp.getId()).getState().getCurrent()).isIn(State.Type.SUCCESS, State.Type.WARNING);
            assertThat(harness.executionService().getOutputs(session, exec37NoProp.getId()))
                .containsEntry("state_seen", "sub=CANCELLED");
            harness.assertGlobalInvariants(tenantId, exec37NoProp.getId());
        } finally {
            ScenarioProbeTask.unregister(orderProbe);
            ScenarioProbeTask.unregister(afterExecProbe);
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
     * 查找执行实例中处于 {@code PAUSED} 状态的最新步骤运行记录（适用于循环多轮产生的同名暂停节点）。
     *
     * @param execution 执行实例
     * @param taskId 步骤标识
     * @return 处于暂停态的步骤运行记录
     */
    private static TaskRun findLatestPausedTaskRun(Execution execution, String taskId) {
        List<TaskRun> runs = ListUtils.emptyOnNull(execution.getTaskRunList());
        for (int i = runs.size() - 1; i >= 0; i--) {
            TaskRun run = runs.get(i);
            if (taskId.equals(run.getTaskId()) && run.getState().getCurrent() == State.Type.PAUSED) {
                return run;
            }
        }
        throw new AssertionError("No PAUSED TaskRun found for taskId=" + taskId + " in execution " + execution.getId());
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
}
