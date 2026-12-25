package org.flow.core.services;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.models.flows.Type;
import org.flow.core.models.flows.input.StringInput;
import org.flow.core.models.property.Property;
import org.flow.core.runtime.engine.ExecutionStartCoordinator;
import org.flow.core.runtime.engine.FlowAdvanceEngine;
import org.flow.core.runtime.engine.StartOutcome;
import org.flow.core.runtime.engine.StartRequest;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.events.OutboundAction;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.ExecutionSummary;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.model.NodeTrace;
import org.flow.core.runtime.model.Snapshot;
import org.flow.core.runtime.model.TaskOutputReceipt;
import org.flow.core.runtime.persistence.ExecutionCasRepository;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.persistence.OutboundDispatchCoordinator;
import org.flow.core.runtime.persistence.TaskOutputRepository;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.flow.plugin.core.debug.Return;
import org.flow.plugin.core.flow.Pause;
import org.jooq.Configuration;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.TransactionalCallable;
import org.jooq.impl.DefaultConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.paas.session.Session;
import org.paas.session.SessionUser;

import jakarta.validation.ConstraintViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ExecutionService} 公开门面单元测试：覆盖会话与租户隔离、统一创建委派、
 * 同步控制（pause/resume/kill/restart/replay）的状态校验与 CAS 重试快败，以及窄列查询与单 SQL 轨迹装配。
 */
class ExecutionServiceTest {
    private static final long FIXED_NOW = 1_735_100_000_000L;

    private ExecutionStartCoordinator startCoordinator;
    private FlowAdvanceEngine advanceEngine;
    private ExecutionCasRepository executionCasRepository;
    private TaskOutputRepository taskOutputRepository;
    private FlowDefinitionRepository flowDefinitionRepository;
    private OutboundDispatchCoordinator outboundDispatchCoordinator;
    private ExecutionService executionService;
    private HostSession session;

    /** 测试宿主用户。 */
    static class HostUser extends SessionUser {
    }

    /** 测试宿主会话。 */
    static class HostSession extends Session<HostUser> {
        /**
         * 返回会话企业标识。
         *
         * @return 企业标识
         */
        @Override
        public String getCompanyId() {
            return companyId;
        }
    }

    /**
     * 初始化纯内存真实状态机与仓储替身。
     */
    @BeforeEach
    void setUp() {
        FlowClock clock = FlowClock.fixed(FIXED_NOW);
        startCoordinator = mock(ExecutionStartCoordinator.class);
        advanceEngine = FlowAdvanceEngine.standalone(clock);
        executionCasRepository = mock(ExecutionCasRepository.class);
        taskOutputRepository = mock(TaskOutputRepository.class);
        flowDefinitionRepository = mock(FlowDefinitionRepository.class);
        outboundDispatchCoordinator = mock(OutboundDispatchCoordinator.class);

        executionService = new ExecutionService(
            startCoordinator,
            advanceEngine,
            executionCasRepository,
            taskOutputRepository,
            flowDefinitionRepository,
            outboundDispatchCoordinator,
            null,
            clock
        );
        session = createSession("tenant-a", "actor-1");
    }

    /**
     * 构造测试宿主会话。
     *
     * @param companyId 企业标识
     * @param actorId 操作者标识
     * @return 宿主会话
     */
    private static HostSession createSession(String companyId, String actorId) {
        HostSession hostSession = new HostSession();
        HostUser user = new HostUser();
        user.setId(actorId);
        hostSession.setUser(user);
        hostSession.setCompanyId(companyId);
        return hostSession;
    }

    /**
     * 构造基础测试流程（step1 -> pause_step -> step2）。
     *
     * @param revision 版本号
     * @param includeStep1 是否保留 step1（用于测试不兼容换版重启）
     * @return 流程定义
     */
    private static FlowWithSource sampleFlow(int revision, boolean includeStep1) {
        Return step1 = Return.builder()
            .id("step1")
            .type(Return.class.getName())
            .format(Property.ofValue("v1"))
            .build();
        Pause pauseStep = Pause.builder()
            .id("pause_step")
            .type(Pause.class.getName())
            .onResume(List.of(
                StringInput.builder()
                    .id("approval")
                    .type(Type.STRING)
                    .required(true)
                    .build()
            ))
            .build();
        Return step2 = Return.builder()
            .id("step2")
            .type(Return.class.getName())
            .format(Property.ofValue("v2"))
            .build();

        List<org.flow.core.models.tasks.Task> tasks = includeStep1
            ? List.of(step1, pauseStep, step2)
            : List.of(pauseStep, step2);

        return FlowWithSource.builder()
            .tenantId("tenant-a")
            .id("approval_flow")
            .revision(revision)
            .tasks(tasks)
            .build();
    }

    /**
     * 构造带指定状态与步骤记录的执行信封。
     *
     * @param executionId 实例编号
     * @param stateType 当前状态
     * @param taskRuns 步骤运行记录列表
     * @param xmin 快照版本号
     * @return 执行信封
     */
    private static ExecutionEnvelope envelopeOf(
        String executionId,
        State.Type stateType,
        List<TaskRun> taskRuns,
        String xmin
    ) {
        State state = new State(
            stateType,
            List.of(new State.History(stateType, Instant.ofEpochMilli(FIXED_NOW - 1000L)))
        );
        Execution execution = Execution.builder()
            .tenantId("tenant-a")
            .id(executionId)
            .flowId("approval_flow")
            .flowRevision(1)
            .state(state)
            .taskRunList(taskRuns)
            .inputs(Map.of())
            .variables(Map.of())
            .build();
        return ExecutionEnvelope.from(
            execution,
            ExecutionKind.NORMAL,
            null,
            executionId,
            null,
            null,
            null,
            false,
            Map.of(),
            FIXED_NOW - 1000L,
            state.isTerminated() ? FIXED_NOW : null,
            FIXED_NOW - 1000L,
            Snapshot.from(xmin),
            Map.of(),
            List.of()
        );
    }

    /**
     * 验证无效会话被拒绝，跨企业或不存在实例统一抛出 NoSuchElementException（SEC-02 / SEC-03）。
     */
    @Test
    void enforcesSessionValidationAndTenantIsolation() {
        HostSession invalid = createSession("", "actor-1");
        assertThatThrownBy(() -> executionService.create(invalid, "approval_flow", null, null, Map.of()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> executionService.pause(null, "exec-1"))
            .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(startCoordinator, executionCasRepository);

        HostSession foreign = createSession("tenant-b", "actor-2");
        when(executionCasRepository.loadEnvelope("tenant-b", "exec-1")).thenReturn(Optional.empty());
        when(executionCasRepository.getOutputs("tenant-b", "exec-1")).thenReturn(Optional.empty());

        assertThat(executionService.findById(foreign, "exec-1")).isEmpty();
        assertThatThrownBy(() -> executionService.pause(foreign, "exec-1"))
            .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> executionService.getOutputs(foreign, "exec-1"))
            .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> executionService.findNodeTraces(foreign, "exec-1"))
            .isInstanceOf(NoSuchElementException.class);
    }

    /**
     * 验证 create 正确委派 ExecutionStartCoordinator.startSync 并携带企业、操作者与自定义编号。
     */
    @Test
    void createDelegatesToStartCoordinator() {
        Execution expected = envelopeOf("custom-1", State.Type.CREATED, List.of(), "10").execution();
        when(startCoordinator.startSync(any(StartRequest.class))).thenReturn(StartOutcome.created(expected));

        Execution created = executionService.create(session, "approval_flow", 2, "custom-1", Map.of("k", "v"));

        assertThat(created).isSameAs(expected);
        ArgumentCaptor<StartRequest> captor = ArgumentCaptor.forClass(StartRequest.class);
        verify(startCoordinator).startSync(captor.capture());
        StartRequest req = captor.getValue();
        assertThat(req.tenantId()).isEqualTo("tenant-a");
        assertThat(req.flowId()).isEqualTo("approval_flow");
        assertThat(req.flowRevision()).isEqualTo(2);
        assertThat(req.executionId()).isEqualTo("custom-1");
        assertThat(req.actorId()).isEqualTo("actor-1");
        assertThat(req.inputs()).containsEntry("k", "v");
    }

    /**
     * 验证 pause 仅允许 RUNNING 态；CAS 冲突后重试成功，若重读发现已非 RUNNING 立即快败抛 IllegalStateException。
     */
    @Test
    void pauseRetriesOnCasConflictAndFailsFastOnIllegalState() {
        FlowWithSource flow = sampleFlow(1, true);
        ExecutionEnvelope runningV1 = envelopeOf("exec-1", State.Type.RUNNING, List.of(), "100");
        ExecutionEnvelope runningV2 = envelopeOf("exec-1", State.Type.RUNNING, List.of(), "101");
        when(flowDefinitionRepository.findByRevision("tenant-a", "approval_flow", 1, true))
            .thenReturn(Optional.of(flow));

        // 首次 CAS 冲突，第二次重读仍 RUNNING 后 CAS 成功
        when(executionCasRepository.loadEnvelope("tenant-a", "exec-1"))
            .thenReturn(Optional.of(runningV1), Optional.of(runningV2));
        when(executionCasRepository.compareAndSwap(any(), any(), eq(Snapshot.from("100"))))
            .thenReturn(Optional.empty());
        when(executionCasRepository.compareAndSwap(any(), any(), eq(Snapshot.from("101"))))
            .thenReturn(Optional.of(Snapshot.from("102")));

        Execution paused = executionService.pause(session, "exec-1");
        assertThat(paused.getState().getCurrent()).isEqualTo(State.Type.PAUSED);

        // 重读发现已进入 SUCCESS 态，立刻快败抛 IllegalStateException 不重试
        ExecutionEnvelope terminal = envelopeOf("exec-2", State.Type.SUCCESS, List.of(), "200");
        when(executionCasRepository.loadEnvelope("tenant-a", "exec-2")).thenReturn(Optional.of(terminal));
        assertThatThrownBy(() -> executionService.pause(session, "exec-2"))
            .isInstanceOf(IllegalStateException.class);
        verify(executionCasRepository, never()).compareAndSwap(any(), any(), eq(Snapshot.from("200")));
    }

    /**
     * 验证 resume 强校验 onResume 必填输入，通过后 CAS 落库并同步派发 RESUME_ADVANCE。
     */
    @Test
    @SuppressWarnings("unchecked")
    void resumeValidatesOnResumeInputsAndDispatchesAdvance() {
        FlowWithSource flow = sampleFlow(1, true);
        TaskRun pausedRun = TaskRun.builder()
            .tenantId("tenant-a")
            .id("tr-pause")
            .executionId("exec-resume")
            .flowId("approval_flow")
            .taskId("pause_step")
            .state(new State(State.Type.PAUSED, List.of(new State.History(State.Type.PAUSED, Instant.ofEpochMilli(FIXED_NOW - 500L)))))
            .build();
        ExecutionEnvelope pausedEnv = envelopeOf("exec-resume", State.Type.PAUSED, List.of(pausedRun), "300");

        when(executionCasRepository.loadEnvelope("tenant-a", "exec-resume")).thenReturn(Optional.of(pausedEnv));
        when(flowDefinitionRepository.findByRevision("tenant-a", "approval_flow", 1, true)).thenReturn(Optional.of(flow));
        when(executionCasRepository.compareAndSwap(any(), any(), eq(Snapshot.from("300"))))
            .thenReturn(Optional.of(Snapshot.from("301")));

        // 缺少必填 approval 输入立即抛 ConstraintViolationException 且零 CAS 写入
        assertThatThrownBy(() -> executionService.resume(session, "exec-resume", "tr-pause", Map.of()))
            .isInstanceOf(ConstraintViolationException.class);
        verify(executionCasRepository, never()).compareAndSwap(any(), any(), eq(Snapshot.from("300")));

        // 合法输入成功 CAS 并派发 RESUME_ADVANCE
        Execution resumed = executionService.resume(session, "exec-resume", "tr-pause", Map.of("approval", "ok"));
        assertThat(resumed.getState().getCurrent()).isEqualTo(State.Type.RESTARTED);

        ArgumentCaptor<String> pendingKeyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<OutboundAction>> actionsCaptor = ArgumentCaptor.forClass(List.class);
        verify(outboundDispatchCoordinator).dispatchAndClearPending(
            eq("tenant-a"),
            eq("exec-resume"),
            pendingKeyCaptor.capture(),
            actionsCaptor.capture()
        );
        String pendingKey = pendingKeyCaptor.getValue();
        assertThat(pendingKey).startsWith("ctrl:");
        assertThat(actionsCaptor.getValue())
            .anyMatch(action -> action.kind() == OutboundAction.Kind.ADVANCE
                && !pendingKey.equals(action.advanceEvent().eventId()));
    }

    /**
     * 验证 kill 对终态幂等返回，对运行中实例查未终结子执行、CAS 落库并同步派发 CHILD_KILL 与 BROADCAST_CONTROL。
     */
    @Test
    @SuppressWarnings("unchecked")
    void killIsIdempotentOnTerminalAndCascadesOnRunning() {
        FlowWithSource flow = sampleFlow(1, true);
        when(flowDefinitionRepository.findByRevision("tenant-a", "approval_flow", 1, true)).thenReturn(Optional.of(flow));

        ExecutionEnvelope terminalEnv = envelopeOf("exec-done", State.Type.SUCCESS, List.of(), "400");
        when(executionCasRepository.loadEnvelope("tenant-a", "exec-done")).thenReturn(Optional.of(terminalEnv));
        Execution idempotent = executionService.kill(session, "exec-done");
        assertThat(idempotent.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        verify(executionCasRepository, never()).compareAndSwap(any(), any(), eq(Snapshot.from("400")));
        verifyNoInteractions(outboundDispatchCoordinator);

        TaskRun runningLeaf = TaskRun.builder()
            .tenantId("tenant-a")
            .id("tr-run")
            .executionId("exec-live")
            .flowId("approval_flow")
            .taskId("step1")
            .state(new State(State.Type.RUNNING, List.of(new State.History(State.Type.RUNNING, Instant.ofEpochMilli(FIXED_NOW - 200L)))))
            .build();
        ExecutionEnvelope liveEnv = envelopeOf("exec-live", State.Type.RUNNING, List.of(runningLeaf), "410");
        when(executionCasRepository.loadEnvelope("tenant-a", "exec-live")).thenReturn(Optional.of(liveEnv));
        when(executionCasRepository.findOpenChildren("tenant-a", "exec-live")).thenReturn(List.of("child-exec-1"));
        when(executionCasRepository.compareAndSwap(any(), any(), eq(Snapshot.from("410"))))
            .thenReturn(Optional.of(Snapshot.from("411")));

        Execution killing = executionService.kill(session, "exec-live");
        assertThat(killing.getState().getCurrent()).isEqualTo(State.Type.KILLING);

        ArgumentCaptor<List<OutboundAction>> actionsCaptor = ArgumentCaptor.forClass(List.class);
        verify(outboundDispatchCoordinator).dispatchAndClearPending(
            eq("tenant-a"),
            eq("exec-live"),
            anyString(),
            actionsCaptor.capture()
        );
        assertThat(actionsCaptor.getValue())
            .anyMatch(action -> action.kind() == OutboundAction.Kind.BROADCAST_CONTROL);
        assertThat(actionsCaptor.getValue())
            .anyMatch(action -> action.kind() == OutboundAction.Kind.ADVANCE);
    }

    /**
     * 验证 restart 在指定兼容新版本时原位复用编号更新版本号，不兼容新版本同步抛出 IllegalStateException。
     */
    @Test
    void restartValidatesStateAndNewRevisionCompatibilityInPlace() {
        FlowWithSource v1 = sampleFlow(1, true);
        FlowWithSource v2Compatible = sampleFlow(2, true);
        FlowWithSource v3Incompatible = sampleFlow(3, false);

        TaskRun succeededStep1 = TaskRun.builder()
            .tenantId("tenant-a")
            .id("tr-step1")
            .executionId("exec-fail")
            .flowId("approval_flow")
            .taskId("step1")
            .state(new State(State.Type.SUCCESS, List.of(new State.History(State.Type.SUCCESS, Instant.ofEpochMilli(FIXED_NOW - 400L)))))
            .build();
        TaskRun failedStep2 = TaskRun.builder()
            .tenantId("tenant-a")
            .id("tr-step2")
            .executionId("exec-fail")
            .flowId("approval_flow")
            .taskId("step2")
            .state(new State(State.Type.FAILED, List.of(new State.History(State.Type.FAILED, Instant.ofEpochMilli(FIXED_NOW - 100L)))))
            .build();
        ExecutionEnvelope failedEnv = envelopeOf("exec-fail", State.Type.FAILED, List.of(succeededStep1, failedStep2), "500");

        when(executionCasRepository.loadEnvelope("tenant-a", "exec-fail")).thenReturn(Optional.of(failedEnv));
        when(flowDefinitionRepository.findByRevision("tenant-a", "approval_flow", 1, true)).thenReturn(Optional.of(v1));
        when(flowDefinitionRepository.findByRevision("tenant-a", "approval_flow", 2, false)).thenReturn(Optional.of(v2Compatible));
        when(flowDefinitionRepository.findByRevision("tenant-a", "approval_flow", 3, false)).thenReturn(Optional.of(v3Incompatible));
        when(executionCasRepository.compareAndSwap(any(), any(), eq(Snapshot.from("500"))))
            .thenReturn(Optional.of(Snapshot.from("501")));

        // v3 移除了已成功的 step1，必须立即抛出 IllegalStateException
        assertThatThrownBy(() -> executionService.restart(session, "exec-fail", 3))
            .isInstanceOf(IllegalStateException.class);

        // v2 结构兼容，原位复用原编号并更新 flowRevision 为 2
        Execution restarted = executionService.restart(session, "exec-fail", 2);
        assertThat(restarted.getId()).isEqualTo("exec-fail");
        assertThat(restarted.getFlowRevision()).isEqualTo(2);
        assertThat(restarted.getState().getCurrent()).isEqualTo(State.Type.RESTARTED);
        verify(outboundDispatchCoordinator).dispatchAndClearPending(eq("tenant-a"), eq("exec-fail"), anyString(), anyList());
    }

    /**
     * 验证 replay 派生新实例、复制保留步骤的持久化 task_outputs 回执并经统一启动协调器限流派发。
     */
    @Test
    void replayDerivesChildExecutionCopiesPreservedOutputsAndStartsViaCoordinator() {
        FlowWithSource v1 = sampleFlow(1, true);
        TaskRun step1Run = TaskRun.builder()
            .tenantId("tenant-a")
            .id("tr-step1")
            .executionId("exec-src")
            .flowId("approval_flow")
            .taskId("step1")
            .state(new State(State.Type.SUCCESS, List.of(new State.History(State.Type.SUCCESS, Instant.ofEpochMilli(FIXED_NOW - 500L)))))
            .build();
        TaskRun step2Run = TaskRun.builder()
            .tenantId("tenant-a")
            .id("tr-step2")
            .executionId("exec-src")
            .flowId("approval_flow")
            .taskId("step2")
            .state(new State(State.Type.FAILED, List.of(new State.History(State.Type.FAILED, Instant.ofEpochMilli(FIXED_NOW - 100L)))))
            .build();
        ExecutionEnvelope srcEnv = envelopeOf("exec-src", State.Type.FAILED, List.of(step1Run, step2Run), "600");

        when(executionCasRepository.loadEnvelope("tenant-a", "exec-src")).thenReturn(Optional.of(srcEnv));
        when(flowDefinitionRepository.findByRevision("tenant-a", "approval_flow", 1, true)).thenReturn(Optional.of(v1));
        TaskOutputReceipt step1Receipt = TaskOutputReceipt.from(
            "tenant-a",
            "exec-src",
            "step1",
            "tr-step1",
            1,
            State.Type.SUCCESS,
            Map.of("value", "preserved-v1"),
            null,
            FIXED_NOW - 450L
        );
        when(taskOutputRepository.findByExecutionId("tenant-a", "exec-src")).thenReturn(List.of(step1Receipt));
        when(startCoordinator.startSync(any(StartRequest.class)))
            .thenAnswer(invocation -> StartOutcome.created(((StartRequest) invocation.getArgument(0)).prebuiltExecution()));

        Execution replayed = executionService.replay(session, "exec-src", "tr-step2", null);

        assertThat(replayed.getId()).isNotEqualTo("exec-src");
        assertThat(replayed.getOriginalId()).isEqualTo("exec-src");
        verify(taskOutputRepository).upsertReceipt(any(TaskOutputReceipt.class));

        ArgumentCaptor<StartRequest> reqCaptor = ArgumentCaptor.forClass(StartRequest.class);
        verify(startCoordinator).startSync(reqCaptor.capture());
        assertThat(reqCaptor.getValue().parentExecutionId()).isEqualTo("exec-src");
        assertThat(reqCaptor.getValue().originalExecutionId()).isEqualTo("exec-src");
        assertThat(reqCaptor.getValue().prebuiltExecution()).isNotNull();
    }

    /**
     * 验证窄列分页查询、单列 outputs 查询及单 SQL 批量节点轨迹装配（验证 task_outputs 仅查 1 次消灭 N+1）。
     */
    @Test
    void queriesUseNarrowProjectionSingleColumnOutputsAndSingleSqlNodeTraces() {
        ExecutionSummary summary = ExecutionSummary.from(
            "tenant-a",
            "exec-q1",
            "approval_flow",
            1,
            ExecutionKind.NORMAL,
            State.Type.SUCCESS,
            null,
            "exec-q1",
            null,
            null,
            false,
            FIXED_NOW - 1000L,
            FIXED_NOW,
            FIXED_NOW,
            false
        );
        when(executionCasRepository.findByFlowId("tenant-a", "approval_flow", 0, 20)).thenReturn(List.of(summary));
        when(executionCasRepository.getOutputs("tenant-a", "exec-q1")).thenReturn(Optional.of(Map.of("total", 42)));

        assertThat(executionService.findByFlowId(session, "approval_flow", 0, 20)).containsExactly(summary);
        assertThat(executionService.getOutputs(session, "exec-q1")).containsEntry("total", 42);

        TaskRun tr1 = TaskRun.builder()
            .tenantId("tenant-a")
            .id("tr-1")
            .executionId("exec-q1")
            .flowId("approval_flow")
            .taskId("step1")
            .state(new State(
                State.Type.SUCCESS,
                List.of(
                    new State.History(State.Type.CREATED, Instant.ofEpochMilli(FIXED_NOW - 1000L)),
                    new State.History(State.Type.SUCCESS, Instant.ofEpochMilli(FIXED_NOW - 700L))
                )
            ))
            .build();
        TaskRun tr2 = TaskRun.builder()
            .tenantId("tenant-a")
            .id("tr-2")
            .executionId("exec-q1")
            .flowId("approval_flow")
            .taskId("step2")
            .state(new State(
                State.Type.FAILED,
                List.of(
                    new State.History(State.Type.CREATED, Instant.ofEpochMilli(FIXED_NOW - 600L)),
                    new State.History(State.Type.FAILED, Instant.ofEpochMilli(FIXED_NOW - 100L))
                )
            ))
            .build();
        TaskRun tr3 = TaskRun.builder()
            .tenantId("tenant-a")
            .id("tr-3")
            .executionId("exec-q1")
            .flowId("approval_flow")
            .taskId("step3")
            .state(new State(
                State.Type.FAILED,
                List.of(
                    new State.History(State.Type.CREATED, Instant.ofEpochMilli(FIXED_NOW - 200L)),
                    new State.History(State.Type.FAILED, Instant.ofEpochMilli(FIXED_NOW - 50L))
                )
            ))
            .build();
        when(executionCasRepository.loadEnvelope("tenant-a", "exec-q1"))
            .thenReturn(Optional.of(envelopeOf("exec-q1", State.Type.FAILED, List.of(tr1, tr2, tr3), "700")));

        TaskOutputReceipt receipt1 = TaskOutputReceipt.from(
            "tenant-a", "exec-q1", "step1", "tr-1", 1, State.Type.SUCCESS, Map.of("v", "a"), null, FIXED_NOW - 700L
        );
        TaskOutputReceipt receipt2Attempt1 = TaskOutputReceipt.from(
            "tenant-a", "exec-q1", "step2", "tr-2", 1, State.Type.FAILED, Map.of(), "err-1", FIXED_NOW - 300L
        );
        TaskOutputReceipt receipt2Attempt2 = TaskOutputReceipt.from(
            "tenant-a",
            "exec-q1",
            "step2",
            "tr-2",
            2,
            State.Type.FAILED,
            Map.of(TaskOutputReceipt.INTERNAL_FAILURE_META_KEY, Map.of("retryable", false, "errorCode", "BIZ_ERR")),
            "err-2",
            FIXED_NOW - 100L
        );
        TaskOutputReceipt receipt3Mixed = TaskOutputReceipt.from(
            "tenant-a",
            "exec-q1",
            "step3",
            "tr-3",
            1,
            State.Type.FAILED,
            Map.of(
                "partial", "kept",
                TaskOutputReceipt.INTERNAL_FAILURE_META_KEY, Map.of("retryable", true, "errorCode", "TEMP_ERR")
            ),
            "err-3",
            FIXED_NOW - 50L
        );
        when(taskOutputRepository.findByExecutionId("tenant-a", "exec-q1"))
            .thenReturn(List.of(receipt1, receipt2Attempt1, receipt2Attempt2, receipt3Mixed));

        List<NodeTrace> traces = executionService.findNodeTraces(session, "exec-q1");

        assertThat(traces).hasSize(3);
        assertThat(traces.get(0).taskId()).isEqualTo("step1");
        assertThat(traces.get(0).attempt()).isEqualTo(1);
        assertThat(traces.get(0).durationMillis()).isEqualTo(300L);
        assertThat(traces.get(0).outputs()).containsEntry("v", "a");

        assertThat(traces.get(1).taskId()).isEqualTo("step2");
        assertThat(traces.get(1).attempt()).isEqualTo(2);
        assertThat(traces.get(1).errorMessage()).isEqualTo("err-2");
        assertThat(traces.get(1).outputs()).isEmpty();
        assertThat(traces.get(1).durationMillis()).isEqualTo(500L);

        assertThat(traces.get(2).taskId()).isEqualTo("step3");
        assertThat(traces.get(2).attempt()).isEqualTo(1);
        assertThat(traces.get(2).errorMessage()).isEqualTo("err-3");
        assertThat(traces.get(2).outputs())
            .containsExactlyEntriesOf(Map.of("partial", "kept"))
            .doesNotContainKey(TaskOutputReceipt.INTERNAL_FAILURE_META_KEY);
        assertThat(traces.get(2).durationMillis()).isEqualTo(150L);

        // 严格确认仅执行 1 次批量 SQL，消灭 N+1
        verify(taskOutputRepository, times(1)).findByExecutionId("tenant-a", "exec-q1");
    }

    /**
     * 验证 kill() 直接收敛 KILLED 终态时自动拼装并派发 EXECUTION_TERMINATED、SUBFLOW_ENDED 与 UPSTREAM_TERMINATED 联动动作（#33 P0-6）。
     */
    @Test
    @SuppressWarnings("unchecked")
    void killDirectTerminalConvergenceDispatchesTerminalLinkageActions() {
        FlowWithSource flow = sampleFlow(1, true);
        when(flowDefinitionRepository.findByRevision("tenant-a", "approval_flow", 1, true)).thenReturn(Optional.of(flow));

        // 构造无在途叶子任务的 SUBFLOW 子执行且带有 awaitingCaller=true，kill() 将一步直接收敛为 KILLED
        State pausedState = new State(
            State.Type.PAUSED,
            List.of(new State.History(State.Type.PAUSED, Instant.ofEpochMilli(FIXED_NOW - 500L)))
        );
        Execution subflowExec = Execution.builder()
            .tenantId("tenant-a")
            .id("child-subflow-1")
            .flowId("approval_flow")
            .flowRevision(1)
            .state(pausedState)
            .taskRunList(List.of())
            .inputs(Map.of())
            .variables(Map.of())
            .build();
        ExecutionEnvelope subflowEnvelope = ExecutionEnvelope.from(
            subflowExec,
            ExecutionKind.SUBFLOW,
            "parent-exec-1",
            "parent-exec-1",
            "parent-tr-1",
            null,
            null,
            true,
            Map.of(),
            FIXED_NOW - 500L,
            null,
            FIXED_NOW - 500L,
            Snapshot.from("800"),
            Map.of(),
            List.of()
        );
        when(executionCasRepository.loadEnvelope("tenant-a", "child-subflow-1"))
            .thenReturn(Optional.of(subflowEnvelope));
        when(executionCasRepository.findOpenChildren("tenant-a", "child-subflow-1")).thenReturn(List.of());
        when(executionCasRepository.compareAndSwap(any(), any(), eq(Snapshot.from("800"))))
            .thenReturn(Optional.of(Snapshot.from("801")));

        Execution killed = executionService.kill(session, "child-subflow-1");
        assertThat(killed.getState().getCurrent()).isEqualTo(State.Type.KILLED);

        ArgumentCaptor<List<OutboundAction>> actionsCaptor = ArgumentCaptor.forClass(List.class);
        verify(outboundDispatchCoordinator).dispatchAndClearPending(
            eq("tenant-a"),
            eq("child-subflow-1"),
            anyString(),
            actionsCaptor.capture()
        );
        List<OutboundAction> dispatched = actionsCaptor.getValue();
        assertThat(dispatched).anyMatch(action ->
            action.kind() == OutboundAction.Kind.BROADCAST_CONTROL
                && action.controlEvent().type() == FlowControlEvent.Type.EXECUTION_TERMINATED
                && action.controlEvent().finalState() == State.Type.KILLED
        );
        assertThat(dispatched).anyMatch(action ->
            action.kind() == OutboundAction.Kind.ADVANCE
                && action.advanceEvent().type() == FlowAdvanceEvent.Type.SUBFLOW_ENDED
                && "parent-exec-1".equals(action.advanceEvent().executionId())
        );

        // 验证顶层 NORMAL 实例直接 kill 收敛 KILLED 时同步派发 UPSTREAM_TERMINATED
        ExecutionEnvelope normalPaused = envelopeOf("normal-paused-1", State.Type.PAUSED, List.of(), "810");
        when(executionCasRepository.loadEnvelope("tenant-a", "normal-paused-1"))
            .thenReturn(Optional.of(normalPaused));
        when(executionCasRepository.findOpenChildren("tenant-a", "normal-paused-1")).thenReturn(List.of());
        when(executionCasRepository.compareAndSwap(any(), any(), eq(Snapshot.from("810"))))
            .thenReturn(Optional.of(Snapshot.from("811")));

        executionService.kill(session, "normal-paused-1");

        ArgumentCaptor<List<OutboundAction>> normalActionsCaptor = ArgumentCaptor.forClass(List.class);
        verify(outboundDispatchCoordinator).dispatchAndClearPending(
            eq("tenant-a"),
            eq("normal-paused-1"),
            anyString(),
            normalActionsCaptor.capture()
        );
        assertThat(normalActionsCaptor.getValue()).anyMatch(action ->
            action.kind() == OutboundAction.Kind.ADVANCE
                && action.advanceEvent().type() == FlowAdvanceEvent.Type.UPSTREAM_TERMINATED
        );
    }

    /**
     * 验证 restart() 在短事务内纳入流程级并发限流（CON-06）：QUEUE 落 QUEUED 不发推进动作，
     * CANCEL/FAIL 直接落终态并追加终态联动广播（#33 P0-7）。
     */
    @Test
    @SuppressWarnings("unchecked")
    void restartEvaluatesConcurrencyLimitForQueueCancelAndFail() {
        JooqDSLContextWrapper txWrapper = mock(JooqDSLContextWrapper.class);
        Configuration stubConfig = new DefaultConfiguration().set(SQLDialect.POSTGRES);
        when(txWrapper.transactionResult(any(TransactionalCallable.class))).thenAnswer(invocation -> {
            TransactionalCallable<Object> callable = invocation.getArgument(0);
            return callable.run(stubConfig);
        });

        ExecutionService txExecutionService = new ExecutionService(
            startCoordinator,
            advanceEngine,
            executionCasRepository,
            taskOutputRepository,
            flowDefinitionRepository,
            outboundDispatchCoordinator,
            txWrapper,
            FlowClock.fixed(FIXED_NOW)
        );

        FlowWithSource flow = sampleFlow(1, true);
        when(flowDefinitionRepository.findByRevision("tenant-a", "approval_flow", 1, true)).thenReturn(Optional.of(flow));

        // 1. 并发超限 QUEUE：落盘为 QUEUED 且设置 queuedSeq，绝不派发 RESUME_ADVANCE
        ExecutionEnvelope failedQueueEnv = envelopeOf("exec-r-queue", State.Type.FAILED, List.of(), "900");
        when(executionCasRepository.loadEnvelope("tenant-a", "exec-r-queue")).thenReturn(Optional.of(failedQueueEnv));
        when(startCoordinator.evaluateConcurrencyOnRestart(any(DSLContext.class), eq(flow), eq("tenant-a")))
            .thenReturn(ExecutionStartCoordinator.ConcurrencyDecision.queue(7L));
        when(executionCasRepository.compareAndSwap(any(), any(), eq(Snapshot.from("900"))))
            .thenReturn(Optional.of(Snapshot.from("901")));

        Execution queuedResult = txExecutionService.restart(session, "exec-r-queue", null);
        assertThat(queuedResult.getState().getCurrent()).isEqualTo(State.Type.QUEUED);
        verify(outboundDispatchCoordinator, never()).dispatchAndClearPending(eq("tenant-a"), eq("exec-r-queue"), anyString(), anyList());

        // 2. 并发超限 CANCEL：直接收敛为 CANCELLED 并派发 UPSTREAM_TERMINATED 等终态联动动作
        ExecutionEnvelope failedCancelEnv = envelopeOf("exec-r-cancel", State.Type.FAILED, List.of(), "910");
        when(executionCasRepository.loadEnvelope("tenant-a", "exec-r-cancel")).thenReturn(Optional.of(failedCancelEnv));
        when(startCoordinator.evaluateConcurrencyOnRestart(any(DSLContext.class), eq(flow), eq("tenant-a")))
            .thenReturn(ExecutionStartCoordinator.ConcurrencyDecision.cancel());
        when(executionCasRepository.compareAndSwap(any(), any(), eq(Snapshot.from("910"))))
            .thenReturn(Optional.of(Snapshot.from("911")));

        Execution cancelledResult = txExecutionService.restart(session, "exec-r-cancel", null);
        assertThat(cancelledResult.getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
        ArgumentCaptor<List<OutboundAction>> cancelActions = ArgumentCaptor.forClass(List.class);
        verify(outboundDispatchCoordinator).dispatchAndClearPending(
            eq("tenant-a"),
            eq("exec-r-cancel"),
            anyString(),
            cancelActions.capture()
        );
        assertThat(cancelActions.getValue()).anyMatch(action ->
            action.kind() == OutboundAction.Kind.ADVANCE
                && action.advanceEvent().type() == FlowAdvanceEvent.Type.UPSTREAM_TERMINATED
        );
    }

    /**
     * 验证 replay 在 startSync 失败抛异常时绝不写入任何孤儿 task_outputs 行（#33 P2-2）。
     */
    @Test
    void replayDoesNotPersistOrphanTaskOutputsWhenStartSyncFails() {
        FlowWithSource v1 = sampleFlow(1, true);
        TaskRun step1Run = TaskRun.builder()
            .tenantId("tenant-a")
            .id("tr-s1")
            .executionId("exec-orphan-src")
            .flowId("approval_flow")
            .taskId("step1")
            .state(new State(State.Type.SUCCESS, List.of(new State.History(State.Type.SUCCESS, Instant.ofEpochMilli(FIXED_NOW - 500L)))))
            .build();
        TaskRun step2Run = TaskRun.builder()
            .tenantId("tenant-a")
            .id("tr-s2")
            .executionId("exec-orphan-src")
            .flowId("approval_flow")
            .taskId("step2")
            .state(new State(State.Type.FAILED, List.of(new State.History(State.Type.FAILED, Instant.ofEpochMilli(FIXED_NOW - 100L)))))
            .build();
        ExecutionEnvelope srcEnv = envelopeOf("exec-orphan-src", State.Type.FAILED, List.of(step1Run, step2Run), "950");

        when(executionCasRepository.loadEnvelope("tenant-a", "exec-orphan-src")).thenReturn(Optional.of(srcEnv));
        when(flowDefinitionRepository.findByRevision("tenant-a", "approval_flow", 1, true)).thenReturn(Optional.of(v1));
        TaskOutputReceipt receipt = TaskOutputReceipt.from(
            "tenant-a", "exec-orphan-src", "step1", "tr-s1", 1, State.Type.SUCCESS, Map.of("v", 1), null, FIXED_NOW - 400L
        );
        when(taskOutputRepository.findByExecutionId("tenant-a", "exec-orphan-src")).thenReturn(List.of(receipt));
        when(startCoordinator.startSync(any(StartRequest.class)))
            .thenThrow(FlowConflictException.duplicateExecutionId("tenant-a", "dup"));

        assertThatThrownBy(() -> executionService.replay(session, "exec-orphan-src", "tr-s2", null))
            .isInstanceOf(FlowConflictException.class);
        verify(taskOutputRepository, never()).upsertReceipt(any(TaskOutputReceipt.class));
        verify(taskOutputRepository, never()).upsertReceipt(any(), any(TaskOutputReceipt.class));
    }
}
