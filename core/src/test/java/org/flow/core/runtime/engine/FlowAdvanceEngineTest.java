package org.flow.core.runtime.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.ExecutionMetadata;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.Output;
import org.flow.core.models.flows.State;
import org.flow.core.models.flows.Type;
import org.flow.core.models.flows.input.StringInput;
import org.flow.core.models.property.Property;
import org.flow.core.models.tasks.ExecutableTask;
import org.flow.core.models.tasks.RunnableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.models.tasks.VoidOutput;
import org.flow.core.models.tasks.retrys.AbstractRetry;
import org.flow.core.models.tasks.retrys.Constant;
import org.flow.core.runners.RunContext;
import org.flow.core.runtime.engine.support.EngineExpressionEvaluator;
import org.flow.core.runtime.engine.support.EngineStateStore;
import org.flow.core.runtime.events.DelayRequest;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.events.OutboundAction;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.LoopRunMeta;
import org.flow.core.runtime.model.TaskOutputReceipt;
import org.flow.core.runtime.persistence.ExecutionCasRepository;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.persistence.OutboundDispatchCoordinator;
import org.flow.core.runtime.persistence.TaskOutputRepository;
import org.flow.core.runtime.persistence.TriggerRepository;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.flow.plugin.core.debug.Return;
import org.flow.plugin.core.execution.Exit;
import org.flow.plugin.core.execution.Fail;
import org.flow.plugin.core.execution.SetVariables;
import org.flow.plugin.core.execution.UnsetVariables;
import org.flow.plugin.core.flow.AllowFailure;
import org.flow.plugin.core.flow.Dag;
import org.flow.plugin.core.flow.If;
import org.flow.plugin.core.flow.Loop;
import org.flow.plugin.core.flow.LoopUntil;
import org.flow.plugin.core.flow.OnChildFailureInterface;
import org.flow.plugin.core.flow.Parallel;
import org.flow.plugin.core.flow.Pause;
import org.flow.plugin.core.flow.Sequential;
import org.flow.plugin.core.flow.Sleep;
import org.flow.plugin.core.flow.Subflow;
import org.flow.plugin.core.flow.Switch;
import org.flow.plugin.core.output.OutputValues;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.paas.common.util.StringUtil;

import jakarta.validation.ConstraintViolationException;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link FlowAdvanceEngine} 纯内存无锁状态机全场景单元测试，
 * 覆盖连续控制流折叠、Parallel/Dag 默认与显式失败策略、三级重试前置、Loop 重复元素与 3 层嵌套、
 * LoopUntil 退出优先、并行多 Pause 定向恢复与过期定时器丢弃、Exit 中断与穿透、Subflow 终止收敛、
 * restart 兼容性校验与终态不可变守卫。
 */
public class FlowAdvanceEngineTest {
    private static final String TENANT = "tenant-a";
    private static final long BASE_TIME = 1_760_000_000_000L;

    private FlowClock.MutableFlowClock clock;
    private FlowAdvanceEngine engine;

    /**
     * 每个用例前重置可控毫秒时钟与独立无锁状态机实例。
     */
    @BeforeEach
    void setUp() {
        clock = FlowClock.mutable(BASE_TIME);
        engine = FlowAdvanceEngine.standalone(clock);
    }

    /**
     * 验证单次 CAS 内存折叠连续控制流（SetVariables/If/Switch 无默认/Return/runIf/disabled/UnsetVariables/流程输出）。
     */
    @Test
    void shouldFoldSequentialControlFlowAndComputeFlowOutputsInSingleAdvance() {
        FlowWithSource flow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("fold-flow")
            .revision(1)
            .tasks(List.of(
                SetVariables.builder()
                    .id("set_v")
                    .type(SetVariables.class.getName())
                    .variables(Property.ofValue(Map.of("flag", "yes", "temp", "remove_me")))
                    .build(),
                If.builder()
                    .id("branch_if")
                    .type(If.class.getName())
                    .condition("{{ vars.flag == 'yes' }}")
                    .then(List.of(
                        Return.builder()
                            .id("ret_true")
                            .type(Return.class.getName())
                            .format(Property.ofValue("ok-{{ vars.flag }}"))
                            .build()
                    ))
                    .build(),
                Switch.builder()
                    .id("switch_no_default")
                    .type(Switch.class.getName())
                    .value(Property.ofValue("UNMATCHED"))
                    .cases(Map.of("A", List.of(
                        Return.builder().id("case_a").type(Return.class.getName()).format(Property.ofValue("a")).build()
                    )))
                    .build(),
                Return.builder()
                    .id("skipped_run_if")
                    .type(Return.class.getName())
                    .runIf("{{ false }}")
                    .format(Property.ofValue("never"))
                    .build(),
                Return.builder()
                    .id("skipped_disabled")
                    .type(Return.class.getName())
                    .disabled(true)
                    .format(Property.ofValue("never"))
                    .build(),
                UnsetVariables.builder()
                    .id("unset_v")
                    .type(UnsetVariables.class.getName())
                    .variables(Property.ofValue(List.of("temp")))
                    .build()
            ))
            .outputs(List.of(
                Output.builder()
                    .id("finalResult")
                    .type(Type.STRING)
                    .value("{{ outputs.ret_true.value }}")
                    .build()
            ))
            .build();

        ExecutionEnvelope envelope = newEnvelope(flow, Map.of());
        AdvanceResult result = engine.advance(
            envelope,
            flow,
            FlowAdvanceEvent.start(StringUtil.newId(), TENANT, envelope.execution().getId(), clock.nowMillis()),
            Map.of()
        );

        assertThat(result.changed()).isTrue();
        assertThat(result.terminalReached()).isTrue();
        assertThat(result.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(result.envelope().outputs()).containsEntry("finalResult", "ok-yes");
        assertThat(result.envelope().execution().getVariables()).doesNotContainKey("temp");
        assertThat(findTaskRunByTaskId(result.envelope(), "switch_no_default").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(findTaskRunByTaskId(result.envelope(), "skipped_run_if").getState().getCurrent()).isEqualTo(State.Type.SKIPPED);
        assertThat(findTaskRunByTaskId(result.envelope(), "skipped_disabled").getState().getCurrent()).isEqualTo(State.Type.SKIPPED);
        assertThat(findTaskRunByTaskId(result.envelope(), "case_a")).isNull();
        assertTerminalInvariants(result.envelope());
    }

    /**
     * 验证 Parallel 默认策略为 CONTINUE：一侧 PAUSED、另一侧失败时，PAUSED 兄弟保持可恢复并走完后续步骤，
     * 待全部分支终结后才按序执行 errors -> finally 并收敛为 FAILED，绝不执行并行外正常汇聚步骤（CMB-04）。
     */
    @Test
    void shouldDefaultParallelOnChildFailureToContinueAndWaitForPausedSibling() {
        FlowWithSource flow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("parallel-continue")
            .revision(1)
            .tasks(List.of(
                Parallel.builder()
                    .id("par")
                    .type(Parallel.class.getName())
                    .tasks(List.of(
                        Sequential.builder()
                            .id("branch_a")
                            .type(Sequential.class.getName())
                            .tasks(List.of(
                                Pause.builder().id("pause_a").type(Pause.class.getName()).build(),
                                Return.builder().id("after_pause_a").type(Return.class.getName()).format(Property.ofValue("done-a")).build()
                            ))
                            .build(),
                        StubAsyncTask.builder().id("branch_b").type(StubAsyncTask.class.getName()).build()
                    ))
                    .errors(List.of(
                        Return.builder().id("par_err").type(Return.class.getName()).format(Property.ofValue("err-handled")).build()
                    ))
                    ._finally(List.of(
                        Return.builder().id("par_fin").type(Return.class.getName()).format(Property.ofValue("fin-done")).build()
                    ))
                    .build(),
                Return.builder().id("downstream").type(Return.class.getName()).format(Property.ofValue("should-not-run")).build()
            ))
            .build();

        ExecutionEnvelope env = newEnvelope(flow, Map.of());
        // 1. 启动后 branch_a 停在 pause_a (PAUSED)，branch_b 派发给 Worker
        AdvanceResult r1 = engine.advance(env, flow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, env.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(r1.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.PAUSED);
        TaskRun pauseARun = findTaskRunByTaskId(r1.envelope(), "pause_a");
        TaskRun branchBRun = findTaskRunByTaskId(r1.envelope(), "branch_b");
        assertThat(pauseARun.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
        assertThat(branchBRun.getState().getCurrent()).isEqualTo(State.Type.RUNNING);

        // 2. branch_b 失败回报 -> 默认 CONTINUE，pause_a 保持 PAUSED 且不提前执行 par_err/par_fin
        clock.advanceMillis(100L);
        AdvanceResult r2 = engine.advance(
            r1.envelope(),
            flow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, env.execution().getId(), branchBRun.getId(), 1, State.Type.FAILED, Map.of(), "boom", clock.nowMillis()),
            Map.of()
        );
        assertThat(r2.terminalReached()).isFalse();
        assertThat(r2.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.PAUSED);
        assertThat(findTaskRunByTaskId(r2.envelope(), "pause_a").getState().getCurrent()).isEqualTo(State.Type.PAUSED);
        assertThat(findTaskRunByTaskId(r2.envelope(), "par_err")).isNull();

        // 3. 人工恢复 pause_a -> branch_a 跑完 after_pause_a，随后执行 par_err -> par_fin，整体收敛 FAILED 且跳过 downstream
        clock.advanceMillis(100L);
        AdvanceResult r3 = engine.applyControl(
            r2.envelope(),
            flow,
            ControlIntent.resume(StringUtil.newId(), "actor-1", pauseARun.getId(), Map.of(), clock.nowMillis()),
            List.of()
        );
        clock.advanceMillis(50L);
        FlowAdvanceEvent resumeEvt = r3.outboundActions().stream()
            .filter(a -> a.kind() == OutboundAction.Kind.ADVANCE)
            .map(OutboundAction::advanceEvent)
            .findFirst()
            .orElseThrow();
        AdvanceResult r4 = engine.advance(r3.envelope(), flow, resumeEvt, Map.of());

        assertThat(r4.terminalReached()).isTrue();
        assertThat(r4.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.FAILED);
        assertThat(findTaskRunByTaskId(r4.envelope(), "after_pause_a").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(findTaskRunByTaskId(r4.envelope(), "par_err").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(findTaskRunByTaskId(r4.envelope(), "par_fin").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(findTaskRunByTaskId(r4.envelope(), "downstream")).isNull();
        assertTerminalInvariants(r4.envelope());
    }

    /**
     * 验证 Parallel 显式配置 onChildFailure=CANCEL 时立即中断 PAUSED 与在途 Worker 兄弟，
     * 并等待在途兄弟回报终态后再执行 errors/finally 收敛 FAILED（CMB-06）。
     */
    @Test
    void shouldInterruptSiblingsImmediatelyOnParallelCancelAndWaitBeforeErrors() {
        FlowWithSource flow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("parallel-cancel")
            .revision(1)
            .tasks(List.of(
                Parallel.builder()
                    .id("par")
                    .type(Parallel.class.getName())
                    .onChildFailure(Property.ofValue(OnChildFailureInterface.OnChildFailure.CANCEL))
                    .tasks(List.of(
                        Pause.builder().id("pause_a").type(Pause.class.getName()).pauseDuration(Property.ofValue(Duration.ofMinutes(5))).build(),
                        StubAsyncTask.builder().id("worker_b").type(StubAsyncTask.class.getName()).build(),
                        StubAsyncTask.builder().id("worker_c").type(StubAsyncTask.class.getName()).build()
                    ))
                    .errors(List.of(
                        Return.builder().id("par_err").type(Return.class.getName()).format(Property.ofValue("err")).build()
                    ))
                    .build()
            ))
            .build();

        ExecutionEnvelope env = newEnvelope(flow, Map.of());
        AdvanceResult r1 = engine.advance(env, flow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, env.execution().getId(), clock.nowMillis()), Map.of());
        TaskRun workerB = findTaskRunByTaskId(r1.envelope(), "worker_b");
        TaskRun workerC = findTaskRunByTaskId(r1.envelope(), "worker_c");

        // worker_b 失败 -> pause_a 立即置 CANCELLED + 取消定时器，worker_c 发出 BROADCAST_CONTROL(KILL)，但尚不执行 par_err
        clock.advanceMillis(100L);
        AdvanceResult r2 = engine.advance(
            r1.envelope(),
            flow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, env.execution().getId(), workerB.getId(), 1, State.Type.FAILED, Map.of(), "fail-b", clock.nowMillis()),
            Map.of()
        );
        assertThat(r2.terminalReached()).isFalse();
        assertThat(findTaskRunByTaskId(r2.envelope(), "pause_a").getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
        // 在途外部兄弟在 DB 快照中同步置 KILLING（含最新 TaskRunAttempt），跨 Worker 节点 DB 预检可立即拦截
        TaskRun killingWorkerC = findTaskRunByTaskId(r2.envelope(), "worker_c");
        assertThat(killingWorkerC.getState().getCurrent()).isEqualTo(State.Type.KILLING);
        assertThat(killingWorkerC.lastAttempt()).isNotNull();
        assertThat(killingWorkerC.lastAttempt().getState().getCurrent()).isEqualTo(State.Type.KILLING);
        assertThat(r2.outboundActions()).anyMatch(a -> a.kind() == OutboundAction.Kind.CANCEL_DELAY);
        assertThat(r2.outboundActions()).anyMatch(a ->
            a.kind() == OutboundAction.Kind.BROADCAST_CONTROL
                && a.controlEvent().type() == FlowControlEvent.Type.KILL
                && a.controlEvent().taskRunIds().contains(workerC.getId())
        );
        assertThat(findTaskRunByTaskId(r2.envelope(), "par_err")).isNull();

        // worker_c 回报 KILLED -> 归位 CANCELLED，随后执行 par_err 并整体收敛 FAILED
        clock.advanceMillis(100L);
        AdvanceResult r3 = engine.advance(
            r2.envelope(),
            flow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, env.execution().getId(), workerC.getId(), 1, State.Type.KILLED, Map.of(), "interrupted", clock.nowMillis()),
            Map.of()
        );
        assertThat(r3.terminalReached()).isTrue();
        assertThat(findTaskRunByTaskId(r3.envelope(), "worker_c").getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
        assertThat(findTaskRunByTaskId(r3.envelope(), "par_err").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(r3.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.FAILED);
        assertTerminalInvariants(r3.envelope());
    }

    /**
     * 验证 Dag 默认 CONTINUE：路径 A 失败仅阻断依赖 A 的下游，无依赖路径 B 照常执行完毕后再整体收敛 FAILED（CMB-25）。
     */
    @Test
    void shouldBlockOnlyDependentDownstreamInDagContinueMode() {
        FlowWithSource flow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("dag-continue")
            .revision(1)
            .tasks(List.of(
                Dag.builder()
                    .id("dag")
                    .type(Dag.class.getName())
                    .tasks(List.of(
                        Dag.DagTask.builder().task(StubAsyncTask.builder().id("a1").type(StubAsyncTask.class.getName()).build()).build(),
                        Dag.DagTask.builder().task(Return.builder().id("a2").type(Return.class.getName()).format(Property.ofValue("a2")).build()).dependsOn(List.of("a1")).build(),
                        Dag.DagTask.builder().task(StubAsyncTask.builder().id("b1").type(StubAsyncTask.class.getName()).build()).build(),
                        Dag.DagTask.builder().task(Return.builder().id("b2").type(Return.class.getName()).format(Property.ofValue("b2")).build()).dependsOn(List.of("b1")).build()
                    ))
                    .build()
            ))
            .build();

        ExecutionEnvelope env = newEnvelope(flow, Map.of());
        AdvanceResult r1 = engine.advance(env, flow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, env.execution().getId(), clock.nowMillis()), Map.of());
        TaskRun a1 = findTaskRunByTaskId(r1.envelope(), "a1");
        TaskRun b1 = findTaskRunByTaskId(r1.envelope(), "b1");

        // a1 失败 -> a2 被阻断，但 b1 继续等待
        clock.advanceMillis(50L);
        AdvanceResult r2 = engine.advance(
            r1.envelope(),
            flow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, env.execution().getId(), a1.getId(), 1, State.Type.FAILED, Map.of(), "a1-err", clock.nowMillis()),
            Map.of()
        );
        assertThat(r2.terminalReached()).isFalse();
        assertThat(findTaskRunByTaskId(r2.envelope(), "a2")).isNull();

        // b1 成功 -> 触发无阻碍下游 b2 执行至 SUCCESS，随后整个 DAG 收敛 FAILED
        clock.advanceMillis(50L);
        AdvanceResult r3 = engine.advance(
            r2.envelope(),
            flow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, env.execution().getId(), b1.getId(), 1, State.Type.SUCCESS, Map.of(), null, clock.nowMillis()),
            Map.of()
        );
        assertThat(r3.terminalReached()).isTrue();
        assertThat(findTaskRunByTaskId(r3.envelope(), "b2").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(findTaskRunByTaskId(r3.envelope(), "a2")).isNull();
        assertThat(r3.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.FAILED);
        assertTerminalInvariants(r3.envelope());
    }

    /**
     * 验证三级重试前置（步骤 > 父容器 > 流程）、优先于 allowFailure 与 errors、
     * ≤30s 短退避走 TASK_DELAYED、>30s 长退避走 SCHEDULE_DELAY、warningOnRetry 降级 WARNING（ERR-04~09）。
     */
    @Test
    void shouldHonorThreeLevelRetryPrecedenceShortAndLongBackoffAndWarningOnRetry() {
        Constant flowRetry = Constant.builder().interval(Duration.ofSeconds(60)).maxAttempts(2).build();
        Constant parentRetry = Constant.builder().interval(Duration.ofSeconds(45)).maxAttempts(2).build();
        Constant taskShortRetry = Constant.builder().interval(Duration.ofSeconds(5)).maxAttempts(2).warningOnRetry(true).build();

        FlowWithSource flow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("retry-precedence")
            .revision(1)
            .retry(flowRetry)
            .tasks(List.of(
                Sequential.builder()
                    .id("seq")
                    .type(Sequential.class.getName())
                    .retry(parentRetry)
                    .tasks(List.of(
                        StubAsyncTask.builder()
                            .id("short_step")
                            .type(StubAsyncTask.class.getName())
                            .retry(taskShortRetry)
                            .allowFailure(true)
                            .build(),
                        StubAsyncTask.builder()
                            .id("inherited_long_step")
                            .type(StubAsyncTask.class.getName())
                            .build()
                    ))
                    .errors(List.of(
                        Return.builder().id("seq_err").type(Return.class.getName()).format(Property.ofValue("err")).build()
                    ))
                    .build()
            ))
            .build();

        ExecutionEnvelope env = newEnvelope(flow, Map.of());
        AdvanceResult r1 = engine.advance(env, flow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, env.execution().getId(), clock.nowMillis()), Map.of());
        TaskRun shortRun = findTaskRunByTaskId(r1.envelope(), "short_step");

        // short_step 第 1 次失败 -> 命中步骤级 5s 短退避 TASK_DELAYED，绝不先降级 allowFailure 或触发 seq_err
        clock.advanceMillis(100L);
        AdvanceResult r2 = engine.advance(
            r1.envelope(),
            flow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, env.execution().getId(), shortRun.getId(), 1, State.Type.FAILED, Map.of(), "transient", clock.nowMillis()),
            Map.of()
        );
        assertThat(r2.terminalReached()).isFalse();
        assertThat(findTaskRunByTaskId(r2.envelope(), "short_step").getState().getCurrent()).isEqualTo(State.Type.RETRYING);
        assertThat(findTaskRunByTaskId(r2.envelope(), "seq_err")).isNull();
        assertThat(r2.outboundActions()).singleElement().satisfies(a -> {
            assertThat(a.kind()).isEqualTo(OutboundAction.Kind.TASK_DELAYED);
            assertThat(a.taskEvent().attempt()).isEqualTo(2);
            assertThat(a.deliverAtMillis()).isEqualTo(clock.nowMillis() + 5_000L);
        });

        // short_step 第 2 次成功 -> warningOnRetry=true 降级为 WARNING 并推进 inherited_long_step
        clock.advanceMillis(5_000L);
        AdvanceResult r3 = engine.advance(
            r2.envelope(),
            flow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, env.execution().getId(), shortRun.getId(), 2, State.Type.SUCCESS, Map.of(), null, clock.nowMillis()),
            Map.of()
        );
        assertThat(findTaskRunByTaskId(r3.envelope(), "short_step").getState().getCurrent()).isEqualTo(State.Type.WARNING);
        TaskRun longRun = findTaskRunByTaskId(r3.envelope(), "inherited_long_step");
        assertThat(longRun).isNotNull();

        // inherited_long_step 继承父容器 45s (>30s) 长退避 -> 产出 SCHEDULE_DELAY
        clock.advanceMillis(100L);
        AdvanceResult r4 = engine.advance(
            r3.envelope(),
            flow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, env.execution().getId(), longRun.getId(), 1, State.Type.FAILED, Map.of(), "slow-err", clock.nowMillis()),
            Map.of()
        );
        OutboundAction delayAction = r4.outboundActions().stream()
            .filter(a -> a.kind() == OutboundAction.Kind.SCHEDULE_DELAY)
            .findFirst()
            .orElseThrow();
        assertThat(delayAction.delayRequest().fireAtMillis()).isEqualTo(clock.nowMillis() + 45_000L);

        // 长退避到期 DELAY_FIRED -> 重新派发 attempt=2，成功后整体因前面 warningOnRetry 收敛为 WARNING
        clock.advanceMillis(45_000L);
        AdvanceResult r5 = engine.advance(
            r4.envelope(),
            flow,
            FlowAdvanceEvent.delayFired(StringUtil.newId(), TENANT, env.execution().getId(), longRun.getId(), delayAction.delayRequest().delayId(), clock.nowMillis()),
            Map.of()
        );
        assertThat(r5.outboundActions()).anyMatch(a -> a.kind() == OutboundAction.Kind.TASK && a.taskEvent().attempt() == 2);

        clock.advanceMillis(100L);
        AdvanceResult r6 = engine.advance(
            r5.envelope(),
            flow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, env.execution().getId(), longRun.getId(), 2, State.Type.SUCCESS, Map.of(), null, clock.nowMillis()),
            Map.of()
        );
        assertThat(r6.terminalReached()).isTrue();
        assertThat(r6.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.WARNING);
        assertTerminalInvariants(r6.envelope());
    }

    /**
     * 验证 CREATE_NEW_EXECUTION 重试退避进入 RETRIED，且退避窗口内允许 kill() 取消延迟并转 KILLED（ERR-08/INT-11）。
     */
    @Test
    void shouldAllowKillingRetriedExecutionDuringNewExecutionBackoffWindow() {
        Constant newExecRetry = Constant.builder()
            .interval(Duration.ofSeconds(60))
            .maxAttempts(3)
            .behavior(AbstractRetry.Behavior.CREATE_NEW_EXECUTION)
            .build();
        FlowWithSource flow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("retry-new-exec")
            .revision(1)
            .retry(newExecRetry)
            .tasks(List.of(Fail.builder().id("always_fail").type(Fail.class.getName()).build()))
            .build();

        ExecutionEnvelope env = newEnvelope(flow, Map.of());
        AdvanceResult r1 = engine.advance(env, flow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, env.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(r1.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.RETRIED);
        OutboundAction scheduled = r1.outboundActions().stream()
            .filter(a -> a.kind() == OutboundAction.Kind.SCHEDULE_DELAY)
            .findFirst()
            .orElseThrow();

        // 退避窗口内 kill -> 取消延迟并转 KILLED
        clock.advanceMillis(5_000L);
        AdvanceResult r2 = engine.applyControl(
            r1.envelope(),
            flow,
            ControlIntent.kill(StringUtil.newId(), "admin", clock.nowMillis()),
            List.of()
        );
        assertThat(r2.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.KILLED);
        assertThat(r2.terminalReached()).isTrue();
        assertThat(r2.outboundActions()).anyMatch(a ->
            a.kind() == OutboundAction.Kind.CANCEL_DELAY
                && scheduled.delayRequest().workflowId().equals(a.cancelWorkflowId())
        );

        // QUEUED 实例直接 kill -> 清除 queuedSeq、转 KILLED 并置 terminalReached=true（支持同步 Subflow/Webhook 终态联动）
        ExecutionEnvelope queuedBase = newEnvelope(flow, Map.of());
        Execution queuedExecution = queuedBase.execution().toBuilder()
            .state(new State(State.Type.QUEUED, List.of(new State.History(State.Type.QUEUED, Instant.ofEpochMilli(clock.nowMillis())))))
            .build();
        ExecutionEnvelope queuedEnv = ExecutionEnvelope.from(
            queuedExecution,
            queuedBase.kind(),
            queuedBase.parentExecutionId(),
            queuedBase.originalExecutionId(),
            queuedBase.parentTaskRunId(),
            queuedBase.loopRun(),
            42L,
            true,
            queuedBase.outputs(),
            queuedBase.startDate(),
            queuedBase.endDate(),
            queuedBase.updatedAt(),
            queuedBase.snapshot(),
            queuedBase.pendingActions(),
            queuedBase.recentEventIds()
        );
        AdvanceResult rQueuedKill = engine.applyControl(
            queuedEnv,
            flow,
            ControlIntent.kill(StringUtil.newId(), "admin", clock.nowMillis()),
            List.of()
        );
        assertThat(rQueuedKill.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.KILLED);
        assertThat(rQueuedKill.envelope().queuedSeq()).isNull();
        assertThat(rQueuedKill.terminalReached()).isTrue();

        // 原到期信号到达 -> 终态不可变，静默丢弃且绝不派生新实例
        clock.advanceMillis(60_000L);
        AdvanceResult r3 = engine.advance(
            r2.envelope(),
            flow,
            FlowAdvanceEvent.delayFired(StringUtil.newId(), TENANT, env.execution().getId(), null, scheduled.delayRequest().delayId(), clock.nowMillis()),
            Map.of()
        );
        assertThat(r3.changed()).isFalse();
        assertThat(r3.childExecutions()).isEmpty();
        assertThat(r3.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.KILLED);
    }

    /**
     * 验证 Loop 保留重复元素不隐式去重、支持 3 层嵌套 LoopRunMeta 祖先栈上下文穿透以及 Loop 内 Exit 穿透父执行（CTL-12/CMB-16/CMB-34）。
     */
    @Test
    void shouldPreserveDuplicateLoopItemsSupportThreeLevelNestingAndPropagateLoopExit() {
        FlowWithSource flow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("nested-loop")
            .revision(1)
            .tasks(List.of(
                Loop.builder()
                    .id("outer")
                    .type(Loop.class.getName())
                    .values(List.of("dup", "dup", "unique"))
                    .concurrencyLimit(2)
                    .tasks(List.of(
                        Loop.builder()
                            .id("middle")
                            .type(Loop.class.getName())
                            .values(List.of("m1"))
                            .tasks(List.of(
                                Loop.builder()
                                    .id("inner")
                                    .type(Loop.class.getName())
                                    .values(List.of("i1"))
                                    .tasks(List.of(
                                        Return.builder()
                                            .id("combo")
                                            .type(Return.class.getName())
                                            .format(Property.ofValue("{{ item.parents[0].value }}-{{ item.parent.value }}-{{ item.value }}"))
                                            .build()
                                    ))
                                    .outputs(List.of(
                                        Output.builder().id("path").type(Type.STRING).value("{{ outputs.combo.value }}").build()
                                    ))
                                    .build()
                            ))
                            .build()
                    ))
                    .build()
            ))
            .build();

        // 1. 顶层 Loop 并发度 2：先派生第 0、1 轮（均为 "dup"，证明未去重）
        ExecutionEnvelope rootEnv = newEnvelope(flow, Map.of());
        AdvanceResult r1 = engine.advance(rootEnv, flow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, rootEnv.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(r1.childExecutions()).hasSize(2);
        assertThat(r1.childExecutions().get(0).loopRun().value()).isEqualTo("dup");
        assertThat(r1.childExecutions().get(1).loopRun().value()).isEqualTo("dup");

        // 2. 逐层推进第 1 层 -> 第 2 层 -> 第 3 层，验证 3 层祖先栈穿透渲染 "dup-m1-i1"
        ChildExecutionSpec lvl1Spec = r1.childExecutions().get(0);
        ExecutionEnvelope lvl1Env = newChildEnvelope(flow, lvl1Spec);
        AdvanceResult lvl1Res = engine.advance(lvl1Env, flow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, lvl1Spec.executionId(), clock.nowMillis()), Map.of());
        assertThat(lvl1Res.childExecutions()).hasSize(1);
        ChildExecutionSpec lvl2Spec = lvl1Res.childExecutions().getFirst();
        assertThat(lvl2Spec.loopRun().depth()).isEqualTo(2);

        ExecutionEnvelope lvl2Env = newChildEnvelope(flow, lvl2Spec);
        AdvanceResult lvl2Res = engine.advance(lvl2Env, flow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, lvl2Spec.executionId(), clock.nowMillis()), Map.of());
        assertThat(lvl2Res.childExecutions()).hasSize(1);
        ChildExecutionSpec lvl3Spec = lvl2Res.childExecutions().getFirst();
        assertThat(lvl3Spec.loopRun().depth()).isEqualTo(3);

        ExecutionEnvelope lvl3Env = newChildEnvelope(flow, lvl3Spec);
        AdvanceResult lvl3Res = engine.advance(lvl3Env, flow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, lvl3Spec.executionId(), clock.nowMillis()), Map.of());
        assertThat(lvl3Res.terminalReached()).isTrue();
        assertThat(lvl3Res.envelope().outputs()).containsEntry("path", "dup-m1-i1");

        // 3. 验证 Loop 内触发 Exit(CANCELLED) 穿透父执行并向其余运行子执行发 CHILD_KILL
        TaskRun outerRun = findTaskRunByTaskId(r1.envelope(), "outer");
        String child0Id = r1.childExecutions().get(0).executionId();
        String child1Id = r1.childExecutions().get(1).executionId();
        clock.advanceMillis(100L);
        AdvanceResult exitProp = engine.advance(
            r1.envelope(),
            flow,
            FlowAdvanceEvent.loopEnded(
                StringUtil.newId(),
                TENANT,
                rootEnv.execution().getId(),
                outerRun.getId(),
                child0Id,
                State.Type.CANCELLED,
                Map.of("__flow_exit_state", State.Type.CANCELLED.name()),
                clock.nowMillis()
            ),
            Map.of()
        );
        assertThat(exitProp.outboundActions()).anyMatch(a ->
            a.kind() == OutboundAction.Kind.ADVANCE
                && a.advanceEvent().type() == FlowAdvanceEvent.Type.CHILD_KILL
                && child1Id.equals(a.advanceEvent().executionId())
        );

        // 其余迭代回报 KILLED 后，父执行穿透收敛为 CANCELLED 且不再派生第 3 个元素 "unique"
        clock.advanceMillis(100L);
        AdvanceResult parentDone = engine.advance(
            exitProp.envelope(),
            flow,
            FlowAdvanceEvent.loopEnded(
                StringUtil.newId(),
                TENANT,
                rootEnv.execution().getId(),
                outerRun.getId(),
                child1Id,
                State.Type.KILLED,
                Map.of(),
                clock.nowMillis()
            ),
            Map.of()
        );
        assertThat(parentDone.terminalReached()).isTrue();
        assertThat(parentDone.childExecutions()).isEmpty();
        assertThat(parentDone.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
        assertTerminalInvariants(parentDone.envelope());
    }

    /**
     * 验证 LoopUntil 最后一轮退出条件求值为真优先于超限失败，以及超限失败时触发自身 errors/finally（CTL-20）。
     */
    @Test
    void shouldPrioritizeLoopUntilExitConditionOverMaxReachedAndRunOwnHandlersOnFail() {
        // 场景 A：maxIterations=2, failOnMaxReached=true，第 2 轮退出条件求值为真 -> 必须收敛 SUCCESS
        FlowWithSource exitWinsFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("loop-until-exit-wins")
            .revision(1)
            .tasks(List.of(
                LoopUntil.builder()
                    .id("poll")
                    .type(LoopUntil.class.getName())
                    .condition(Property.ofValue("{{ outputs.poll.iterationCount == 2 }}"))
                    .failOnMaxReached(Property.ofValue(true))
                    .checkFrequency(LoopUntil.CheckFrequency.builder()
                        .maxIterations(Property.ofValue(2))
                        .interval(Property.ofValue(Duration.ofSeconds(10)))
                        .build())
                    .tasks(List.of(
                        Return.builder().id("step").type(Return.class.getName()).format(Property.ofValue("iter-{{ outputs.poll.iterationCount }}")).build()
                    ))
                    .build()
            ))
            .build();

        ExecutionEnvelope envA = newEnvelope(exitWinsFlow, Map.of());
        AdvanceResult a1 = engine.advance(envA, exitWinsFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, envA.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(a1.terminalReached()).isFalse();
        OutboundAction delayA = a1.outboundActions().stream().filter(a -> a.kind() == OutboundAction.Kind.SCHEDULE_DELAY).findFirst().orElseThrow();
        clock.advanceMillis(10_000L);
        AdvanceResult a2 = engine.advance(
            a1.envelope(),
            exitWinsFlow,
            FlowAdvanceEvent.delayFired(StringUtil.newId(), TENANT, envA.execution().getId(), delayA.delayRequest().taskRunId(), delayA.delayRequest().delayId(), clock.nowMillis()),
            Map.of()
        );
        assertThat(a2.terminalReached()).isTrue();
        assertThat(a2.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertTerminalInvariants(a2.envelope());

        // 场景 B：maxIterations=1, failOnMaxReached=true，条件始终为假 -> 触发自身 errors 与 finally 并收敛 FAILED
        FlowWithSource maxFailFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("loop-until-max-fail")
            .revision(1)
            .tasks(List.of(
                LoopUntil.builder()
                    .id("poll")
                    .type(LoopUntil.class.getName())
                    .condition(Property.ofValue("{{ false }}"))
                    .failOnMaxReached(Property.ofValue(true))
                    .checkFrequency(LoopUntil.CheckFrequency.builder().maxIterations(Property.ofValue(1)).build())
                    .tasks(List.of(
                        Return.builder().id("step").type(Return.class.getName()).format(Property.ofValue("once")).build()
                    ))
                    .errors(List.of(
                        Return.builder().id("poll_err").type(Return.class.getName()).format(Property.ofValue("err")).build()
                    ))
                    ._finally(List.of(
                        Return.builder().id("poll_fin").type(Return.class.getName()).format(Property.ofValue("fin")).build()
                    ))
                    .build()
            ))
            .build();

        ExecutionEnvelope envB = newEnvelope(maxFailFlow, Map.of());
        AdvanceResult b1 = engine.advance(envB, maxFailFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, envB.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(b1.terminalReached()).isTrue();
        assertThat(b1.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.FAILED);
        assertThat(findTaskRunByTaskId(b1.envelope(), "poll_err").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(findTaskRunByTaskId(b1.envelope(), "poll_fin").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertTerminalInvariants(b1.envelope());
    }

    /**
     * 验证并行多 Pause 定向恢复、onResume 输入校验、resumed.by 身份记录、重复恢复拦截、
     * 过期 DELAY_FIRED 幂等丢弃与全部分支恢复后的汇聚收敛（CMB-01/CTL-23/24/29/INT-21）。
     */
    @Test
    void shouldSupportParallelPauseTargetedResumeInputValidationAndDiscardStaleTimer() {
        FlowWithSource flow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("parallel-multi-pause")
            .revision(1)
            .tasks(List.of(
                Parallel.builder()
                    .id("par")
                    .type(Parallel.class.getName())
                    .tasks(List.of(
                        Pause.builder()
                            .id("pause_a")
                            .type(Pause.class.getName())
                            .pauseDuration(Property.ofValue(Duration.ofMinutes(10)))
                            .build(),
                        Pause.builder()
                            .id("pause_b")
                            .type(Pause.class.getName())
                            .pauseDuration(Property.ofValue(Duration.ofMinutes(10)))
                            .onResume(List.of(
                                StringInput.builder().id("approverNote").type(Type.STRING).required(true).build()
                            ))
                            .build()
                    ))
                    .build(),
                Return.builder()
                    .id("join")
                    .type(Return.class.getName())
                    .format(Property.ofValue("{{ outputs.pause_b.onResume.approverNote }}:{{ outputs.pause_b.resumed.by }}"))
                    .build()
            ))
            .build();

        ExecutionEnvelope env = newEnvelope(flow, Map.of());
        AdvanceResult r1 = engine.advance(env, flow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, env.execution().getId(), clock.nowMillis()), Map.of());
        TaskRun pauseA = findTaskRunByTaskId(r1.envelope(), "pause_a");
        TaskRun pauseB = findTaskRunByTaskId(r1.envelope(), "pause_b");
        OutboundAction delayB = r1.outboundActions().stream()
            .filter(a -> a.kind() == OutboundAction.Kind.SCHEDULE_DELAY && pauseB.getId().equals(a.delayRequest().taskRunId()))
            .findFirst()
            .orElseThrow();

        // 1. 缺必填 onResume 输入 -> 同步拒绝抛 ConstraintViolationException
        assertThatThrownBy(() -> engine.applyControl(
            r1.envelope(),
            flow,
            ControlIntent.resume(StringUtil.newId(), "alice", pauseB.getId(), Map.of(), clock.nowMillis()),
            List.of()
        )).isInstanceOf(ConstraintViolationException.class);

        // 2. 合法定向恢复 pause_b -> 取消 B 定时器，外层因 pause_a 仍 PAUSED 保持 PAUSED
        clock.advanceMillis(100L);
        AdvanceResult r2 = engine.applyControl(
            r1.envelope(),
            flow,
            ControlIntent.resume(StringUtil.newId(), "alice", pauseB.getId(), Map.of("approverNote", "LGTM"), clock.nowMillis()),
            List.of()
        );
        assertThat(r2.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.PAUSED);
        assertThat(r2.outboundActions()).anyMatch(a -> a.kind() == OutboundAction.Kind.CANCEL_DELAY && delayB.delayRequest().workflowId().equals(a.cancelWorkflowId()));

        // 3. 并发重复恢复 pause_b -> 同步抛 IllegalStateException
        assertThatThrownBy(() -> engine.applyControl(
            r2.envelope(),
            flow,
            ControlIntent.resume(StringUtil.newId(), "bob", pauseB.getId(), Map.of("approverNote", "DUP"), clock.nowMillis()),
            List.of()
        )).isInstanceOf(IllegalStateException.class);

        // 4. 推进 B 的 RESUME_ADVANCE -> pause_b 完成但 join 仍不触发
        FlowAdvanceEvent resumeBEvt = r2.outboundActions().stream()
            .filter(a -> a.kind() == OutboundAction.Kind.ADVANCE)
            .map(OutboundAction::advanceEvent)
            .findFirst()
            .orElseThrow();
        AdvanceResult r3 = engine.advance(r2.envelope(), flow, resumeBEvt, Map.of());
        assertThat(findTaskRunByTaskId(r3.envelope(), "pause_b").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(findTaskRunByTaskId(r3.envelope(), "join")).isNull();
        assertThat(r3.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.PAUSED);

        // 5. 过期 DELAY_FIRED(delayB) 到达 -> 幂等丢弃
        AdvanceResult stale = engine.advance(
            r3.envelope(),
            flow,
            FlowAdvanceEvent.delayFired(StringUtil.newId(), TENANT, env.execution().getId(), pauseB.getId(), delayB.delayRequest().delayId(), clock.nowMillis()),
            Map.of()
        );
        assertThat(stale.changed()).isFalse();

        // 6. 恢复 pause_a -> 汇聚并执行 join，准确读取 onResume 与 resumed.by
        clock.advanceMillis(100L);
        AdvanceResult r4 = engine.applyControl(
            r3.envelope(),
            flow,
            ControlIntent.resume(StringUtil.newId(), "carol", pauseA.getId(), Map.of(), clock.nowMillis()),
            List.of()
        );
        assertThat(r4.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.RESTARTED);
        FlowAdvanceEvent resumeAEvt = r4.outboundActions().stream()
            .filter(a -> a.kind() == OutboundAction.Kind.ADVANCE)
            .map(OutboundAction::advanceEvent)
            .findFirst()
            .orElseThrow();
        AdvanceResult r5 = engine.advance(r4.envelope(), flow, resumeAEvt, Map.of());
        assertThat(r5.terminalReached()).isTrue();
        assertThat(r5.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(findTaskRunByTaskId(r5.envelope(), "join").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertTerminalInvariants(r5.envelope());
    }

    /**
     * 验证并行分支非终止 Exit(CANCELLED) 中断全部未终结兄弟待回报后收敛 CANCELLED（CMB-36），
     * 以及 Subflow 以 KILLED/CANCELLED 终结且 transmitFailed=true 时统一向上收敛 FAILED（CTL-31/INT-13）。
     */
    @Test
    void shouldHandleParallelExitSiblingInterruptAndSubflowKilledPropagation() {
        // 1. 并行 Exit(CANCELLED) 中断在途兄弟并收敛 CANCELLED
        FlowWithSource exitFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("parallel-exit")
            .revision(1)
            .tasks(List.of(
                Parallel.builder()
                    .id("par")
                    .type(Parallel.class.getName())
                    .tasks(List.of(
                        StubAsyncTask.builder().id("slow_worker").type(StubAsyncTask.class.getName()).build(),
                        Exit.builder().id("early_cancel").type(Exit.class.getName()).state(Property.ofValue(Exit.ExitState.CANCELLED)).build()
                    ))
                    .build()
            ))
            .build();
        ExecutionEnvelope exitEnv = newEnvelope(exitFlow, Map.of());
        AdvanceResult e1 = engine.advance(exitEnv, exitFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, exitEnv.execution().getId(), clock.nowMillis()), Map.of());
        TaskRun slowRun = findTaskRunByTaskId(e1.envelope(), "slow_worker");
        assertThat(e1.terminalReached()).isFalse();
        assertThat(e1.outboundActions()).anyMatch(a ->
            a.kind() == OutboundAction.Kind.BROADCAST_CONTROL
                && a.controlEvent().taskRunIds().contains(slowRun.getId())
        );
        clock.advanceMillis(50L);
        AdvanceResult e2 = engine.advance(
            e1.envelope(),
            exitFlow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, exitEnv.execution().getId(), slowRun.getId(), 1, State.Type.KILLED, Map.of(), null, clock.nowMillis()),
            Map.of()
        );
        assertThat(e2.terminalReached()).isTrue();
        assertThat(findTaskRunByTaskId(e2.envelope(), "slow_worker").getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
        assertThat(e2.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
        assertTerminalInvariants(e2.envelope());

        // 2. 同步 Subflow 返回 KILLED 且 transmitFailed=true -> 统一向上收敛 FAILED
        FlowWithSource subFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("parent-subflow")
            .revision(1)
            .tasks(List.of(
                Subflow.builder().id("call_sub").type(Subflow.class.getName()).flowId("child-flow").wait(true).transmitFailed(true).build(),
                Return.builder().id("after_sub").type(Return.class.getName()).format(Property.ofValue("never")).build()
            ))
            .build();
        ExecutionEnvelope subEnv = newEnvelope(subFlow, Map.of());
        AdvanceResult s1 = engine.advance(subEnv, subFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, subEnv.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(s1.childExecutions()).hasSize(1);
        TaskRun callSubRun = findTaskRunByTaskId(s1.envelope(), "call_sub");
        clock.advanceMillis(100L);
        AdvanceResult s2 = engine.advance(
            s1.envelope(),
            subFlow,
            FlowAdvanceEvent.subflowEnded(
                StringUtil.newId(),
                TENANT,
                subEnv.execution().getId(),
                callSubRun.getId(),
                s1.childExecutions().getFirst().executionId(),
                State.Type.KILLED,
                Map.of(),
                clock.nowMillis()
            ),
            Map.of()
        );
        assertThat(s2.terminalReached()).isTrue();
        assertThat(findTaskRunByTaskId(s2.envelope(), "call_sub").getState().getCurrent()).isEqualTo(State.Type.FAILED);
        assertThat(findTaskRunByTaskId(s2.envelope(), "after_sub")).isNull();
        assertThat(s2.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.FAILED);
        assertTerminalInvariants(s2.envelope());
    }

    /**
     * 验证失败实例原位 restart 新版结构兼容性校验（移除已成功步骤同步拒绝，兼容新版复用编号续跑）
     * 以及终态不可变守卫与 afterExecution 尾步放行（INT-15/18/24/25/CMB-31）。
     */
    @Test
    void shouldValidateRestartRevisionCompatibilityAndEnforceTerminalImmutabilityWithAfterExecution() {
        FlowWithSource v1 = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("restartable")
            .revision(1)
            .tasks(List.of(
                Return.builder().id("step1").type(Return.class.getName()).format(Property.ofValue("s1")).build(),
                Fail.builder().id("step2").type(Fail.class.getName()).build()
            ))
            .afterExecution(List.of(
                StubAsyncTask.builder().id("cleanup").type(StubAsyncTask.class.getName()).build()
            ))
            .build();

        ExecutionEnvelope env = newEnvelope(v1, Map.of());
        AdvanceResult failed = engine.advance(env, v1, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, env.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(failed.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.FAILED);
        TaskRun cleanupRun = findTaskRunByTaskId(failed.envelope(), "cleanup");
        assertThat(cleanupRun).isNotNull();

        // 1. 不兼容新版本（移除了已成功的 step1）-> 同步抛 IllegalStateException
        FlowWithSource incompatibleV2 = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("restartable")
            .revision(2)
            .tasks(List.of(
                Return.builder().id("step2").type(Return.class.getName()).format(Property.ofValue("fixed")).build()
            ))
            .build();
        assertThatThrownBy(() -> engine.applyControl(
            failed.envelope(),
            v1,
            ControlIntent.restart(StringUtil.newId(), "ops", incompatibleV2, clock.nowMillis()),
            List.of()
        )).isInstanceOf(IllegalStateException.class);

        // 2. 兼容新版本（保留 step1，把 step2 改为 Return）-> 原位复用编号更新 revision=2，经 FAILED -> RESTARTED 续跑成功
        FlowWithSource compatibleV2 = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("restartable")
            .revision(2)
            .tasks(List.of(
                Return.builder().id("step1").type(Return.class.getName()).format(Property.ofValue("s1")).build(),
                Return.builder().id("step2").type(Return.class.getName()).format(Property.ofValue("fixed")).build()
            ))
            .afterExecution(List.of(
                StubAsyncTask.builder().id("cleanup").type(StubAsyncTask.class.getName()).build()
            ))
            .build();

        clock.advanceMillis(100L);
        AdvanceResult restarted = engine.applyControl(
            failed.envelope(),
            v1,
            ControlIntent.restart(StringUtil.newId(), "ops", compatibleV2, clock.nowMillis()),
            List.of()
        );
        assertThat(restarted.envelope().execution().getId()).isEqualTo(env.execution().getId());
        assertThat(restarted.envelope().execution().getFlowRevision()).isEqualTo(2);
        assertThat(restarted.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.RESTARTED);

        FlowAdvanceEvent restartAdv = restarted.outboundActions().stream()
            .filter(a -> a.kind() == OutboundAction.Kind.ADVANCE)
            .map(OutboundAction::advanceEvent)
            .findFirst()
            .orElseThrow();
        clock.advanceMillis(100L);
        AdvanceResult succeeded = engine.advance(restarted.envelope(), compatibleV2, restartAdv, Map.of());
        assertThat(succeeded.terminalReached()).isTrue();
        assertThat(succeeded.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);

        // 3. 终态不可变守卫：普通迟到事件被丢弃，但 afterExecution 尾步回报被允许收敛自身且不篡改主终态
        TaskRun step2Run = findTaskRunByTaskId(succeeded.envelope(), "step2");
        AdvanceResult lateResult = engine.advance(
            succeeded.envelope(),
            compatibleV2,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, env.execution().getId(), step2Run.getId(), 1, State.Type.FAILED, Map.of(), "late", clock.nowMillis()),
            Map.of()
        );
        assertThat(lateResult.changed()).isFalse();
        assertThat(lateResult.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);

        TaskRun afterCleanupRun = findTaskRunByTaskId(succeeded.envelope(), "cleanup");
        AdvanceResult afterDone = engine.advance(
            succeeded.envelope(),
            compatibleV2,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, env.execution().getId(), afterCleanupRun.getId(), 1, State.Type.SUCCESS, Map.of(), null, clock.nowMillis()),
            Map.of()
        );
        assertThat(afterDone.changed()).isTrue();
        assertThat(afterDone.terminalReached()).isFalse();
        assertThat(afterDone.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(findTaskRunByTaskId(afterDone.envelope(), "cleanup").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);

        // 4. 非 FAILED 态拒绝 restart，终态 kill 幂等返回无副作用
        assertThatThrownBy(() -> engine.applyControl(
            afterDone.envelope(),
            compatibleV2,
            ControlIntent.restart(StringUtil.newId(), "ops", compatibleV2, clock.nowMillis()),
            List.of()
        )).isInstanceOf(IllegalStateException.class);

        AdvanceResult killIdempotent = engine.applyControl(
            afterDone.envelope(),
            compatibleV2,
            ControlIntent.kill(StringUtil.newId(), "ops", clock.nowMillis()),
            List.of()
        );
        assertThat(killIdempotent.changed()).isFalse();
        assertThat(killIdempotent.outboundActions()).isEmpty();
        assertThat(killIdempotent.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertTerminalInvariants(afterDone.envelope());
    }

    /**
     * 验证 Pause 超时行为（WARN/FAIL/CANCEL）、Sleep 延迟与中途终止取消延迟、
     * 主动 pause()/resume() 与非法状态同步抛异常（CTL-26~29/INT-01~03）。
     */
    @Test
    void shouldHandlePauseTimeoutBehaviorsSleepCancelAndManualPauseControl() {
        // 1. Pause 超时 behavior = WARN
        FlowWithSource warnFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("pause-warn")
            .revision(1)
            .tasks(List.of(
                Pause.builder()
                    .id("p_warn")
                    .type(Pause.class.getName())
                    .pauseDuration(Property.ofValue(Duration.ofSeconds(30)))
                    .behavior(Property.ofValue(Pause.Behavior.WARN))
                    .build(),
                Return.builder().id("after_warn").type(Return.class.getName()).format(Property.ofValue("ok")).build()
            ))
            .build();
        ExecutionEnvelope wEnv = newEnvelope(warnFlow, Map.of());
        AdvanceResult w1 = engine.advance(wEnv, warnFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, wEnv.execution().getId(), clock.nowMillis()), Map.of());
        OutboundAction wDelay = w1.outboundActions().stream().filter(a -> a.kind() == OutboundAction.Kind.SCHEDULE_DELAY).findFirst().orElseThrow();
        clock.advanceMillis(30_000L);
        AdvanceResult w2 = engine.advance(
            w1.envelope(),
            warnFlow,
            FlowAdvanceEvent.delayFired(StringUtil.newId(), TENANT, wEnv.execution().getId(), wDelay.delayRequest().taskRunId(), wDelay.delayRequest().delayId(), clock.nowMillis()),
            Map.of()
        );
        assertThat(w2.terminalReached()).isTrue();
        assertThat(w2.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.WARNING);
        assertThat(findTaskRunByTaskId(w2.envelope(), "after_warn").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertTerminalInvariants(w2.envelope());

        // 2. Sleep 登记延迟 + 中途 kill 取消延迟并收敛 KILLED
        FlowWithSource sleepFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("sleep-kill")
            .revision(1)
            .tasks(List.of(
                Sleep.builder().id("s1").type(Sleep.class.getName()).duration(Property.ofValue(Duration.ofMinutes(2))).build()
            ))
            .build();
        ExecutionEnvelope sEnv = newEnvelope(sleepFlow, Map.of());
        AdvanceResult s1 = engine.advance(sEnv, sleepFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, sEnv.execution().getId(), clock.nowMillis()), Map.of());
        OutboundAction sDelay = s1.outboundActions().stream().filter(a -> a.kind() == OutboundAction.Kind.SCHEDULE_DELAY).findFirst().orElseThrow();
        clock.advanceMillis(1_000L);
        AdvanceResult sKilled = engine.applyControl(s1.envelope(), sleepFlow, ControlIntent.kill(StringUtil.newId(), "op", clock.nowMillis()), List.of());
        assertThat(sKilled.terminalReached()).isTrue();
        assertThat(sKilled.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.KILLED);
        assertThat(sKilled.outboundActions()).anyMatch(a -> a.kind() == OutboundAction.Kind.CANCEL_DELAY && sDelay.delayRequest().workflowId().equals(a.cancelWorkflowId()));
        assertTerminalInvariants(sKilled.envelope());

        // 3. 主动 pause() 仅允许 RUNNING，阻断下一步，resume() 后经 RESTARTED 推进完成
        FlowWithSource manualPauseFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("manual-pause")
            .revision(1)
            .tasks(List.of(
                StubAsyncTask.builder().id("t1").type(StubAsyncTask.class.getName()).build(),
                Return.builder().id("t2").type(Return.class.getName()).format(Property.ofValue("done")).build()
            ))
            .build();
        ExecutionEnvelope mEnv = newEnvelope(manualPauseFlow, Map.of());
        // CREATED 态不允许 pause
        assertThatThrownBy(() -> engine.applyControl(mEnv, manualPauseFlow, ControlIntent.pause(StringUtil.newId(), "op", clock.nowMillis()), List.of()))
            .isInstanceOf(IllegalStateException.class);
        AdvanceResult m1 = engine.advance(mEnv, manualPauseFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, mEnv.execution().getId(), clock.nowMillis()), Map.of());
        AdvanceResult mPaused = engine.applyControl(m1.envelope(), manualPauseFlow, ControlIntent.pause(StringUtil.newId(), "op", clock.nowMillis()), List.of());
        assertThat(mPaused.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.PAUSED);

        // t1 完成后因主动暂停不启动 t2
        TaskRun t1Run = findTaskRunByTaskId(mPaused.envelope(), "t1");
        AdvanceResult m2 = engine.advance(
            mPaused.envelope(),
            manualPauseFlow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, mEnv.execution().getId(), t1Run.getId(), 1, State.Type.SUCCESS, Map.of(), null, clock.nowMillis()),
            Map.of()
        );
        assertThat(m2.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.PAUSED);
        assertThat(findTaskRunByTaskId(m2.envelope(), "t2")).isNull();

        // 恢复后执行 t2 并收敛 SUCCESS
        AdvanceResult mResumed = engine.applyControl(m2.envelope(), manualPauseFlow, ControlIntent.resume(StringUtil.newId(), "op", null, Map.of(), clock.nowMillis()), List.of());
        assertThat(mResumed.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.RESTARTED);
        FlowAdvanceEvent mResumeEvt = mResumed.outboundActions().getFirst().advanceEvent();
        AdvanceResult mDone = engine.advance(mResumed.envelope(), manualPauseFlow, mResumeEvt, Map.of());
        assertThat(mDone.terminalReached()).isTrue();
        assertThat(mDone.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(findTaskRunByTaskId(mDone.envelope(), "t2").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertTerminalInvariants(mDone.envelope());
    }

    /**
     * 验证 replay 派生新实例保留血缘与未受影响兄弟产出、AllowFailure 容器降级、
     * 永久错（retryable=false）跳过重试以及 Loop 500 轮 / Subflow 深度 10 护栏（INT-19/20/CMB-32/护栏）。
     */
    @Test
    void shouldSupportReplayGuardrailsAllowFailureAndPermanentNonRetryableErrors() {
        // 1. Parallel 单分支重放：保留未受影响兄弟 b1 的产出，仅重跑目标分支 b2
        FlowWithSource replayFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("replay-par")
            .revision(1)
            .tasks(List.of(
                Parallel.builder()
                    .id("par")
                    .type(Parallel.class.getName())
                    .tasks(List.of(
                        Return.builder().id("b1").type(Return.class.getName()).format(Property.ofValue("keep-b1")).build(),
                        Return.builder().id("b2").type(Return.class.getName()).format(Property.ofValue("rerun-b2")).build()
                    ))
                    .build(),
                Return.builder().id("after").type(Return.class.getName()).format(Property.ofValue("{{ outputs.b1.value }}+{{ outputs.b2.value }}")).build()
            ))
            .build();
        ExecutionEnvelope srcEnv = newEnvelope(replayFlow, Map.of());
        AdvanceResult srcDone = engine.advance(srcEnv, replayFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, srcEnv.execution().getId(), clock.nowMillis()), Map.of());
        TaskRun b2Run = findTaskRunByTaskId(srcDone.envelope(), "b2");
        String replayId = StringUtil.newId();
        clock.advanceMillis(100L);
        AdvanceResult replayed = engine.applyControl(
            srcDone.envelope(),
            replayFlow,
            ControlIntent.replay(StringUtil.newId(), "ops", b2Run.getId(), null, replayId, clock.nowMillis()),
            List.of()
        );
        assertThat(replayed.envelope().execution().getId()).isEqualTo(replayId);
        assertThat(replayed.envelope().parentExecutionId()).isEqualTo(srcEnv.execution().getId());
        assertThat(replayed.envelope().originalExecutionId()).isEqualTo(srcEnv.execution().getId());
        assertThat(findTaskRunByTaskId(replayed.envelope(), "b1").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(findTaskRunByTaskId(replayed.envelope(), "b2")).isNull();
        AdvanceResult replayDone = engine.advance(
            replayed.envelope(),
            replayFlow,
            FlowAdvanceEvent.start(StringUtil.newId(), TENANT, replayId, clock.nowMillis()),
            Map.of()
        );
        assertThat(replayDone.terminalReached()).isTrue();
        assertThat(replayDone.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertTerminalInvariants(replayDone.envelope());

        // 2. AllowFailure 容器降级 WARNING 并继续下游（CMB-32）
        FlowWithSource afFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("allow-fail-flow")
            .revision(1)
            .tasks(List.of(
                AllowFailure.builder()
                    .id("af")
                    .type(AllowFailure.class.getName())
                    .tasks(List.of(Fail.builder().id("boom").type(Fail.class.getName()).build()))
                    .build(),
                Return.builder().id("cont").type(Return.class.getName()).format(Property.ofValue("continued")).build()
            ))
            .build();
        ExecutionEnvelope afEnv = newEnvelope(afFlow, Map.of());
        AdvanceResult afDone = engine.advance(afEnv, afFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, afEnv.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(afDone.terminalReached()).isTrue();
        assertThat(afDone.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.WARNING);
        assertThat(findTaskRunByTaskId(afDone.envelope(), "cont").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);

        // 3. 永久错（triggerMeta.retryable=false）即使配置重试策略也直接失败不重试
        FlowWithSource permFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("perm-err")
            .revision(1)
            .tasks(List.of(
                StubAsyncTask.builder()
                    .id("perm_task")
                    .type(StubAsyncTask.class.getName())
                    .retry(Constant.builder().interval(Duration.ofSeconds(5)).maxAttempts(3).build())
                    .build()
            ))
            .build();
        ExecutionEnvelope pEnv = newEnvelope(permFlow, Map.of());
        AdvanceResult p1 = engine.advance(pEnv, permFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, pEnv.execution().getId(), clock.nowMillis()), Map.of());
        TaskRun pRun = findTaskRunByTaskId(p1.envelope(), "perm_task");
        AdvanceResult p2 = engine.advance(
            p1.envelope(),
            permFlow,
            FlowAdvanceEvent.from(
                StringUtil.newId(),
                TENANT,
                pEnv.execution().getId(),
                FlowAdvanceEvent.Type.TASK_RESULT,
                pRun.getId(),
                1,
                null,
                null,
                null,
                State.Type.FAILED,
                Map.of(),
                "permanent business error",
                Map.of("retryable", false),
                clock.nowMillis()
            ),
            Map.of()
        );
        assertThat(p2.terminalReached()).isTrue();
        assertThat(p2.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.FAILED);
        assertThat(p2.outboundActions()).isEmpty();

        // 4. Loop 超 500 轮护栏拦截失败 + Subflow 深度 10 护栏拦截失败
        List<String> tooMany = new ArrayList<>(501);
        for (int i = 0; i < 501; i++) {
            tooMany.add("v" + i);
        }
        FlowWithSource loopGuardFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("loop-guard")
            .revision(1)
            .tasks(List.of(
                Loop.builder()
                    .id("big_loop")
                    .type(Loop.class.getName())
                    .values(tooMany)
                    .tasks(List.of(Return.builder().id("noop").type(Return.class.getName()).format(Property.ofValue("x")).build()))
                    .build()
            ))
            .build();
        ExecutionEnvelope lgEnv = newEnvelope(loopGuardFlow, Map.of());
        AdvanceResult lgRes = engine.advance(lgEnv, loopGuardFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, lgEnv.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(lgRes.terminalReached()).isTrue();
        assertThat(lgRes.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.FAILED);

        FlowWithSource subGuardFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("sub-guard")
            .revision(1)
            .tasks(List.of(Subflow.builder().id("deep_sub").type(Subflow.class.getName()).flowId("any").build()))
            .build();
        ExecutionEnvelope sgBase = newEnvelope(subGuardFlow, Map.of());
        Execution deepExec = sgBase.execution().withMetadata(sgBase.execution().getMetadata().withExecutionDepth(10));
        ExecutionEnvelope sgEnv = sgBase.withExecution(deepExec, clock.nowMillis());
        AdvanceResult sgRes = engine.advance(sgEnv, subGuardFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, sgEnv.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(sgRes.terminalReached()).isTrue();
        assertThat(sgRes.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.FAILED);
        assertThat(sgRes.childExecutions()).isEmpty();
    }

    /**
     * 验证 #33 P0-1（DELAYED_START 唤醒与中途 kill 取消）、#33 P0-2（循环内 Exit(KILLED) 保留穿透标记）、
     * #33 P0-3（afterExecution 置 forceExecution=true）与 #34 P0-3（整实例 KILL 始终广播空 taskRunIds）。
     */
    @Test
    void shouldHandleDelayedStartLoopExitKilledAfterExecutionForceFlagAndWholeKillBroadcast() {
        // 1. P0-1: DELAYED_START 到期唤醒（taskRunId=null）与中途 kill 取消延迟
        FlowWithSource delayedFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("delayed-sub")
            .revision(1)
            .tasks(List.of(Return.builder().id("r1").type(Return.class.getName()).format(Property.ofValue("ok")).build()))
            .build();
        ExecutionEnvelope dEnv = newEnvelope(delayedFlow, Map.of());
        String startDelayId = StringUtil.newId();
        String startWfId = DelayRequest.delayWorkflowId(TENANT, dEnv.execution().getId(), null, startDelayId);
        EngineStateStore dStore = EngineStateStore.load(dEnv.execution());
        dStore.setDelayedStartDelay(startDelayId, startWfId);
        dEnv = dEnv.withExecution(dStore.writeInto(dEnv.execution()), clock.nowMillis());

        // 过期/错误 delayId 被丢弃
        AdvanceResult badDelay = engine.advance(
            dEnv,
            delayedFlow,
            FlowAdvanceEvent.delayFired(StringUtil.newId(), TENANT, dEnv.execution().getId(), null, "wrong-id", clock.nowMillis()),
            Map.of()
        );
        assertThat(badDelay.changed()).isFalse();

        // 正确 delayId 唤醒并推进至 SUCCESS
        clock.advanceMillis(5_000L);
        AdvanceResult fired = engine.advance(
            dEnv,
            delayedFlow,
            FlowAdvanceEvent.delayFired(StringUtil.newId(), TENANT, dEnv.execution().getId(), null, startDelayId, clock.nowMillis()),
            Map.of()
        );
        assertThat(fired.terminalReached()).isTrue();
        assertThat(fired.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.SUCCESS);

        // 延迟期 kill 取消 DELAYED_START 定时器并广播整实例 KILL（空 taskRunIds）
        AdvanceResult killedDelayed = engine.applyControl(
            dEnv,
            delayedFlow,
            ControlIntent.kill(StringUtil.newId(), "op", clock.nowMillis()),
            List.of()
        );
        assertThat(killedDelayed.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.KILLED);
        assertThat(killedDelayed.outboundActions()).anyMatch(a ->
            a.kind() == OutboundAction.Kind.CANCEL_DELAY && startWfId.equals(a.cancelWorkflowId())
        );
        assertThat(killedDelayed.outboundActions()).anyMatch(a ->
            a.kind() == OutboundAction.Kind.BROADCAST_CONTROL
                && a.controlEvent().type() == FlowControlEvent.Type.KILL
                && a.controlEvent().taskRunIds().isEmpty()
        );

        // 2. P0-2: LOOP 子执行内触发 Exit(KILLED) 必须向 outputs 写入 __flow_exit_state=KILLED
        FlowWithSource loopKillFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("loop-exit-kill")
            .revision(1)
            .tasks(List.of(
                Loop.builder()
                    .id("lp")
                    .type(Loop.class.getName())
                    .values(List.of("x"))
                    .tasks(List.of(
                        Exit.builder().id("ex_k").type(Exit.class.getName()).state(Property.ofValue(Exit.ExitState.KILLED)).build()
                    ))
                    .build()
            ))
            .build();
        ChildExecutionSpec loopSpec = ChildExecutionSpec.from(
            TENANT,
            StringUtil.newId(),
            loopKillFlow.getId(),
            1,
            ExecutionKind.LOOP,
            "parent-exec",
            "parent-exec",
            "parent-tr",
            LoopRunMeta.from("parent-exec", "lp", "parent-tr", 0, null, "x", List.of()),
            Map.of(),
            Map.of(),
            List.of(),
            "op",
            null,
            0,
            1,
            true
        );
        ExecutionEnvelope loopEnv = newChildEnvelope(loopKillFlow, loopSpec);
        AdvanceResult loopKilled = engine.advance(
            loopEnv,
            loopKillFlow,
            FlowAdvanceEvent.start(StringUtil.newId(), TENANT, loopSpec.executionId(), clock.nowMillis()),
            Map.of()
        );
        assertThat(loopKilled.terminalReached()).isTrue();
        assertThat(loopKilled.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.KILLED);
        assertThat(loopKilled.envelope().outputs()).containsEntry(EngineStateStore.LOOP_EXIT_STATE_OUTPUT_KEY, State.Type.KILLED.name());

        // 3. P0-3: afterExecution 外部任务必须设置 forceExecution=true 并透传至 taskPayload
        FlowWithSource afterFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("after-force-exec")
            .revision(1)
            .tasks(List.of(Return.builder().id("main").type(Return.class.getName()).format(Property.ofValue("done")).build()))
            .afterExecution(List.of(StubAsyncTask.builder().id("tail_worker").type(StubAsyncTask.class.getName()).build()))
            .build();
        ExecutionEnvelope afterEnv = newEnvelope(afterFlow, Map.of());
        AdvanceResult afterRes = engine.advance(
            afterEnv,
            afterFlow,
            FlowAdvanceEvent.start(StringUtil.newId(), TENANT, afterEnv.execution().getId(), clock.nowMillis()),
            Map.of()
        );
        TaskRun tailRun = findTaskRunByTaskId(afterRes.envelope(), "tail_worker");
        assertThat(tailRun.getForceExecution()).isTrue();
        assertThat(afterRes.outboundActions()).anyMatch(a ->
            a.kind() == OutboundAction.Kind.TASK
                && "tail_worker".equals(a.taskEvent().taskId())
                && Boolean.TRUE.equals(a.taskEvent().taskPayload().get("forceExecution"))
        );
    }

    /**
     * 验证 #33 P0-8（Check 非布尔硬阻断）、#33 P0-9（内联叶子短退避走 SCHEDULE_DELAY 不发 FlowTaskRunner）、
     * #33 P0-10（RETRIED 置 terminalReached=true 且中断并行兄弟）、#33 P1-12（actorId 透传）、
     * #33 P1-13（Subflow.restartBehavior=RETRY_FAILED vs NEW_EXECUTION）与 #33 P1-19（外部输出不双写 inlineOutputs）。
     */
    @Test
    void shouldVerifyReviewFixesForStrictBoolInlineRetryRetriedSiblingsActorIdSubflowRestartAndNoDoubleWrite() {
        // 1. P0-8: evaluateStrictBoolean 对非布尔值抛异常（驱动 RUN-09 强制降级硬阻断）
        EngineExpressionEvaluator evaluator = EngineExpressionEvaluator.standalone();
        assertThatThrownBy(() -> evaluator.evaluateStrictBoolean("{{ 'true' }}", Map.of()))
            .isInstanceOf(IllegalVariableEvaluationException.class);
        assertThatThrownBy(() -> evaluator.evaluateStrictBoolean("{{ 1 }}", Map.of()))
            .isInstanceOf(IllegalVariableEvaluationException.class);

        // 2. P0-9: 内联叶子 Fail 配置 5s 短退避 -> 必须走 SCHEDULE_DELAY 回流状态机，绝不发 TASK_DELAYED
        FlowWithSource inlineRetryFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("inline-short-retry")
            .revision(1)
            .tasks(List.of(
                Fail.builder()
                    .id("inline_fail")
                    .type(Fail.class.getName())
                    .retry(Constant.builder().interval(Duration.ofSeconds(5)).maxAttempts(2).build())
                    .build()
            ))
            .build();
        ExecutionEnvelope irEnv = newEnvelope(inlineRetryFlow, Map.of());
        AdvanceResult ir1 = engine.advance(irEnv, inlineRetryFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, irEnv.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(ir1.outboundActions()).noneMatch(a -> a.kind() == OutboundAction.Kind.TASK_DELAYED);
        assertThat(ir1.outboundActions()).anyMatch(a -> a.kind() == OutboundAction.Kind.SCHEDULE_DELAY);

        // 3. P0-10: 并行中触发 CREATE_NEW_EXECUTION -> terminalReached=true 且中断并行 PAUSED 兄弟并取消其定时器
        FlowWithSource retriedParFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("retried-parallel")
            .revision(1)
            .retry(Constant.builder()
                .interval(Duration.ofSeconds(30))
                .maxAttempts(2)
                .behavior(AbstractRetry.Behavior.CREATE_NEW_EXECUTION)
                .build())
            .tasks(List.of(
                Parallel.builder()
                    .id("par")
                    .type(Parallel.class.getName())
                    .tasks(List.of(
                        Pause.builder().id("p_sib").type(Pause.class.getName()).pauseDuration(Property.ofValue(Duration.ofMinutes(5))).build(),
                        StubAsyncTask.builder().id("f_sib").type(StubAsyncTask.class.getName()).build()
                    ))
                    .build()
            ))
            .build();
        ExecutionEnvelope rpEnv = newEnvelope(retriedParFlow, Map.of());
        AdvanceResult rp1 = engine.advance(rpEnv, retriedParFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, rpEnv.execution().getId(), clock.nowMillis()), Map.of());
        TaskRun fSibRun = findTaskRunByTaskId(rp1.envelope(), "f_sib");
        clock.advanceMillis(100L);
        AdvanceResult rp2 = engine.advance(
            rp1.envelope(),
            retriedParFlow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, rpEnv.execution().getId(), fSibRun.getId(), 1, State.Type.FAILED, Map.of(), "boom", clock.nowMillis()),
            Map.of()
        );
        assertThat(rp2.terminalReached()).isTrue();
        assertThat(rp2.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.RETRIED);
        assertThat(findTaskRunByTaskId(rp2.envelope(), "p_sib").getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
        assertThat(rp2.outboundActions()).anyMatch(a -> a.kind() == OutboundAction.Kind.CANCEL_DELAY);
        assertTerminalInvariants(rp2.envelope());

        // 4. P1-12 & P1-19: actorId 透传至 FlowTaskDispatchEvent，且外部 TASK_RESULT 产出不双写进 EngineStateStore.inlineOutputs
        FlowWithSource actorFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("actor-and-output")
            .revision(1)
            .tasks(List.of(
                StubAsyncTask.builder().id("w1").type(StubAsyncTask.class.getName()).build(),
                Return.builder().id("r2").type(Return.class.getName()).format(Property.ofValue("saw-{{ outputs.w1.v }}")).build()
            ))
            .build();
        ExecutionEnvelope aEnv = newEnvelope(actorFlow, Map.of());
        EngineStateStore aStore = EngineStateStore.load(aEnv.execution());
        aStore.setActorId("user-42");
        aEnv = aEnv.withExecution(aStore.writeInto(aEnv.execution()), clock.nowMillis());
        AdvanceResult a1 = engine.advance(aEnv, actorFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, aEnv.execution().getId(), clock.nowMillis()), Map.of());
        assertThat(a1.outboundActions()).singleElement().satisfies(action ->
            assertThat(action.taskEvent().actorId()).isEqualTo("user-42")
        );
        TaskRun w1Run = findTaskRunByTaskId(a1.envelope(), "w1");
        AdvanceResult a2 = engine.advance(
            a1.envelope(),
            actorFlow,
            FlowAdvanceEvent.taskResult(StringUtil.newId(), TENANT, aEnv.execution().getId(), w1Run.getId(), 1, State.Type.SUCCESS, Map.of("v", "ext"), null, clock.nowMillis()),
            Map.of()
        );
        assertThat(a2.terminalReached()).isTrue();
        EngineStateStore afterStore = EngineStateStore.load(a2.envelope().execution());
        assertThat(afterStore.inlineOutputs()).doesNotContainKey("w1");
        assertThat(afterStore.inlineOutputs().get("r2")).containsEntry("value", "saw-ext");

        // 5. P1-13 & P0-5: Subflow.restartBehavior=RETRY_FAILED 原位重启原失败子实例，且可序列化为 SPAWN_CHILD
        FlowWithSource subRestartFlow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("sub-restart-parent")
            .revision(1)
            .tasks(List.of(
                Subflow.builder()
                    .id("call_child")
                    .type(Subflow.class.getName())
                    .flowId("child-f")
                    .restartBehavior(ExecutableTask.RestartBehavior.RETRY_FAILED)
                    .build()
            ))
            .build();
        ExecutionEnvelope srEnv = newEnvelope(subRestartFlow, Map.of());
        AdvanceResult sr1 = engine.advance(srEnv, subRestartFlow, FlowAdvanceEvent.start(StringUtil.newId(), TENANT, srEnv.execution().getId(), clock.nowMillis()), Map.of());
        String origChildId = sr1.childExecutions().getFirst().executionId();
        TaskRun subRun = findTaskRunByTaskId(sr1.envelope(), "call_child");
        AdvanceResult srFailed = engine.advance(
            sr1.envelope(),
            subRestartFlow,
            FlowAdvanceEvent.subflowEnded(StringUtil.newId(), TENANT, srEnv.execution().getId(), subRun.getId(), origChildId, State.Type.FAILED, Map.of(), clock.nowMillis()),
            Map.of()
        );
        assertThat(srFailed.envelope().execution().getState().getCurrent()).isEqualTo(State.Type.FAILED);

        AdvanceResult srRestarted = engine.applyControl(
            srFailed.envelope(),
            subRestartFlow,
            ControlIntent.restart(StringUtil.newId(), "ops-1", null, clock.nowMillis()),
            List.of()
        );
        assertThat(srRestarted.childExecutions()).singleElement().satisfies(spec -> {
            assertThat(spec.restartExisting()).isTrue();
            assertThat(spec.executionId()).isEqualTo(origChildId);
            assertThat(spec.actorId()).isEqualTo("ops-1");
        });
        List<OutboundAction> spawnActions = FlowAdvanceProcessor.toSpawnChildActions(srRestarted.childExecutions());
        assertThat(spawnActions).singleElement().satisfies(act -> {
            assertThat(act.kind()).isEqualTo(OutboundAction.Kind.SPAWN_CHILD);
            assertThat(act.childExecutionId()).isEqualTo(origChildId);
        });
    }

    /**
     * 验证 {@link FlowAdvanceProcessor} 加载 {@code task_outputs} 供状态机表达式求值时，
     * 统一经由 {@link TaskOutputReceipt#businessValues()} 剥离内部保留键 {@code __flow_failure_meta}，
     * 杜绝失败回执的内部元数据泄漏至后续条件判断或流程级 {@code outputs}。
     */
    @Test
    @SuppressWarnings("unchecked")
    void advanceProcessorStripsInternalFailureMetaFromLoadedTaskOutputs() {
        FlowAdvanceEngine mockEngine = mock(FlowAdvanceEngine.class);
        ExecutionStartCoordinator mockStartCoordinator = mock(ExecutionStartCoordinator.class);
        FlowDefinitionRepository mockFlowRepo = mock(FlowDefinitionRepository.class);
        ExecutionCasRepository mockCasRepo = mock(ExecutionCasRepository.class);
        TaskOutputRepository mockOutputRepo = mock(TaskOutputRepository.class);
        TriggerRepository mockTriggerRepo = mock(TriggerRepository.class);
        OutboundDispatchCoordinator mockOutboundCoordinator = mock(OutboundDispatchCoordinator.class);
        JooqDSLContextWrapper mockDsl = mock(JooqDSLContextWrapper.class);

        FlowAdvanceProcessor processor = new FlowAdvanceProcessor(
            mockEngine,
            mockStartCoordinator,
            mockFlowRepo,
            mockCasRepo,
            mockOutputRepo,
            mockTriggerRepo,
            mockOutboundCoordinator,
            EngineExpressionEvaluator.standalone(),
            mockDsl,
            clock
        );

        FlowWithSource flow = FlowWithSource.builder()
            .tenantId(TENANT)
            .id("strip-meta-flow")
            .revision(1)
            .source("id: strip-meta-flow\noutputs:\n  - id: out\n    value: \"{{ outputs.failed_only }} {{ outputs.failed_mixed.partial }}\"")
            .tasks(List.of())
            .build();
        ExecutionEnvelope env = newEnvelope(flow, Map.of());
        String execId = env.execution().getId();
        FlowAdvanceEvent event = FlowAdvanceEvent.start(StringUtil.newId(), TENANT, execId, clock.nowMillis());

        TaskOutputReceipt failedOnly = TaskOutputReceipt.from(
            TENANT,
            execId,
            "failed_only",
            "tr-failed-only",
            1,
            State.Type.FAILED,
            Map.of(TaskOutputReceipt.INTERNAL_FAILURE_META_KEY, Map.of("retryable", false, "errorCode", "E1")),
            "boom",
            clock.nowMillis()
        );
        TaskOutputReceipt failedMixed = TaskOutputReceipt.from(
            TENANT,
            execId,
            "failed_mixed",
            "tr-failed-mixed",
            1,
            State.Type.FAILED,
            Map.of(
                "partial", "kept",
                TaskOutputReceipt.INTERNAL_FAILURE_META_KEY, Map.of("retryable", true, "errorCode", "E2")
            ),
            "partial boom",
            clock.nowMillis()
        );

        when(mockCasRepo.loadEnvelope(TENANT, execId)).thenReturn(Optional.of(env));
        when(mockFlowRepo.findByRevision(TENANT, "strip-meta-flow", 1, true)).thenReturn(Optional.of(flow));
        when(mockOutputRepo.findLatestByTaskIds(TENANT, execId, Set.of("failed_only", "failed_mixed")))
            .thenReturn(Map.of("failed_only", failedOnly, "failed_mixed", failedMixed));
        when(mockEngine.advance(eq(env), eq(flow), eq(event), any())).thenReturn(AdvanceResult.unchanged(env));

        processor.process(event);

        ArgumentCaptor<Map<String, Map<String, Object>>> outputsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(mockEngine).advance(eq(env), eq(flow), eq(event), outputsCaptor.capture());

        Map<String, Map<String, Object>> loadedOutputs = outputsCaptor.getValue();
        assertThat(loadedOutputs).doesNotContainKey("failed_only");
        assertThat(loadedOutputs).containsKey("failed_mixed");
        assertThat(loadedOutputs.get("failed_mixed"))
            .containsExactlyEntriesOf(Map.of("partial", "kept"))
            .doesNotContainKey(TaskOutputReceipt.INTERNAL_FAILURE_META_KEY);
    }

    /**
     * 构造普通顶层执行实例的初始信封。
     *
     * @param flow 流程定义
     * @param inputs 启动输入映射
     * @return 初始 {@code CREATED} 态信封
     */
    private ExecutionEnvelope newEnvelope(FlowWithSource flow, Map<String, Object> inputs) {
        String id = StringUtil.newId();
        long now = clock.nowMillis();
        State created = new State(State.Type.CREATED, List.of(new State.History(State.Type.CREATED, Instant.ofEpochMilli(now))));
        ExecutionMetadata metadata = ExecutionMetadata.builder()
            .attemptNumber(1)
            .originalCreatedDate(Instant.ofEpochMilli(now))
            .executionDepth(0)
            .build();
        Execution exec = new Execution(
            flow.getTenantId(),
            id,
            flow.getId(),
            flow.getRevision() == null ? 1 : flow.getRevision(),
            List.of(),
            new LinkedHashMap<>(inputs),
            List.of(),
            flow.getVariables() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(flow.getVariables()),
            created,
            null,
            id,
            null,
            false,
            metadata,
            null,
            null,
            null,
            null,
            null,
            null
        );
        return ExecutionEnvelope.from(
            exec,
            ExecutionKind.NORMAL,
            null,
            id,
            null,
            null,
            null,
            false,
            null,
            now,
            null,
            now,
            null,
            Map.of(),
            List.of()
        );
    }

    /**
     * 根据子执行规格构造对应的初始信封（供纯内存多层循环测试使用）。
     *
     * @param flow 流程定义
     * @param spec 子执行规格
     * @return 子执行初始信封
     */
    private ExecutionEnvelope newChildEnvelope(FlowWithSource flow, ChildExecutionSpec spec) {
        long now = clock.nowMillis();
        State created = new State(State.Type.CREATED, List.of(new State.History(State.Type.CREATED, Instant.ofEpochMilli(now))));
        ExecutionMetadata metadata = ExecutionMetadata.builder()
            .attemptNumber(spec.attemptNumber())
            .originalCreatedDate(Instant.ofEpochMilli(now))
            .executionDepth(spec.executionDepth())
            .build();
        Execution exec = new Execution(
            spec.tenantId(),
            spec.executionId(),
            spec.flowId(),
            spec.flowRevision() == null ? 1 : spec.flowRevision(),
            List.of(),
            new LinkedHashMap<>(spec.inputs()),
            new ArrayList<>(spec.labels()),
            new LinkedHashMap<>(spec.variables()),
            created,
            spec.parentExecutionId(),
            spec.originalExecutionId(),
            null,
            false,
            metadata,
            null,
            null,
            null,
            spec.kind() == ExecutionKind.LOOP ? org.flow.core.models.executions.ExecutionKind.LOOP : null,
            null,
            null
        );
        return ExecutionEnvelope.from(
            exec,
            spec.kind(),
            spec.parentExecutionId(),
            spec.originalExecutionId(),
            spec.parentTaskRunId(),
            spec.loopRun(),
            null,
            false,
            null,
            now,
            null,
            now,
            null,
            Map.of(),
            List.of()
        );
    }

    /**
     * 在执行信封中按步骤定义标识查找最新的 {@link TaskRun}。
     *
     * @param envelope 执行信封
     * @param taskId 步骤定义标识
     * @return 匹配的运行记录；不存在返回 {@code null}
     */
    private static TaskRun findTaskRunByTaskId(ExecutionEnvelope envelope, String taskId) {
        List<TaskRun> list = envelope.execution().getTaskRunList();
        if (list == null) {
            return null;
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            if (taskId.equals(list.get(i).getTaskId())) {
                return list.get(i);
            }
        }
        return null;
    }

    /**
     * 校验全局不变式 #1（终态树一致）与全局不变式 #2（状态轨迹时间戳单调非递减）。
     *
     * @param envelope 已进入终态的执行信封
     */
    private static void assertTerminalInvariants(ExecutionEnvelope envelope) {
        Execution exec = envelope.execution();
        assertThat(exec.getState().isTerminated()).isTrue();
        assertThat(envelope.endDate()).isNotNull();
        assertThat(envelope.endDate()).isGreaterThanOrEqualTo(envelope.startDate());
        assertMonotonicHistories(exec.getState());
        for (TaskRun run : exec.getTaskRunList()) {
            assertThat(run.getState().isTerminated())
                .as("TaskRun '%s' (%s) must be terminal when execution is terminal", run.getTaskId(), run.getId())
                .isTrue();
            assertMonotonicHistories(run.getState());
        }
    }

    /**
     * 断言给定状态的全部历史轨迹时间戳单调非递减。
     *
     * @param state 待校验状态
     */
    private static void assertMonotonicHistories(State state) {
        List<State.History> histories = state.getHistories();
        assertThat(histories).isNotEmpty();
        long prev = histories.getFirst().getDate().toEpochMilli();
        for (int i = 1; i < histories.size(); i++) {
            long cur = histories.get(i).getDate().toEpochMilli();
            assertThat(cur).isGreaterThanOrEqualTo(prev);
            prev = cur;
        }
    }

    /**
     * 供状态机测试使用的外部异步叶子任务替身（非内置折叠任务，将产出 {@code OutboundAction.TASK}）。
     */
    @SuperBuilder
    @Getter
    @NoArgsConstructor
    public static class StubAsyncTask extends Task implements RunnableTask<VoidOutput> {
        /**
         * 占位执行方法（纯内存状态机测试不直接调用 Worker 执行）。
         *
         * @param runContext 运行上下文
         * @return 始终返回 {@code null}
         */
        @Override
        public VoidOutput run(RunContext runContext) {
            return null;
        }
    }
}
