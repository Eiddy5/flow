package org.flow.executor.statemachine;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.executor.command.SessionCommand;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.models.tasks.retrys.Constant;
import org.flow.core.runners.ExecutionEvent;
import org.flow.core.runners.ExecutionEventType;
import org.flow.core.runners.WorkerJobEvent;
import org.flow.core.runners.WorkerTask;
import org.flow.core.serializers.JacksonMapper;
import org.flow.executor.testkit.Executions;
import org.flow.executor.testkit.ExecutorTestHarness;
import org.flow.executor.testkit.Flows;
import org.flow.executor.testkit.Results;
import org.flow.executor.testkit.ScriptedWorker;
import org.flow.executor.testkit.Trace;
import org.flow.plugin.core.flow.Loop;
import org.flow.plugin.core.flow.Parallel;
import org.flow.plugin.core.flow.Pause;
import org.flow.plugin.core.flow.Sequential;
import org.flow.plugin.core.flow.Subflow;
import org.paas.session.Session;
import org.paas.session.User;

import static org.flow.executor.testkit.HarnessAssert.assertThat;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.MAP;

/**
 * The production {@code DefaultExecutor}, running: messages are delivered to its own subscribers,
 */
class ClosedLoopTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private final ExecutorTestHarness harness = ExecutorTestHarness.create();

    @Test
    void oneDeliveryIsOneProductionStep() {
        // Given
        FlowWithSource flow = Flows.of(Flows.log("a"));
        harness.registerFlow(flow);
        Execution created = Executions.created(flow);

        // When: the execution is delivered on the execution queue
        List<Trace.Emission> emitted = harness.step(created);

        assertThat(harness.stateOf(created)).as("the handler dispatched the first task inside its lock, then the executor announced the update").isEqualTo(State.Type.RUNNING);
        assertThat(emitted).extracting(Trace.Emission::queue).containsExactly("workerJobEvent", "executionEvent", "followExecutionEvent");
        assertThat(emitted.get(1).as(ExecutionEvent.class).eventType()).isEqualTo(ExecutionEventType.UPDATED);
    }

    @Test
    void sequentialTasksRunToSuccessThroughTheLoop() {
        // Given
        FlowWithSource flow = Flows.of(Flows.log("a"), Flows.log("b"));
        harness.registerFlow(flow);
        Execution created = Executions.created(flow);

        // When
        Trace trace = harness.run(created, ScriptedWorker.succeeding(T0));

        assertThat(trace.emitted("workerJobEvent")).as("both tasks went to a worker").hasSize(2);
        assertThat(harness).hasExecutionInState(created, State.Type.SUCCESS);

        List<Trace.Step> terminal = trace.steps().stream()
            .filter(step -> step.emitted("executionEvent").anyMatch(e -> e.as(ExecutionEvent.class).eventType() == ExecutionEventType.TERMINATED))
            .toList();
        assertThat(terminal).as("TERMINATED is published exactly once").hasSize(1);
        int terminalAt = trace.steps().indexOf(terminal.getFirst());
        assertThat(terminal.getFirst().queue())
            .as("two-cycle handoff: TERMINATED is announced by an execution-event delivery, not by the worker-result delivery")
            .isEqualTo("executionEvent");
        assertThat(trace.steps().get(terminalAt - 1).queue())
            .as("the delivery just before it is the worker result that completed the last task")
            .isEqualTo("workerTaskResult");
        assertThat(trace.steps().get(terminalAt - 1).emitted("executionEvent").map(e -> e.as(ExecutionEvent.class).eventType()))
            .as("the worker-result delivery merges the result and only announces UPDATED")
            .containsExactly(ExecutionEventType.UPDATED);
        assertThat(terminal.getFirst().emitted())
            .extracting(Trace.Emission::queue)
            .as("the terminating delivery says nothing else but the terminal events")
            .containsExactly("executionEvent", "followExecutionEvent", "executionTerminated");
        assertThat(trace.emitted("execution")).as("nothing to re-enqueue").isEmpty();
    }

    @Test
    void scheduledExecutionWaitsForTheDelayLoopAndTheClock() {
        // Given: an execution scheduled one hour from now
        FlowWithSource flow = Flows.of(Flows.log("a"));
        harness.registerFlow(flow);
        Execution scheduled = Executions.created(flow).toBuilder().scheduleDate(T0.plus(Duration.ofHours(1))).build();

        // When: it arrives at T0
        harness.clock().set(T0);
        List<Trace.Emission> onArrival = harness.step(scheduled);

        assertThat(onArrival).as("nothing goes to a worker; a delay is parked").extracting(Trace.Emission::queue).doesNotContain("workerJobEvent");
        assertThat(harness.executionDelayStateStore().pending()).hasSize(1);

        // When: the delay loop ticks before the date — nothing happens; after the date — the task is dispatched
        assertThat(harness.tickExecutionDelays(T0.plus(Duration.ofMinutes(30)))).isEmpty();
        List<Trace.Emission> onResume = harness.tickExecutionDelays(T0.plus(Duration.ofHours(2)));
        assertThat(onResume).extracting(Trace.Emission::queue).contains("executionEvent");

        // and the loop finishes the run to SUCCESS through the real subscriptions
        harness.run(List.of(), ScriptedWorker.succeeding(T0.plus(Duration.ofHours(2))));
        assertThat(harness).hasExecutionInState(scheduled, State.Type.SUCCESS);
        assertThat(harness.executionDelayStateStore().pending()).isEmpty();
    }

    /**
     * 验证其他租户无法提交恢复，且合法恢复经 Executor 消费后将提交时的操作者写入 Pause 输出。
     * @throws Exception 当合法恢复无法提交或读取已保存的输出时使测试失败
     */
    @Test
    void resumesWithTheSubmittedActorWithoutRestoringSession() throws Exception {
        var task = Pause.builder().id("review").type(Pause.class.getName()).build();
        var flow = Flows.of(task, Flows.log("after-review"));
        harness.registerFlow(flow);
        var execution = Executions.created(flow);
        var worker = ScriptedWorker.succeeding(T0);
        harness.run(execution, worker);
        assertThat(harness).hasExecutionInState(execution, State.Type.PAUSED);
        var pausedRun = harness.executionStateStore().findByIdWithoutAcl(execution.getId()).getTaskRunList().getFirst();
        var inputs = Map.<String, Object>of("decision", "approved");

        var user = new User();
        user.setId("reviewer");
        user.setCompanyId("another-tenant");
        var session = new Session<User>();
        session.setUser(user);
        assertThatThrownBy(() -> harness.executionService().resume(session, execution.getId(), inputs))
            .isInstanceOf(NoSuchElementException.class);
        assertThat(harness.executionCommandQueue().emitted()).isEmpty();

        user.setCompanyId(flow.getTenantId());
        var command = harness.executionService().resume(session, execution.getId(), inputs);
        assertThat(harness.executionCommandQueue().emitted()).containsExactly(new SessionCommand(command, "reviewer"));
        user.setId("later-request-user");

        harness.run(List.of(), worker);
        assertThat(harness).hasExecutionInState(execution, State.Type.SUCCESS);
        var stored = harness.taskOutputRepository().findById(flow.getTenantId(), pausedRun.getId()).orElseThrow();
        var outputs = JacksonMapper.ofIonBinary().readValue(stored.value(), JacksonMapper.MAP_TYPE_REFERENCE);
        assertThat(outputs).containsEntry("onResume", inputs);
        assertThat(outputs.get("resumed")).asInstanceOf(MAP).containsEntry("by", "reviewer");
        assertThat(harness.taskOutputRepository().findById("another-tenant", pausedRun.getId())).isEmpty();
    }

    /**
     * 验证 Pause.onPause 仅在首次进入 PAUSED 时派发一次，携带外层 Pause 的 parentTaskRunId 与 parent.task.id，
     * 并在 Pause 恢复后不重复执行 onPause。
     */
    @Test
    void dispatchesOnPauseOnceWithParentContextAndDoesNotReRunOnResume() throws Exception {
        var onPauseTask = Flows.log("enter-approval");
        var pauseTask = Pause.builder()
            .id("approve_1")
            .type(Pause.class.getName())
            .onPause(onPauseTask)
            .build();
        var flow = Flows.of(pauseTask, Flows.log("complete-approval"));
        harness.registerFlow(flow);
        var execution = Executions.created(flow);
        var worker = ScriptedWorker.succeeding(T0);

        Trace enterTrace = harness.run(execution, worker);
        assertThat(harness).hasExecutionInState(execution, State.Type.PAUSED);

        Execution pausedExec = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        TaskRun pauseRun = pausedExec.getTaskRunList().stream()
            .filter(tr -> "approve_1".equals(tr.getTaskId()))
            .findFirst()
            .orElseThrow();

        List<WorkerTask> onPauseJobs = enterTrace.emitted("workerJobEvent")
            .map(e -> e.as(WorkerJobEvent.class).job())
            .filter(WorkerTask.class::isInstance)
            .map(WorkerTask.class::cast)
            .filter(wt -> "enter-approval".equals(wt.getTaskRun().getTaskId()))
            .toList();
        assertThat(onPauseJobs).as("onPause 只应派发一次").hasSize(1);
        WorkerTask dispatched = onPauseJobs.getFirst();
        assertThat(dispatched.getTaskRun().getParentTaskRunId()).isEqualTo(pauseRun.getId());
        assertThat(dispatched.getData().variables().get("parent")).asInstanceOf(MAP)
            .extractingByKey("task", MAP)
            .containsEntry("id", "approve_1");

        // 恢复后不应再次派发 onPause，并推进到下游完成
        var user = new User();
        user.setId("approver-1");
        user.setCompanyId(flow.getTenantId());
        var session = new Session<User>();
        session.setUser(user);
        harness.executionService().resume(session, execution.getId(), pauseRun.getId(), Map.of("outcome", "APPROVE"));

        Trace resumeTrace = harness.run(List.of(), worker);
        assertThat(harness).hasExecutionInState(execution, State.Type.SUCCESS);
        long reDispatchedOnPause = resumeTrace.emitted("workerJobEvent")
            .map(e -> e.as(WorkerJobEvent.class).job())
            .filter(WorkerTask.class::isInstance)
            .map(WorkerTask.class::cast)
            .filter(wt -> "enter-approval".equals(wt.getTaskRun().getTaskId()))
            .count();
        assertThat(reDispatchedOnPause).as("Pause 恢复后不应重复执行 onPause").isZero();
    }

    /**
     * 验证并行分支同时挂起两个 Pause 时，按 taskRunId 精确恢复分支 B 不会误唤醒分支 A；
     * 再恢复分支 A 后整条并行执行汇聚并成功收敛。
     */
    @Test
    void resumesTargetedParallelPauseByTaskRunIdWithoutWakingSiblingBranch() throws Exception {
        var branchA = Sequential.builder()
            .id("branch_a")
            .type(Sequential.class.getName())
            .tasks(List.of(
                Pause.builder().id("pause_a").type(Pause.class.getName()).build(),
                Flows.log("after_a")
            ))
            .build();
        var branchB = Sequential.builder()
            .id("branch_b")
            .type(Sequential.class.getName())
            .tasks(List.of(
                Pause.builder().id("pause_b").type(Pause.class.getName()).build(),
                Flows.log("after_b")
            ))
            .build();
        var parallel = Parallel.builder()
            .id("parallel_review")
            .type(Parallel.class.getName())
            .tasks(List.of(branchA, branchB))
            .build();
        var flow = Flows.of(parallel, Flows.log("done"));
        harness.registerFlow(flow);
        var execution = Executions.created(flow);
        var worker = ScriptedWorker.succeeding(T0);

        harness.run(execution, worker);
        Execution pausedExec = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        TaskRun pauseRunA = pausedExec.getTaskRunList().stream()
            .filter(tr -> "pause_a".equals(tr.getTaskId()))
            .findFirst()
            .orElseThrow();
        TaskRun pauseRunB = pausedExec.getTaskRunList().stream()
            .filter(tr -> "pause_b".equals(tr.getTaskId()))
            .findFirst()
            .orElseThrow();
        assertThat(pauseRunA.getState().isPaused()).isTrue();
        assertThat(pauseRunB.getState().isPaused()).isTrue();

        var user = new User();
        user.setId("legal-reviewer");
        user.setCompanyId(flow.getTenantId());
        var session = new Session<User>();
        session.setUser(user);

        // 先定向恢复分支 B（故意不恢复排在前面的 A）
        harness.executionService().resume(session, execution.getId(), pauseRunB.getId(), Map.of("branch", "B"));
        harness.run(List.of(), worker);

        Execution midExec = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        assertThat(midExec.findTaskRunByTaskRunId(pauseRunB.getId()).getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(midExec.findTaskRunByTaskRunId(pauseRunA.getId()).getState().getCurrent()).isEqualTo(State.Type.PAUSED);

        // 再定向恢复分支 A，汇聚完成
        harness.executionService().resume(session, execution.getId(), pauseRunA.getId(), Map.of("branch", "A"));
        harness.run(List.of(), worker);
        assertThat(harness).hasExecutionInState(execution, State.Type.SUCCESS);
    }

    /**
     * 验证 Parallel 并行分支同时挂起两个带 onPause 的 Pause 任务时，调用 kill() 能终止全部暂停分支，
     * 使父 Parallel 与外层 Execution 完整收敛至 KILLED 且不触发后续下游任务。
     */
    @Test
    void killsParallelExecutionWithMultiplePausedBranchesToKilled() throws Exception {
        var pauseHr = Pause.builder()
            .id("branch_hr")
            .type(Pause.class.getName())
            .onPause(Flows.log("enter_hr"))
            .build();
        var pauseTech = Pause.builder()
            .id("branch_tech")
            .type(Pause.class.getName())
            .onPause(Flows.log("enter_tech"))
            .build();
        var parallel = Parallel.builder()
            .id("par_split")
            .type(Parallel.class.getName())
            .tasks(List.of(pauseHr, pauseTech))
            .build();
        var flow = Flows.of(parallel, Flows.log("step_done"));
        harness.registerFlow(flow);
        var execution = Executions.created(flow);
        var worker = ScriptedWorker.succeeding(T0);

        harness.run(execution, worker);
        assertThat(harness).hasExecutionInState(execution, State.Type.PAUSED);

        Execution pausedExec = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        long pausedCount = pausedExec.getTaskRunList().stream()
            .filter(tr -> tr.getState().isPaused())
            .count();
        assertThat(pausedCount).isEqualTo(2);

        var user = new User();
        user.setId("approver-hr");
        user.setCompanyId(flow.getTenantId());
        var session = new Session<User>();
        session.setUser(user);

        harness.executionService().kill(session, execution.getId());
        harness.run(List.of(), worker);

        assertThat(harness).hasExecutionInState(execution, State.Type.KILLED);
        Execution killedExec = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        assertThat(killedExec.getTaskRunList())
            .filteredOn(tr -> "branch_hr".equals(tr.getTaskId()) || "branch_tech".equals(tr.getTaskId()) || "par_split".equals(tr.getTaskId()))
            .extracting(tr -> tr.getState().getCurrent())
            .containsOnly(State.Type.KILLED);
        assertThat(killedExec.getTaskRunList())
            .noneMatch(tr -> "step_done".equals(tr.getTaskId()));
    }

    /**
     * 验证并行分支中分支 A 仍处于 PAUSED 时，定向恢复分支 B 能立即推进分支 B 的后续任务（不因外层 Execution=PAUSED 被冻结），
     * 以及浅分支先 PAUSED 时深层嵌套并行分支仍能正常展开。
     */
    @Test
    void advancesResumedAndDeeperParallelBranchesWhileSiblingRemainsPaused() throws Exception {
        var innerParallel = Parallel.builder()
            .id("par_inner")
            .type(Parallel.class.getName())
            .tasks(List.of(
                Pause.builder().id("inner_pause_1").type(Pause.class.getName()).build(),
                Pause.builder().id("inner_pause_2").type(Pause.class.getName()).build()
            ))
            .build();
        var leftSeq = Sequential.builder()
            .id("seq_left")
            .type(Sequential.class.getName())
            .tasks(List.of(innerParallel, Flows.log("left_after_inner")))
            .build();
        var rightSeq = Sequential.builder()
            .id("seq_right")
            .type(Sequential.class.getName())
            .tasks(List.of(
                Pause.builder().id("right_pause").type(Pause.class.getName()).build(),
                Flows.log("right_after_pause")
            ))
            .build();
        var outerParallel = Parallel.builder()
            .id("par_outer")
            .type(Parallel.class.getName())
            .tasks(List.of(leftSeq, rightSeq))
            .build();
        var flow = Flows.of(outerParallel, Flows.log("grand_done"));
        harness.registerFlow(flow);
        var execution = Executions.created(flow);
        var worker = ScriptedWorker.succeeding(T0);

        // 1. 浅分支 right_pause 先暂停，但深分支 inner_pause_1 & inner_pause_2 必须同样成功展开进入 PAUSED
        harness.run(execution, worker);
        Execution pausedExec = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        TaskRun inner1 = pausedExec.getTaskRunList().stream().filter(tr -> "inner_pause_1".equals(tr.getTaskId())).findFirst().orElseThrow();
        TaskRun inner2 = pausedExec.getTaskRunList().stream().filter(tr -> "inner_pause_2".equals(tr.getTaskId())).findFirst().orElseThrow();
        TaskRun rightPause = pausedExec.getTaskRunList().stream().filter(tr -> "right_pause".equals(tr.getTaskId())).findFirst().orElseThrow();
        assertThat(inner1.getState().isPaused()).isTrue();
        assertThat(inner2.getState().isPaused()).isTrue();
        assertThat(rightPause.getState().isPaused()).isTrue();

        var user = new User();
        user.setId("approver");
        user.setCompanyId(flow.getTenantId());
        var session = new Session<User>();
        session.setUser(user);

        // 2. 仅恢复右分支 right_pause（左分支仍 PAUSED）：right_after_pause 必须立即执行完成
        harness.executionService().resume(session, execution.getId(), rightPause.getId(), Map.of());
        harness.run(List.of(), worker);
        Execution midExec = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        assertThat(midExec.getTaskRunList())
            .filteredOn(tr -> "right_after_pause".equals(tr.getTaskId()))
            .extracting(tr -> tr.getState().getCurrent())
            .containsExactly(State.Type.SUCCESS);
        assertThat(midExec.getTaskRunList()).noneMatch(tr -> "grand_done".equals(tr.getTaskId()));

        // 3. 恢复内层两个并行 Pause -> 左分支收敛并执行 left_after_inner -> 外层收敛到 grand_done SUCCESS
        harness.executionService().resume(session, execution.getId(), inner1.getId(), Map.of());
        harness.run(List.of(), worker);
        harness.executionService().resume(session, execution.getId(), inner2.getId(), Map.of());
        harness.run(List.of(), worker);
        assertThat(harness).hasExecutionInState(execution, State.Type.SUCCESS);
    }

    /**
     * 验证 Sequential 中连续两个带 onPause 的 Pause（与并行分支并存时），
     * 第一个 Pause 恢复进入第二个 Pause 后，不会因外层未冻结而重复创建第二个 Pause 或重复派发 onPause。
     */
    @Test
    void doesNotDuplicateSecondPauseInSequentialWhileSiblingBranchIsPaused() throws Exception {
        var seqBranch = Sequential.builder()
            .id("seq_two_pauses")
            .type(Sequential.class.getName())
            .tasks(List.of(
                Pause.builder().id("p1").type(Pause.class.getName()).onPause(Flows.log("enter_p1")).build(),
                Pause.builder().id("p2").type(Pause.class.getName()).onPause(Flows.log("enter_p2")).build()
            ))
            .build();
        var sibling = Pause.builder().id("p_sib").type(Pause.class.getName()).onPause(Flows.log("enter_sib")).build();
        var parallel = Parallel.builder()
            .id("par_root")
            .type(Parallel.class.getName())
            .tasks(List.of(seqBranch, sibling))
            .build();
        var flow = Flows.of(parallel, Flows.log("done"));
        harness.registerFlow(flow);
        var execution = Executions.created(flow);
        var worker = ScriptedWorker.succeeding(T0);

        harness.run(execution, worker);
        Execution afterStart = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        TaskRun p1 = afterStart.getTaskRunList().stream().filter(tr -> "p1".equals(tr.getTaskId())).findFirst().orElseThrow();
        TaskRun pSib = afterStart.getTaskRunList().stream().filter(tr -> "p_sib".equals(tr.getTaskId())).findFirst().orElseThrow();

        var user = new User();
        user.setId("approver");
        user.setCompanyId(flow.getTenantId());
        var session = new Session<User>();
        session.setUser(user);

        harness.executionService().resume(session, execution.getId(), p1.getId(), Map.of());
        harness.run(List.of(), worker);

        Execution mid = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        long p2Count = mid.getTaskRunList().stream().filter(tr -> "p2".equals(tr.getTaskId())).count();
        long enterP2Count = mid.getTaskRunList().stream().filter(tr -> "enter_p2".equals(tr.getTaskId())).count();
        assertThat(p2Count).as("第二个 Pause 只能创建一次").isEqualTo(1);
        assertThat(enterP2Count).as("第二个 Pause 的 onPause 只能派发一次").isEqualTo(1);

        TaskRun p2 = mid.getTaskRunList().stream().filter(tr -> "p2".equals(tr.getTaskId())).findFirst().orElseThrow();
        harness.executionService().resume(session, execution.getId(), p2.getId(), Map.of());
        harness.run(List.of(), worker);
        harness.executionService().resume(session, execution.getId(), pSib.getId(), Map.of());
        harness.run(List.of(), worker);
        assertThat(harness).hasExecutionInState(execution, State.Type.SUCCESS);
    }

    /**
     * 构造指定租户与操作者的测试会话，供各并行等待与终止回归测试调用。
     *
     * @param tenantId 租户标识，不能为 {@code null}
     * @param actorId 操作者标识，不能为 {@code null}
     * @return 包含对应用户的 {@link Session} 实例
     */
    private static Session<User> sessionFor(String tenantId, String actorId) {
        var user = new User();
        user.setId(actorId);
        user.setCompanyId(tenantId);
        var session = new Session<User>();
        session.setUser(user);
        return session;
    }

    /**
     * 验证竞态窗口：分支 1 已进入 PAUSED、分支 2 的 Pause 仍处于 RUNNING（尚未进入 PAUSED）时收到 kill，
     * 外层执行不得被分支 2 反写回 PAUSED、不得派发分支 2 的 onPause，且全树最终收敛为 KILLED。
     *
     * @throws Exception 当调用终止入口失败时抛出
     */
    @Test
    void killsParallelExecutionEvenWhenSiblingPauseIsStillRunning() throws Exception {
        var p1 = Pause.builder().id("p1").type(Pause.class.getName()).onPause(Flows.log("e1")).build();
        var b2 = Sequential.builder()
            .id("b2")
            .type(Sequential.class.getName())
            .tasks(List.of(Pause.builder().id("p2").type(Pause.class.getName()).onPause(Flows.log("e2")).build()))
            .build();
        var par = Parallel.builder().id("par").type(Parallel.class.getName()).tasks(List.of(p1, b2)).build();
        var flow = Flows.of(par, Flows.log("done"));
        harness.registerFlow(flow);
        var execution = Executions.created(flow);
        var worker = ScriptedWorker.succeeding(T0);

        harness.step(execution);
        boolean hitWindow = false;
        for (int i = 0; i < 30; i++) {
            Execution cur = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
            if (cur != null && cur.getTaskRunList() != null) {
                boolean p1Paused = cur.getTaskRunList().stream().anyMatch(tr -> "p1".equals(tr.getTaskId()) && tr.getState().isPaused());
                boolean p2Running = cur.getTaskRunList().stream().anyMatch(tr -> "p2".equals(tr.getTaskId()) && tr.getState().getCurrent() == State.Type.RUNNING);
                if (p1Paused && p2Running) {
                    harness.executionService().kill(sessionFor(flow.getTenantId(), "approver"), execution.getId());
                    hitWindow = true;
                    break;
                }
            }
            if (!harness.deliverNextExecutionEvent()) {
                break;
            }
        }
        assertThat(hitWindow).as("应命中 p1=PAUSED 且 p2=RUNNING 的竞态窗口").isTrue();

        // 优先投递终止消息，确保在 p2 进入 PAUSED 之前执行实例先转入 KILLING
        while (harness.deliverNextKill()) {
            // drain kill events first
        }
        harness.run(List.of(), worker);

        assertThat(harness).hasExecutionInState(execution, State.Type.KILLED);
        Execution killed = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        assertThat(killed.getTaskRunList()).allMatch(tr -> tr.getState().isTerminated());
        assertThat(killed.getTaskRunList())
            .as("KILLING 阶段不得再派发未暂停分支 p2 的 onPause")
            .noneMatch(tr -> "e2".equals(tr.getTaskId()));
        assertThat(killed.getTaskRunList()).noneMatch(tr -> "done".equals(tr.getTaskId()));
    }

    /**
     * 验证外层执行直接处于 KILLING（例如 KillSwitch 或异常回退）且仍存在 PAUSED 任务时，
     * 执行器能够自愈终止残留的 PAUSED 任务并将整棵执行树收敛为 KILLED。
     */
    @Test
    void convergesKillingExecutionWithRemainingPausedTaskRuns() {
        var par = Parallel.builder()
            .id("par")
            .type(Parallel.class.getName())
            .tasks(List.of(
                Pause.builder().id("p1").type(Pause.class.getName()).build(),
                Pause.builder().id("p2").type(Pause.class.getName()).build()
            ))
            .build();
        var flow = Flows.of(par, Flows.log("done"));
        harness.registerFlow(flow);
        var execution = Executions.created(flow);
        var worker = ScriptedWorker.succeeding(T0);

        harness.run(execution, worker);
        Execution paused = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        Execution killing = paused.withState(State.Type.KILLING);
        harness.executionStateStore().save(killing);

        harness.run(List.of(new ExecutionEvent(killing, ExecutionEventType.UPDATED)), worker);

        assertThat(harness).hasExecutionInState(execution, State.Type.KILLED);
        Execution actual = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        assertThat(actual.getTaskRunList()).allMatch(tr -> tr.getState().isTerminated());
    }

    /**
     * 验证并行分支中带 errors 且带 onPause 的 Pause 任务在收到 kill 后不会陷入 KILLING 死循环，
     * 能够正常收敛为 KILLED。
     *
     * @throws Exception 当调用终止入口失败时抛出
     */
    @Test
    void killsParallelPauseWithErrorsAndOnPauseWithoutSpinning() throws Exception {
        var p1 = Pause.builder()
            .id("p1")
            .type(Pause.class.getName())
            .onPause(Flows.log("e1"))
            .errors(List.of(Flows.log("err1")))
            .build();
        var p2 = Pause.builder()
            .id("p2")
            .type(Pause.class.getName())
            .onPause(Flows.log("e2"))
            ._finally(List.of(Flows.log("fin2")))
            .build();
        var par = Parallel.builder().id("par").type(Parallel.class.getName()).tasks(List.of(p1, p2)).build();
        var flow = Flows.of(par, Flows.log("done"));
        harness.registerFlow(flow);
        var execution = Executions.created(flow);
        var worker = ScriptedWorker.succeeding(T0);

        harness.run(execution, worker);
        harness.executionService().kill(sessionFor(flow.getTenantId(), "approver"), execution.getId());
        harness.run(List.of(), worker);

        assertThat(harness).hasExecutionInState(execution, State.Type.KILLED);
        Execution actual = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        assertThat(actual.getTaskRunList()).allMatch(tr -> tr.getState().isTerminated());
        assertThat(actual.getTaskRunList()).noneMatch(tr -> "err1".equals(tr.getTaskId()) || "fin2".equals(tr.getTaskId()) || "done".equals(tr.getTaskId()));
    }

    /**
     * 验证无尾任务的 Parallel 中一侧已 PAUSED、另一侧仍有在途 WorkerTask 时发起 kill：
     * 在途任务回报前外层与父 Parallel 保持 KILLING 不提前终结，待在途任务结束后全树统一收敛为 KILLED。
     *
     * @throws Exception 当调用终止入口失败时抛出
     */
    @Test
    void waitsForInFlightSiblingBeforeTerminatingParallelExecution() throws Exception {
        var b1 = Sequential.builder()
            .id("b1")
            .type(Sequential.class.getName())
            .tasks(List.of(Pause.builder().id("p1").type(Pause.class.getName()).build(), Flows.log("after1")))
            .build();
        var b2 = Sequential.builder()
            .id("b2")
            .type(Sequential.class.getName())
            .tasks(List.of(Flows.log("slow_b"), Pause.builder().id("p2").type(Pause.class.getName()).build()))
            .build();
        var par = Parallel.builder().id("par").type(Parallel.class.getName()).tasks(List.of(b1, b2)).build();
        var flow = Flows.of(par);
        harness.registerFlow(flow);
        var execution = Executions.created(flow);

        harness.step(execution);
        while (harness.deliverNextExecutionEvent()) {
            // drain until p1=PAUSED and slow_b=SUBMITTED
        }

        harness.executionService().kill(sessionFor(flow.getTenantId(), "approver"), execution.getId());
        while (harness.deliverNextKill() || harness.deliverNextExecutionEvent()) {
            // drain executor steps before worker answers slow_b
        }

        Execution mid = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        assertThat(mid.getState().getCurrent()).as("在途任务未结束前外层必须保持 KILLING").isEqualTo(State.Type.KILLING);
        assertThat(mid.getTaskRunList())
            .filteredOn(tr -> "par".equals(tr.getTaskId()))
            .extracting(tr -> tr.getState().getCurrent())
            .containsExactly(State.Type.KILLING);

        harness.run(List.of(), ScriptedWorker.killedFor(execution, T0));
        assertThat(harness).hasExecutionInState(execution, State.Type.KILLED);
        Execution finalExec = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        assertThat(finalExec.getTaskRunList()).allMatch(tr -> tr.getState().isTerminated());
    }

    /**
     * 验证无尾任务的 Parallel 并行执行两个暂停中的 Subflow 时，第一个子流程先终止回报 KILLED 后，
     * 父 Parallel 与外层执行保持 KILLING，待全部子流程终止后才统一收敛为 KILLED。
     *
     * @throws Exception 当调用终止入口失败时抛出
     */
    @Test
    void waitsForAllSubflowsBeforeTerminatingParallelExecution() throws Exception {
        var childFlow = Flows.of(Pause.builder().id("sub_pause").type(Pause.class.getName()).build())
            .toBuilder()
            .id("approval_subflow")
            .build();
        harness.registerFlow(childFlow);

        var subA = Subflow.builder().id("sub_a").type(Subflow.class.getName()).flowId("approval_subflow").wait(true).build();
        var subB = Subflow.builder().id("sub_b").type(Subflow.class.getName()).flowId("approval_subflow").wait(true).build();
        var par = Parallel.builder().id("par").type(Parallel.class.getName()).tasks(List.of(subA, subB)).build();
        var parentFlow = Flows.of(par);
        harness.registerFlow(parentFlow);
        var parentExec = Executions.created(parentFlow);
        var worker = ScriptedWorker.succeeding(T0);

        harness.run(parentExec, worker);

        harness.executionService().kill(sessionFor(parentFlow.getTenantId(), "approver"), parentExec.getId());
        // 仅消费父 kill（派发两个子 kill）、忽略 EXECUTED、消费第一个子 kill
        assertThat(harness.deliverNextKill()).isTrue();
        assertThat(harness.deliverNextKill()).isTrue();
        assertThat(harness.deliverNextKill()).isTrue();
        while (harness.deliverNextExecutionEvent() || harness.deliverNextSubflowEnd() || harness.deliverNextSubflowResult()) {
            // drain first subflow termination before second subflow is killed
        }

        Execution midParent = harness.executionStateStore().findByIdWithoutAcl(parentExec.getId());
        assertThat(midParent.getState().getCurrent()).as("仍有子流程在途时父执行必须保持 KILLING").isEqualTo(State.Type.KILLING);

        harness.run(List.of(), worker);
        assertThat(harness).hasExecutionInState(parentExec, State.Type.KILLED);
        Execution finalParent = harness.executionStateStore().findByIdWithoutAcl(parentExec.getId());
        assertThat(finalParent.getTaskRunList()).allMatch(tr -> tr.getState().isTerminated());
    }

    /**
     * 验证并行分支中一侧处于 PAUSED、另一侧恢复后执行失败触发 onChildFailure=FAIL 时，
     * 外层执行不会永久冻结在 PAUSED，而是切出暂停态、执行流程级 finally 兜底并收敛为 FAILED。
     *
     * @throws Exception 当调用恢复入口失败时抛出
     */
    @Test
    void convergesToFailedWhenParallelBranchFailsWhileSiblingIsPaused() throws Exception {
        var b1 = Pause.builder().id("p1").type(Pause.class.getName()).onPause(Flows.log("e1")).build();
        var b2 = Sequential.builder()
            .id("b2")
            .type(Sequential.class.getName())
            .tasks(List.of(
                Pause.builder().id("p2").type(Pause.class.getName()).onPause(Flows.log("e2")).build(),
                Flows.log("reject_fail")
            ))
            .build();
        var par = Parallel.builder().id("par").type(Parallel.class.getName()).tasks(List.of(b1, b2)).build();
        var flow = Flows.of(par, Flows.log("done"))
            .toBuilder()
            ._finally(List.of(Flows.log("cleanup_finally")))
            .build();
        harness.registerFlow(flow);
        var execution = Executions.created(flow);
        ScriptedWorker worker = task -> "reject_fail".equals(task.getTaskRun().getTaskId())
            ? Results.failed(task, T0)
            : Results.success(task, T0);

        harness.run(execution, worker);
        Execution paused = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        TaskRun p2 = paused.getTaskRunList().stream().filter(tr -> "p2".equals(tr.getTaskId())).findFirst().orElseThrow();

        harness.executionService().resume(sessionFor(flow.getTenantId(), "approver"), execution.getId(), p2.getId(), Map.of());
        harness.run(List.of(), worker);

        assertThat(harness).hasExecutionInState(execution, State.Type.FAILED);
        Execution failed = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        assertThat(failed.getTaskRunList()).allMatch(tr -> tr.getState().isTerminated());
        assertThat(failed.getTaskRunList())
            .filteredOn(tr -> "cleanup_finally".equals(tr.getTaskId()))
            .extracting(tr -> tr.getState().getCurrent())
            .containsExactly(State.Type.SUCCESS);
        assertThat(failed.getTaskRunList()).noneMatch(tr -> "done".equals(tr.getTaskId()));
    }

    /**
     * 验证多个并行 Pause 进入等待时每个暂停节点均触发 PausedTaskNotifier，且在并行兄弟分支触发任务重试期间
     * 外层状态保持 PAUSED 不被覆写，全部完成后正常收敛为 SUCCESS。
     *
     * @throws Exception 当调用恢复入口失败时抛出
     */
    @Test
    void notifiesEveryParallelPausedTaskAndPreservesPausedStateDuringSiblingRetry() throws Exception {
        var flakyTask = org.flow.plugin.core.log.Log.builder()
            .id("flaky_step")
            .type(org.flow.plugin.core.log.Log.class.getName())
            .message("flaky_step")
            .retry(Constant.builder().type("constant").interval(Duration.ofSeconds(1)).maxAttempts(2).build())
            .build();
        var b1 = Pause.builder().id("p1").type(Pause.class.getName()).build();
        var b2 = Sequential.builder()
            .id("b2")
            .type(Sequential.class.getName())
            .tasks(List.of(
                Pause.builder().id("p2").type(Pause.class.getName()).build(),
                flakyTask
            ))
            .build();
        var par = Parallel.builder().id("par").type(Parallel.class.getName()).tasks(List.of(b1, b2)).build();
        var flow = Flows.of(par, Flows.log("done"));
        harness.registerFlow(flow);
        var execution = Executions.created(flow);
        AtomicInteger flakyAttempts = new AtomicInteger(0);
        ScriptedWorker worker = task -> {
            if ("flaky_step".equals(task.getTaskRun().getTaskId()) && flakyAttempts.incrementAndGet() == 1) {
                return Results.failed(task, T0);
            }
            return Results.success(task, T0);
        };

        harness.clock().set(T0);
        harness.run(execution, worker);

        ArgumentCaptor<TaskRun> notifiedCaptor = ArgumentCaptor.forClass(TaskRun.class);
        Mockito.verify(harness.pausedTaskNotifier(), Mockito.times(2))
            .taskPaused(Mockito.any(), Mockito.any(), notifiedCaptor.capture(), Mockito.any());
        assertThat(notifiedCaptor.getAllValues())
            .extracting(TaskRun::getTaskId)
            .containsExactlyInAnyOrder("p1", "p2");

        Execution paused = harness.executionStateStore().findByIdWithoutAcl(execution.getId());
        TaskRun p1 = paused.getTaskRunList().stream().filter(tr -> "p1".equals(tr.getTaskId())).findFirst().orElseThrow();
        TaskRun p2 = paused.getTaskRunList().stream().filter(tr -> "p2".equals(tr.getTaskId())).findFirst().orElseThrow();

        // 恢复 p2 -> flaky_step 首次失败进入 RETRYING -> 外层必须仍保持 PAUSED（因 p1 还在等待）
        harness.executionService().resume(sessionFor(flow.getTenantId(), "approver"), execution.getId(), p2.getId(), Map.of());
        harness.run(List.of(), worker);
        assertThat(harness).hasExecutionInState(execution, State.Type.PAUSED);

        // 触发重试定时器 -> flaky_step 第 2 次成功，但 p1 仍在 PAUSED，外层依然保持 PAUSED
        harness.tickExecutionDelays(T0.plusSeconds(5));
        harness.run(List.of(), worker);
        assertThat(harness).hasExecutionInState(execution, State.Type.PAUSED);

        // 恢复 p1 -> 汇聚并完成 done 收敛为 SUCCESS
        harness.executionService().resume(sessionFor(flow.getTenantId(), "approver"), execution.getId(), p1.getId(), Map.of());
        harness.run(List.of(), worker);
        assertThat(harness).hasExecutionInState(execution, State.Type.SUCCESS);
    }

    /**
     * 验证并行分支中包含暂停中的 Loop（含与普通 Pause 混用及双 Loop 并行场景）：
     * 正常逐个恢复能够收敛为 SUCCESS，发起 kill 时外层与 Loop 任务均如实收敛为 KILLED。
     *
     * @throws Exception 当调用恢复或终止入口失败时抛出
     */
    @Test
    void convergesParallelLoopPauseOnBothResumeAndKill() throws Exception {
        // 1. Pause + Loop 混用场景：kill 收敛为 KILLED（不再误报 FAILED 或将 Loop 标为 SUCCESS）
        var p1 = Pause.builder().id("p1").type(Pause.class.getName()).build();
        var loopB = Loop.builder()
            .id("loop_b")
            .type(Loop.class.getName())
            .values(List.of("a", "b"))
            .tasks(List.of(Pause.builder().id("loop_pause").type(Pause.class.getName()).build()))
            .build();
        var mixedFlow = Flows.of(
            Parallel.builder().id("par_mixed").type(Parallel.class.getName()).tasks(List.of(p1, loopB)).build(),
            Flows.log("done_mixed")
        );
        harness.registerFlow(mixedFlow);
        var mixedExec = Executions.created(mixedFlow);
        var worker = ScriptedWorker.succeeding(T0);

        harness.run(mixedExec, worker);
        harness.executionService().kill(sessionFor(mixedFlow.getTenantId(), "approver"), mixedExec.getId());
        harness.run(List.of(), worker);

        assertThat(harness).hasExecutionInState(mixedExec, State.Type.KILLED);
        Execution mixedKilled = harness.executionStateStore().findByIdWithoutAcl(mixedExec.getId());
        assertThat(mixedKilled.getTaskRunList())
            .filteredOn(tr -> "loop_b".equals(tr.getTaskId()) || "p1".equals(tr.getTaskId()) || "par_mixed".equals(tr.getTaskId()))
            .extracting(tr -> tr.getState().getCurrent())
            .containsOnly(State.Type.KILLED);

        // 2. 双 Loop 暂停场景：kill 同样收敛为 KILLED
        var loop1 = Loop.builder()
            .id("loop_1")
            .type(Loop.class.getName())
            .values(List.of("x"))
            .tasks(List.of(Pause.builder().id("lp1").type(Pause.class.getName()).build()))
            .build();
        var loop2 = Loop.builder()
            .id("loop_2")
            .type(Loop.class.getName())
            .values(List.of("y"))
            .tasks(List.of(Pause.builder().id("lp2").type(Pause.class.getName()).build()))
            .build();
        var dualLoopFlow = Flows.of(
            Parallel.builder().id("par_loops").type(Parallel.class.getName()).tasks(List.of(loop1, loop2)).build(),
            Flows.log("done_loops")
        );
        harness.registerFlow(dualLoopFlow);
        var dualKillExec = Executions.created(dualLoopFlow);
        harness.run(dualKillExec, worker);
        harness.executionService().kill(sessionFor(dualLoopFlow.getTenantId(), "approver"), dualKillExec.getId());
        harness.run(List.of(), worker);
        assertThat(harness).hasExecutionInState(dualKillExec, State.Type.KILLED);

        // 3. 双 Loop 暂停正常逐个恢复：外层不因首个 Loop 恢复而误打成 FAILED，最终收敛为 SUCCESS
        var dualResumeExec = Executions.created(dualLoopFlow);
        harness.run(dualResumeExec, worker);
        List<Execution> loopSubs = harness.executionStateStore().all().stream()
            .filter(e -> dualResumeExec.getId().equals(e.getParentId()))
            .toList();
        assertThat(loopSubs).hasSize(2);
        for (Execution sub : loopSubs) {
            harness.executionService().resume(sessionFor(dualLoopFlow.getTenantId(), "approver"), sub.getId(), Map.of());
            harness.run(List.of(), worker);
        }
        assertThat(harness).hasExecutionInState(dualResumeExec, State.Type.SUCCESS);
    }
}
