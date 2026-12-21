package org.flow.core.runners;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import org.flow.core.jdbc.postgres.PostgresSchema;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.State;
import org.flow.core.services.ExecutionService;
import org.flow.core.services.FlowService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.paas.common.util.StringUtil;
import org.paas.session.Session;
import org.paas.session.User;

import io.micronaut.context.ApplicationContext;
import io.micronaut.data.model.Pageable;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 并行等待分支全链路收敛门禁测试：基于真实 {@link FlowEngine}、JDBC 队列、Worker 与 PostgreSQL，
 * 通过宿主公开入口 {@link FlowService} 与 {@link ExecutionService} 验证并行等待下的恢复、失败与终止收敛。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ParallelWaitConvergenceEndToEndTest {

    private static final Duration POLL_TIMEOUT = Duration.ofSeconds(30);
    private static final long POLL_INTERVAL_MS = 100L;

    private String url;
    private String username;
    private String password;
    private String schema;
    private ApplicationContext hostContext;
    private FlowService flowService;
    private ExecutionService executionService;
    private Session<User> session;

    /**
     * 在隔离 PostgreSQL Schema 上初始化建表并启动完整 {@link FlowEngine} 运行环境。
     *
     * @throws Exception 连接测试数据库或初始化 Schema 失败时抛出
     */
    @BeforeAll
    void startEngine() throws Exception {
        this.url = System.getenv().getOrDefault("FLOW_UPSTREAM_TEST_URL", "jdbc:postgresql://localhost:5432/flow_unit");
        this.username = System.getenv().getOrDefault("FLOW_UPSTREAM_TEST_USER", "flow");
        this.password = System.getenv().getOrDefault("FLOW_UPSTREAM_TEST_PASSWORD", "flow");
        this.schema = "e2e_par_" + StringUtil.newId().toLowerCase();

        try (ApplicationContext setupContext = ApplicationContext.builder()
            .deduceEnvironment(false)
            .properties(Map.of(
                "datasources.flow.url", url,
                "datasources.flow.username", username,
                "datasources.flow.password", password,
                "datasources.flow.schema", schema,
                "flow.engine.auto-start", false
            ))
            .start()) {
            setupContext.getBean(PostgresSchema.class).initialize();
        }

        this.hostContext = ApplicationContext.builder()
            .deduceEnvironment(false)
            .properties(Map.of(
                "datasources.flow.url", url,
                "datasources.flow.username", username,
                "datasources.flow.password", password,
                "datasources.flow.schema", schema
            ))
            .start();

        assertThat(this.hostContext.getBean(FlowEngine.class).isRunning()).isTrue();
        this.flowService = this.hostContext.getBean(FlowService.class);
        this.executionService = this.hostContext.getBean(ExecutionService.class);

        User user = new User();
        user.setId("gate-approver");
        user.setCompanyId("gate-tenant");
        this.session = new Session<>();
        this.session.setUser(user);
    }

    /**
     * 停止 {@link FlowEngine} 并清理测试专用 PostgreSQL Schema。
     *
     * @throws Exception 关闭上下文或删除 Schema 失败时抛出
     */
    @AfterAll
    void stopEngine() throws Exception {
        try {
            if (this.hostContext != null) {
                this.hostContext.close();
            }
        } finally {
            if (this.schema != null) {
                try (Connection connection = DriverManager.getConnection(url, username, password);
                     Statement statement = connection.createStatement()) {
                    statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
                }
            }
        }
    }

    /**
     * 门禁 1：并行多 Pause（带 onPause 与嵌套 Sequential）逐个定向恢复后，全树汇聚并收敛为 SUCCESS。
     *
     * @throws Exception 创建流程、启动或恢复执行失败时抛出
     */
    @Test
    void convergesToSuccessWhenParallelPausesAreResumedIndividually() throws Exception {
        String flowId = "e2e_par_resume_" + StringUtil.newId().toLowerCase();
        flowService.create(session, """
            id: %s
            tasks:
              - id: par_split
                type: org.flow.plugin.core.flow.Parallel
                tasks:
                  - id: branch_a
                    type: org.flow.plugin.core.flow.Sequential
                    tasks:
                      - id: pause_a
                        type: org.flow.plugin.core.flow.Pause
                        onPause:
                          id: enter_a
                          type: org.flow.plugin.core.log.Log
                          message: "enter a"
                      - id: after_a
                        type: org.flow.plugin.core.log.Log
                        message: "after a"
                  - id: branch_b
                    type: org.flow.plugin.core.flow.Sequential
                    tasks:
                      - id: pause_b
                        type: org.flow.plugin.core.flow.Pause
                        onPause:
                          id: enter_b
                          type: org.flow.plugin.core.log.Log
                          message: "enter b"
                      - id: after_b
                        type: org.flow.plugin.core.log.Log
                        message: "after b"
              - id: final_done
                type: org.flow.plugin.core.log.Log
                message: "all done"
            """.formatted(flowId));

        String executionId = executionService.create(session, flowId, null, Map.of()).executionId();

        Execution paused = awaitExecution(executionId, exec ->
            exec.getState().isPaused()
                && hasTaskRunInState(exec, "pause_a", State.Type.PAUSED)
                && hasTaskRunInState(exec, "pause_b", State.Type.PAUSED)
                && hasTaskRunInState(exec, "enter_a", State.Type.SUCCESS)
                && hasTaskRunInState(exec, "enter_b", State.Type.SUCCESS)
        );

        TaskRun pauseA = findTaskRun(paused, "pause_a");
        TaskRun pauseB = findTaskRun(paused, "pause_b");

        executionService.resume(session, executionId, pauseB.getId(), Map.of("decision", "approve_b"));
        awaitExecution(executionId, exec ->
            hasTaskRunInState(exec, "after_b", State.Type.SUCCESS)
                && hasTaskRunInState(exec, "pause_a", State.Type.PAUSED)
        );

        executionService.resume(session, executionId, pauseA.getId(), Map.of("decision", "approve_a"));
        Execution completed = awaitExecution(executionId, exec ->
            exec.getState().getCurrent() == State.Type.SUCCESS
                && allTaskRunsTerminated(exec)
        );

        assertThat(hasTaskRunInState(completed, "final_done", State.Type.SUCCESS)).isTrue();
    }

    /**
     * 门禁 2：并行多 Pause（含带 errors/finally 与 onPause 的节点）收到 kill 后，全树稳定收敛为 KILLED，
     * 不死循环、不滞留 PAUSED/KILLING、不执行下游与兜底任务。
     *
     * @throws Exception 创建流程、启动或终止执行失败时抛出
     */
    @Test
    void convergesToKilledWhenParallelPausesWithErrorsAndFinallyAreKilled() throws Exception {
        String flowId = "e2e_par_kill_" + StringUtil.newId().toLowerCase();
        flowService.create(session, """
            id: %s
            tasks:
              - id: par_split
                type: org.flow.plugin.core.flow.Parallel
                tasks:
                  - id: pause_hr
                    type: org.flow.plugin.core.flow.Pause
                    onPause:
                      id: enter_hr
                      type: org.flow.plugin.core.log.Log
                      message: "enter hr"
                    errors:
                      - id: err_hr
                        type: org.flow.plugin.core.log.Log
                        message: "err hr"
                  - id: pause_tech
                    type: org.flow.plugin.core.flow.Pause
                    onPause:
                      id: enter_tech
                      type: org.flow.plugin.core.log.Log
                      message: "enter tech"
                    finally:
                      - id: fin_tech
                        type: org.flow.plugin.core.log.Log
                        message: "fin tech"
              - id: step_done
                type: org.flow.plugin.core.log.Log
                message: "done"
            """.formatted(flowId));

        String executionId = executionService.create(session, flowId, null, Map.of()).executionId();

        awaitExecution(executionId, exec ->
            exec.getState().isPaused()
                && hasTaskRunInState(exec, "pause_hr", State.Type.PAUSED)
                && hasTaskRunInState(exec, "pause_tech", State.Type.PAUSED)
                && hasTaskRunInState(exec, "enter_hr", State.Type.SUCCESS)
                && hasTaskRunInState(exec, "enter_tech", State.Type.SUCCESS)
        );

        executionService.kill(session, executionId);
        Execution killed = awaitExecution(executionId, exec ->
            exec.getState().getCurrent() == State.Type.KILLED
                && allTaskRunsTerminated(exec)
        );

        assertThat(killed.getTaskRunList())
            .filteredOn(tr -> "pause_hr".equals(tr.getTaskId()) || "pause_tech".equals(tr.getTaskId()) || "par_split".equals(tr.getTaskId()))
            .extracting(tr -> tr.getState().getCurrent())
            .containsOnly(State.Type.KILLED);
        assertThat(killed.getTaskRunList())
            .noneMatch(tr -> "step_done".equals(tr.getTaskId()) || "err_hr".equals(tr.getTaskId()) || "fin_tech".equals(tr.getTaskId()));
    }

    /**
     * 门禁 3：并行分支一侧处于 PAUSED、另一侧恢复后执行失败触发 onChildFailure=FAIL 时，
     * 外层执行脱离 PAUSED、执行流程级 finally 兜底并收敛为 FAILED。
     *
     * @throws Exception 创建流程、启动或恢复执行失败时抛出
     */
    @Test
    void convergesToFailedWhenOneParallelBranchFailsWhileSiblingIsPaused() throws Exception {
        String flowId = "e2e_par_fail_" + StringUtil.newId().toLowerCase();
        flowService.create(session, """
            id: %s
            tasks:
              - id: par_split
                type: org.flow.plugin.core.flow.Parallel
                tasks:
                  - id: pause_a
                    type: org.flow.plugin.core.flow.Pause
                    onPause:
                      id: enter_a
                      type: org.flow.plugin.core.log.Log
                      message: "enter a"
                  - id: branch_b
                    type: org.flow.plugin.core.flow.Sequential
                    tasks:
                      - id: pause_b
                        type: org.flow.plugin.core.flow.Pause
                        onPause:
                          id: enter_b
                          type: org.flow.plugin.core.log.Log
                          message: "enter b"
                      - id: reject_fail
                        type: org.flow.plugin.core.execution.Fail
                        errorMessage: "rejected by approver"
              - id: step_done
                type: org.flow.plugin.core.log.Log
                message: "done"
            finally:
              - id: cleanup_finally
                type: org.flow.plugin.core.log.Log
                message: "cleanup"
            """.formatted(flowId));

        String executionId = executionService.create(session, flowId, null, Map.of()).executionId();

        Execution paused = awaitExecution(executionId, exec ->
            exec.getState().isPaused()
                && hasTaskRunInState(exec, "pause_a", State.Type.PAUSED)
                && hasTaskRunInState(exec, "pause_b", State.Type.PAUSED)
        );

        executionService.resume(session, executionId, findTaskRun(paused, "pause_b").getId(), Map.of());

        Execution failed = awaitExecution(executionId, exec ->
            exec.getState().getCurrent() == State.Type.FAILED
                && allTaskRunsTerminated(exec)
        );

        assertThat(hasTaskRunInState(failed, "cleanup_finally", State.Type.SUCCESS)).isTrue();
        assertThat(failed.getTaskRunList()).noneMatch(tr -> "step_done".equals(tr.getTaskId()));
    }

    /**
     * 门禁 4：并行多 Subflow（子流程内部 Pause）发起外层 kill 时，级联终止全部子流程并使外层全树收敛为 KILLED。
     *
     * @throws Exception 创建流程、启动或终止执行失败时抛出
     */
    @Test
    void convergesToKilledWhenParallelSubflowsAreKilled() throws Exception {
        String subFlowId = "e2e_sub_pause_" + StringUtil.newId().toLowerCase();
        String parentFlowId = "e2e_par_sub_" + StringUtil.newId().toLowerCase();

        flowService.create(session, """
            id: %s
            tasks:
              - id: sub_pause
                type: org.flow.plugin.core.flow.Pause
              - id: sub_done
                type: org.flow.plugin.core.log.Log
                message: "sub done"
            """.formatted(subFlowId));

        flowService.create(session, """
            id: %s
            tasks:
              - id: par_sub
                type: org.flow.plugin.core.flow.Parallel
                tasks:
                  - id: sub_a
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: %s
                    wait: true
                  - id: sub_b
                    type: org.flow.plugin.core.flow.Subflow
                    flowId: %s
                    wait: true
            """.formatted(parentFlowId, subFlowId, subFlowId));

        String parentExecId = executionService.create(session, parentFlowId, null, Map.of()).executionId();

        awaitExecution(parentExecId, exec ->
            exec.getState().isRunning()
                && hasTaskRunInState(exec, "sub_a", State.Type.RUNNING)
                && hasTaskRunInState(exec, "sub_b", State.Type.RUNNING)
        );
        awaitSubflowExecutions(subFlowId, 2, State.Type.PAUSED);

        executionService.kill(session, parentExecId);
        Execution killed = awaitExecution(parentExecId, exec ->
            exec.getState().getCurrent() == State.Type.KILLED
                && allTaskRunsTerminated(exec)
        );
        awaitSubflowExecutions(subFlowId, 2, State.Type.KILLED);

        assertThat(killed.getTaskRunList())
            .filteredOn(tr -> "par_sub".equals(tr.getTaskId()) || "sub_a".equals(tr.getTaskId()) || "sub_b".equals(tr.getTaskId()))
            .extracting(tr -> tr.getState().getCurrent())
            .containsOnly(State.Type.KILLED);
    }

    /**
     * 门禁 5：并行分支混合 Pause 与 Loop(Pause) 时发起外层 kill，级联终止循环子执行并使外层与 Loop 均收敛为 KILLED。
     *
     * @throws Exception 创建流程、启动或终止执行失败时抛出
     */
    @Test
    void convergesToKilledWhenParallelPauseAndLoopAreKilled() throws Exception {
        String flowId = "e2e_par_loop_" + StringUtil.newId().toLowerCase();
        flowService.create(session, """
            id: %s
            tasks:
              - id: par_mixed
                type: org.flow.plugin.core.flow.Parallel
                tasks:
                  - id: pause_main
                    type: org.flow.plugin.core.flow.Pause
                  - id: loop_branch
                    type: org.flow.plugin.core.flow.Loop
                    values:
                      - "a"
                      - "b"
                    tasks:
                      - id: loop_pause
                        type: org.flow.plugin.core.flow.Pause
              - id: step_done
                type: org.flow.plugin.core.log.Log
                message: "done"
            """.formatted(flowId));

        String executionId = executionService.create(session, flowId, null, Map.of()).executionId();

        awaitExecution(executionId, exec ->
            exec.getState().isPaused()
                && hasTaskRunInState(exec, "pause_main", State.Type.PAUSED)
                && hasTaskRunInState(exec, "loop_branch", State.Type.PAUSED)
        );

        executionService.kill(session, executionId);
        Execution killed = awaitExecution(executionId, exec ->
            exec.getState().getCurrent() == State.Type.KILLED
                && allTaskRunsTerminated(exec)
        );

        assertThat(killed.getTaskRunList())
            .filteredOn(tr -> "par_mixed".equals(tr.getTaskId()) || "pause_main".equals(tr.getTaskId()) || "loop_branch".equals(tr.getTaskId()))
            .extracting(tr -> tr.getState().getCurrent())
            .containsOnly(State.Type.KILLED);
        assertThat(killed.getTaskRunList()).noneMatch(tr -> "step_done".equals(tr.getTaskId()));
    }

    /**
     * 轮询真实数据库中的执行实例，直到满足断言条件或超时失败。
     *
     * @param executionId 目标执行标识，不能为 {@code null}
     * @param condition 期望满足的状态条件，不能为 {@code null}
     * @return 满足条件时的执行实例快照
     * @throws InterruptedException 轮询休眠期间线程被中断时抛出
     */
    private Execution awaitExecution(String executionId, Predicate<Execution> condition) throws InterruptedException {
        Instant deadline = Instant.now().plus(POLL_TIMEOUT);
        Execution last = null;
        while (Instant.now().isBefore(deadline)) {
            last = executionService.findById(session, executionId).orElse(null);
            if (last != null && condition.test(last)) {
                return last;
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
        throw new AssertionError("等待执行 " + executionId + " 满足条件超时，最后快照: " + (last == null ? "null" : last.toStringState()));
    }

    /**
     * 轮询指定子流程的执行列表，直到达到期望数量且全部进入指定状态，否则超时失败。
     *
     * @param subFlowId 子流程标识，不能为 {@code null}
     * @param expectedCount 期望的子流程执行数量
     * @param expectedState 期望的子流程状态，不能为 {@code null}
     * @throws InterruptedException 轮询休眠期间线程被中断时抛出
     */
    private void awaitSubflowExecutions(String subFlowId, int expectedCount, State.Type expectedState) throws InterruptedException {
        Instant deadline = Instant.now().plus(POLL_TIMEOUT);
        List<Execution> last = List.of();
        while (Instant.now().isBefore(deadline)) {
            last = executionService.findByFlowId(session, subFlowId, Pageable.from(1, expectedCount + 5));
            if (last.size() == expectedCount
                && last.stream().allMatch(exec -> exec.getState().getCurrent() == expectedState)) {
                return;
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
        throw new AssertionError("等待子流程 " + subFlowId + " 达到 " + expectedCount + " 个 " + expectedState + " 状态超时，当前数量=" + last.size());
    }

    /**
     * 检查执行实例中指定任务是否已存在且处于期望状态。
     *
     * @param execution 执行实例快照，不能为 {@code null}
     * @param taskId 任务标识，不能为 {@code null}
     * @param expectedState 期望状态，不能为 {@code null}
     * @return 匹配到对应状态任务运行记录时返回 {@code true}
     */
    private static boolean hasTaskRunInState(Execution execution, String taskId, State.Type expectedState) {
        List<TaskRun> runs = execution.getTaskRunList();
        return runs != null && runs.stream()
            .anyMatch(tr -> taskId.equals(tr.getTaskId()) && tr.getState().getCurrent() == expectedState);
    }

    /**
     * 检查执行实例中的全部任务运行记录是否均已进入终态。
     *
     * @param execution 执行实例快照，不能为 {@code null}
     * @return 列表非空且全部任务均终态时返回 {@code true}
     */
    private static boolean allTaskRunsTerminated(Execution execution) {
        List<TaskRun> runs = execution.getTaskRunList();
        return runs != null && !runs.isEmpty() && runs.stream().allMatch(tr -> tr.getState().isTerminated());
    }

    /**
     * 在执行实例中按任务标识查找首个任务运行记录。
     *
     * @param execution 执行实例快照，不能为 {@code null}
     * @param taskId 任务标识，不能为 {@code null}
     * @return 匹配到的 {@link TaskRun}
     */
    private static TaskRun findTaskRun(Execution execution, String taskId) {
        return execution.getTaskRunList().stream()
            .filter(tr -> taskId.equals(tr.getTaskId()))
            .findFirst()
            .orElseThrow();
    }
}
