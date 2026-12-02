package org.flow.executor.statemachine;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import org.junit.jupiter.api.Test;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.executor.command.SessionCommand;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.runners.ExecutionEvent;
import org.flow.core.runners.ExecutionEventType;
import org.flow.core.runners.WorkerJobEvent;
import org.flow.core.runners.WorkerTask;
import org.flow.core.serializers.JacksonMapper;
import org.flow.executor.testkit.Executions;
import org.flow.executor.testkit.ExecutorTestHarness;
import org.flow.executor.testkit.Flows;
import org.flow.executor.testkit.ScriptedWorker;
import org.flow.executor.testkit.Trace;
import org.flow.plugin.core.flow.Parallel;
import org.flow.plugin.core.flow.Pause;
import org.flow.plugin.core.flow.Sequential;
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
}
