package org.flow.core.services.session;

import java.util.Map;
import java.util.Optional;

import org.flow.core.async.AsyncOperationsConfiguration;
import org.flow.core.executor.command.Create;
import org.flow.core.executor.command.ExecutionCommand;
import org.flow.core.executor.command.Resume;
import org.flow.core.executor.command.SessionCommand;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.ExecutionKilled;
import org.flow.core.models.executions.ExecutionKilledExecution;
import org.flow.core.models.flows.Flow;
import org.flow.core.models.flows.FlowId;
import org.flow.core.models.flows.State;
import org.flow.core.queues.BroadcastQueueInterface;
import org.flow.core.queues.DispatchQueueInterface;
import org.flow.core.repositories.ExecutionRepositoryInterface;
import org.flow.core.repositories.LogDataStoreInterface;
import org.flow.core.runners.FlowInputOutput;
import org.flow.core.serializers.JacksonMapper;
import org.flow.core.services.AsyncOperationWaiter;
import org.flow.core.services.ExecutionOutputService;
import org.flow.core.services.ExecutionService;
import org.flow.core.services.FlowParsingService;
import org.flow.core.services.FlowService;
import org.flow.core.services.TaskOutputService;
import org.flow.core.storages.StorageInterface;
import org.flow.core.utils.SessionUtil;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.paas.session.Session;
import org.paas.session.SessionUser;

import io.micronaut.context.event.ApplicationEventPublisher;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 覆盖外部 Session 泛型、租户隔离、操作者传递与队列序列化边界。 */
class SessionServicesTest {
    /** 模拟企业信息只保存在 Session 的宿主类型。 */
    static class HostSession extends Session<HostUser> {
        /** 返回会话企业，验证调用方不会读取 user.companyId。 */
        @Override
        public String getCompanyId() { return companyId; }
    }

    /** 宿主会话使用的具体用户类型。 */
    static class HostUser extends SessionUser {
    }

    /** 构造可携带认证凭证的宿主会话，凭证不得进入命令。 */
    private HostSession session(String tenant) {
        var session = new HostSession();
        var user = new HostUser();
        user.setId("user-1");
        user.setName("测试用户");
        user.setCompanyId("wrong-user-company");
        session.setUser(user);
        session.setCompanyId(tenant);
        session.setId("private-session-token");
        return session;
    }

    /** 使用原生执行服务的生产构造器，仅替换存储与基础设施协作者。 */
    @SuppressWarnings("unchecked")
    private ExecutionService executionService(
        FlowService flows, ExecutionRepositoryInterface repository, DispatchQueueInterface<ExecutionCommand> queue) {
        return new ExecutionService(
            flows, mock(StorageInterface.class), repository, mock(LogDataStoreInterface.class),
            mock(FlowInputOutput.class), mock(ApplicationEventPublisher.class),
            mock(FlowParsingService.class), mock(TaskOutputService.class),
            mock(ExecutionOutputService.class), queue, mock(BroadcastQueueInterface.class),
            mock(DispatchQueueInterface.class), mock(AsyncOperationWaiter.class),
            mock(AsyncOperationsConfiguration.class), Optional.empty()
        );
    }

    /** 读取 Session 的企业和用户；拒绝无企业、无用户、无操作者的会话。 */
    @Test
    void validatesIdentityThroughSessionAccessors() {
        var session = session(" tenant-a ");
        assertEquals("tenant-a", SessionUtil.company(session));
        assertEquals("user-1", SessionUtil.user(session).id());
        assertThrows(NullPointerException.class, () -> SessionUtil.user(null));
        session.setCompanyId(" ");
        assertThrows(IllegalArgumentException.class, () -> SessionUtil.user(session));
        session.setCompanyId("tenant-a");
        session.getUser().setId(" ");
        assertThrows(IllegalArgumentException.class, () -> SessionUtil.user(session));
        session.setUser(null);
        assertThrows(NullPointerException.class, () -> SessionUtil.user(session));
    }

    /** 对不同租户使用独立仓储条件；越权目标查不到时不发布控制命令。 */
    @Test
    @SuppressWarnings("unchecked")
    void executionQueriesAndControlsAreTenantScoped() throws Exception {
        var repository = mock(ExecutionRepositoryInterface.class);
        DispatchQueueInterface<ExecutionCommand> queue = mock(DispatchQueueInterface.class);
        var service = executionService(mock(FlowService.class), repository, queue);
        when(repository.findById("tenant-a", "execution-1")).thenReturn(Optional.empty());
        assertTrue(service.findById(session("tenant-a"), "execution-1").isEmpty());
        assertThrows(java.util.NoSuchElementException.class, () -> service.pause(session("tenant-a"), "execution-1"));
        verifyNoInteractions(queue);
        verify(repository, times(2)).findById("tenant-a", "execution-1");
    }

    /** 缺少操作者时，原生服务的查询、创建与控制均不能读取仓储或发布命令。 */
    @Test
    @SuppressWarnings("unchecked")
    void invalidExecutionSessionsCannotReachTheRepositoryOrQueue() {
        var flows = mock(FlowService.class);
        var repository = mock(ExecutionRepositoryInterface.class);
        DispatchQueueInterface<ExecutionCommand> queue = mock(DispatchQueueInterface.class);
        var service = executionService(flows, repository, queue);
        var invalid = session("tenant-a");
        invalid.getUser().setId(" ");

        assertThrows(IllegalArgumentException.class, () -> service.findById(invalid, "execution-1"));
        assertThrows(IllegalArgumentException.class, () -> service.getExecution(invalid, "execution-1"));
        assertThrows(IllegalArgumentException.class, () -> service.getExecutionIfPause(invalid, "execution-1"));
        assertThrows(IllegalArgumentException.class, () -> service.create(invalid, "hello", null, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> service.pause(invalid, "execution-1"));
        assertThrows(IllegalArgumentException.class, () -> service.resume(invalid, "execution-1", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> service.restart(invalid, "execution-1", null));
        assertThrows(IllegalArgumentException.class, () -> service.replay(invalid, "execution-1", "task-1", null));
        verifyNoInteractions(flows, repository, queue);
    }

    /** 创建实例使用会话租户和经过原生校验的版本，持久化最小身份快照。 */
    @Test
    @SuppressWarnings("unchecked")
    void createsAnIdentityEnvelopeWithoutSessionCredentials() throws Exception {
        var flows = mock(FlowService.class);
        var repository = mock(ExecutionRepositoryInterface.class);
        DispatchQueueInterface<ExecutionCommand> queue = mock(DispatchQueueInterface.class);
        var flow = Flow.builder().tenantId("tenant-a").id("hello").revision(3).build();
        var session = session("tenant-a");
        when(flows.getFlowIfExecutableOrThrow(session, "hello", Optional.empty())).thenReturn(flow);
        when(flows.validateForExecution(flow)).thenReturn(Optional.empty());
        var service = executionService(flows, repository, queue);
        var created = service.create(session, "hello", null, Map.of("text", "hi"));
        var capture = ArgumentCaptor.forClass(ExecutionCommand.class);
        verify(queue).emit(capture.capture());
        var envelope = assertInstanceOf(SessionCommand.class, capture.getValue());
        assertEquals(created.executionId(), envelope.executionId());
        assertEquals("user-1", envelope.actorId());
        assertEquals(3, created.flowRevision());
        var json = JacksonMapper.ofJson().writeValueAsString(envelope);
        assertFalse(json.contains("private-session-token"));
        assertFalse(json.contains("wrong-user-company"));
        var restored = assertInstanceOf(SessionCommand.class, JacksonMapper.ofJson().readValue(json, ExecutionCommand.class));
        assertEquals("user-1", restored.actorId());
        assertEquals("tenant-a", restored.tenantId());
        assertEquals(created.operationId(), restored.operationId());
        assertEquals("hi", assertInstanceOf(Create.class, restored.command()).inputs().get("text"));
    }

    /** 命令租户与会话不一致时拒绝组装消息。 */
    @Test
    void rejectsCrossTenantCommands() {
        var create = Create.of(FlowId.of("tenant-b", "hello", 1));
        assertThrows(IllegalArgumentException.class, () -> SessionCommand.from(session("tenant-a"), create));
    }

    /** 支持外部预分配 executionId 创建、指定 taskRunId 恢复以及幂等租户级 kill。 */
    @Test
    @SuppressWarnings("unchecked")
    void supportsPreAllocatedExecutionIdTargetedResumeAndIdempotentKill() throws Exception {
        var flows = mock(FlowService.class);
        var repository = mock(ExecutionRepositoryInterface.class);
        DispatchQueueInterface<ExecutionCommand> commandQueue = mock(DispatchQueueInterface.class);
        BroadcastQueueInterface<ExecutionKilled> killQueue = mock(BroadcastQueueInterface.class);
        var service = new ExecutionService(
            flows, mock(StorageInterface.class), repository, mock(LogDataStoreInterface.class),
            mock(FlowInputOutput.class), mock(ApplicationEventPublisher.class),
            mock(FlowParsingService.class), mock(TaskOutputService.class),
            mock(ExecutionOutputService.class), commandQueue, killQueue,
            mock(DispatchQueueInterface.class), mock(AsyncOperationWaiter.class),
            mock(AsyncOperationsConfiguration.class), Optional.empty()
        );

        var session = session("tenant-a");
        var flow = Flow.builder().tenantId("tenant-a").id("approval-flow").revision(2).build();
        when(flows.getFlowIfExecutableOrThrow(session, "approval-flow", Optional.of(2))).thenReturn(flow);
        when(flows.validateForExecution(flow)).thenReturn(Optional.empty());

        var created = service.create(session, "approval-flow", 2, "exec-fixed-001", Map.of("k", "v"));
        assertEquals("exec-fixed-001", created.executionId());

        Execution paused = Execution.builder()
            .id("exec-fixed-001")
            .tenantId("tenant-a")
            .flowId("approval-flow")
            .flowRevision(2)
            .state(new State(State.Type.PAUSED))
            .build();
        when(repository.findById("tenant-a", "exec-fixed-001")).thenReturn(Optional.of(paused));

        var resumed = service.resume(session, "exec-fixed-001", "tr-branch-b", Map.of("approved", true));
        assertEquals("tr-branch-b", resumed.taskRunId());
        var resumeJson = JacksonMapper.ofJson().writeValueAsString(resumed);
        var restoredResume = assertInstanceOf(Resume.class, JacksonMapper.ofJson().readValue(resumeJson, ExecutionCommand.class));
        assertEquals("tr-branch-b", restoredResume.taskRunId());

        ExecutionKilledExecution killed = service.kill(session, "exec-fixed-001");
        assertEquals("exec-fixed-001", killed.getExecutionId());
        assertEquals("tenant-a", killed.getTenantId());
        assertEquals(ExecutionKilled.State.REQUESTED, killed.getState());
        verify(killQueue, times(1)).emit(killed);

        // 已终态执行再次 kill 幂等不重复广播
        Execution terminated = paused.withState(State.Type.KILLED);
        when(repository.findById("tenant-a", "exec-fixed-001")).thenReturn(Optional.of(terminated));
        service.kill(session, "exec-fixed-001");
        verify(killQueue, times(1)).emit(any(ExecutionKilled.class));
    }
}
