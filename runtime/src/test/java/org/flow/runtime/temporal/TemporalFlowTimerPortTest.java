package org.flow.runtime.temporal;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.flow.core.runtime.events.DelayRequest;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.runtime.ports.FlowTransportPort;
import org.flow.runtime.config.FlowRuntimeProperties;
import org.flow.plugin.core.trigger.Schedule;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.common.v1.Payloads;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.client.schedules.ScheduleAlreadyRunningException;
import io.temporal.client.schedules.ScheduleCalendarSpec;
import io.temporal.client.schedules.ScheduleClient;
import io.temporal.client.schedules.ScheduleHandle;
import io.temporal.client.schedules.ScheduleOptions;
import io.temporal.client.schedules.ScheduleRange;
import io.temporal.client.schedules.ScheduleUpdate;
import io.temporal.client.schedules.ScheduleUpdateInput;
import io.temporal.common.converter.DefaultDataConverter;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import io.temporal.workflow.Functions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link TemporalFlowTimerPort}、{@link FlowWakeupActivityImpl}、{@link FlowDelayPayload}
 * 与 {@link FlowTemporalWorkerRegistrar} 单元测试。
 */
class TemporalFlowTimerPortTest {

    /**
     * 验证 {@code scheduleDelaySync} 正常启动工作流并在 {@link WorkflowExecutionAlreadyStarted} 时幂等吸收。
     */
    @Test
    void scheduleDelaySyncShouldStartAndAbsorbAlreadyStartedIdempotently() {
        WorkflowClient workflowClient = mock(WorkflowClient.class);
        ScheduleClient scheduleClient = mock(ScheduleClient.class);
        WorkflowStub stub = mock(WorkflowStub.class);
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        TemporalFlowTimerPort timerPort = new TemporalFlowTimerPort(
            workflowClient, scheduleClient, properties, FlowClock.fixed(1_000L)
        );

        String workflowId = DelayRequest.delayWorkflowId("t1", "exec-1", "tr-1", "delay-1");
        DelayRequest request = DelayRequest.from(workflowId, "t1", "exec-1", "tr-1", "delay-1", 65_000L, "SLEEP");
        when(workflowClient.newUntypedWorkflowStub(eq(FlowDelayWorkflow.WORKFLOW_TYPE), any(WorkflowOptions.class)))
            .thenReturn(stub);

        timerPort.scheduleDelaySync(request);

        ArgumentCaptor<WorkflowOptions> optionsCaptor = ArgumentCaptor.forClass(WorkflowOptions.class);
        verify(workflowClient).newUntypedWorkflowStub(eq(FlowDelayWorkflow.WORKFLOW_TYPE), optionsCaptor.capture());
        assertThat(optionsCaptor.getValue().getWorkflowId()).isEqualTo(workflowId);
        assertThat(optionsCaptor.getValue().getTaskQueue()).isEqualTo("flow-delay");
        verify(stub).start(FlowDelayPayload.forDelay(request));

        // 重复启动抛 WorkflowExecutionAlreadyStarted 时必须幂等吸收
        WorkflowExecution execution = WorkflowExecution.newBuilder().setWorkflowId(workflowId).setRunId("run-1").build();
        doThrow(new WorkflowExecutionAlreadyStarted(execution, FlowDelayWorkflow.WORKFLOW_TYPE, new RuntimeException("dup")))
            .when(stub).start(any());

        assertThatCode(() -> timerPort.scheduleDelaySync(request)).doesNotThrowAnyException();
    }

    /**
     * 验证 {@code cancelDelaySync} 幂等吸收 {@code NOT_FOUND} 并在取消失败时回退 {@code terminate}。
     */
    @Test
    void cancelDelaySyncShouldAbsorbNotFoundAndFallbackToTerminate() {
        WorkflowClient workflowClient = mock(WorkflowClient.class);
        TemporalFlowTimerPort timerPort = new TemporalFlowTimerPort(
            workflowClient, null, FlowRuntimeProperties.defaults(), FlowClock.fixed(1_000L)
        );

        WorkflowStub notFoundStub = mock(WorkflowStub.class);
        when(workflowClient.newUntypedWorkflowStub("wf-missing")).thenReturn(notFoundStub);
        doThrow(new StatusRuntimeException(Status.NOT_FOUND)).when(notFoundStub).cancel();
        assertThatCode(() -> timerPort.cancelDelaySync("wf-missing")).doesNotThrowAnyException();
        verify(notFoundStub, never()).terminate(anyString());

        WorkflowStub fallbackStub = mock(WorkflowStub.class);
        when(workflowClient.newUntypedWorkflowStub("wf-busy")).thenReturn(fallbackStub);
        doThrow(new StatusRuntimeException(Status.UNAVAILABLE)).when(fallbackStub).cancel();
        assertThatCode(() -> timerPort.cancelDelaySync("wf-busy")).doesNotThrowAnyException();
        verify(fallbackStub).terminate("Flow delay cancelled");
    }

    /**
     * 验证 {@code syncCronSchedule} 支持创建、冲突转更新（含暂停态）、{@code withSeconds=true} 6 段含秒映射与删除。
     */
    @Test
    @SuppressWarnings("unchecked")
    void syncCronScheduleShouldSupportFiveFieldSixFieldWithSecondsPauseAndDelete() {
        WorkflowClient workflowClient = mock(WorkflowClient.class);
        ScheduleClient scheduleClient = mock(ScheduleClient.class);
        ScheduleHandle handle = mock(ScheduleHandle.class);
        when(scheduleClient.getHandle("flow-cron:t1:flow-1:daily")).thenReturn(handle);

        TemporalFlowTimerPort timerPort = new TemporalFlowTimerPort(
            workflowClient, scheduleClient, FlowRuntimeProperties.defaults(), FlowClock.fixed(1_000L)
        );

        TriggerRecord active = TriggerRecord.config(
            "t1", "flow-1", "daily", null, false, null,
            Map.of("triggerType", Schedule.class.getName(), "cron", "0 9 * * *", "timezone", "Asia/Shanghai"),
            1_000L
        );

        // 1. 首次创建 5 段 Cron
        timerPort.syncCronSchedule(active);
        ArgumentCaptor<io.temporal.client.schedules.Schedule> createdCaptor =
            ArgumentCaptor.forClass(io.temporal.client.schedules.Schedule.class);
        verify(scheduleClient).createSchedule(
            eq("flow-cron:t1:flow-1:daily"),
            createdCaptor.capture(),
            any(ScheduleOptions.class)
        );
        assertThat(createdCaptor.getValue().getSpec().getCronExpressions()).containsExactly("0 9 * * *");
        assertThat(createdCaptor.getValue().getSpec().getTimeZoneName()).isEqualTo("Asia/Shanghai");
        assertThat(createdCaptor.getValue().getState().isPaused()).isFalse();

        // 2. withSeconds=true 6 段含秒 Cron 映射至 ScheduleCalendarSpec
        TriggerRecord secondsCron = TriggerRecord.config(
            "t1", "flow-1", "sec-job", "flow-cron:t1:flow-1:sec-job", false, null,
            Map.of(
                "type", Schedule.class.getName(),
                "cron", "*/15 0-30/5 9-17 * JAN-DEC MON-FRI",
                "withSeconds", true,
                "timezone", "UTC"
            ),
            1_500L
        );
        timerPort.syncCronSchedule(secondsCron);
        ArgumentCaptor<io.temporal.client.schedules.Schedule> secCaptor =
            ArgumentCaptor.forClass(io.temporal.client.schedules.Schedule.class);
        verify(scheduleClient).createSchedule(
            eq("flow-cron:t1:flow-1:sec-job"),
            secCaptor.capture(),
            any(ScheduleOptions.class)
        );
        assertThat(secCaptor.getValue().getSpec().getCronExpressions()).isNullOrEmpty();
        assertThat(secCaptor.getValue().getSpec().getCalendars()).hasSize(1);
        ScheduleCalendarSpec cal = secCaptor.getValue().getSpec().getCalendars().getFirst();
        assertThat(cal.getSeconds()).containsExactly(new ScheduleRange(0, 59, 15));
        assertThat(cal.getMinutes()).containsExactly(new ScheduleRange(0, 30, 5));
        assertThat(cal.getHour()).containsExactly(new ScheduleRange(9, 17, 1));
        assertThat(cal.getDayOfWeek()).containsExactly(new ScheduleRange(1, 5, 1));

        // 3. 已存在时更新并置暂停态
        TriggerRecord paused = TriggerRecord.config(
            "t1", "flow-1", "daily", "flow-cron:t1:flow-1:daily", true, null,
            Map.of("cron", "0 10 * * *"),
            2_000L
        );
        doThrow(new ScheduleAlreadyRunningException(new RuntimeException("exists")))
            .when(scheduleClient).createSchedule(eq("flow-cron:t1:flow-1:daily"), any(), any());
        timerPort.syncCronSchedule(paused);

        ArgumentCaptor<Functions.Func1<ScheduleUpdateInput, ScheduleUpdate>> updateCaptor =
            ArgumentCaptor.forClass(Functions.Func1.class);
        verify(handle).update(updateCaptor.capture());
        ScheduleUpdate updateResult = updateCaptor.getValue().apply(mock(ScheduleUpdateInput.class));
        assertThat(updateResult.getSchedule().getSpec().getCronExpressions()).containsExactly("0 10 * * *");
        assertThat(updateResult.getSchedule().getState().isPaused()).isTrue();

        // 4. 删除时调用 delete 并幂等吸收 NOT_FOUND
        TriggerRecord deleted = TriggerRecord.config(
            "t1", "flow-1", "daily", "flow-cron:t1:flow-1:daily", true, null,
            Map.of("cron", "0 10 * * *", "deleted", true),
            3_000L
        );
        doThrow(new StatusRuntimeException(Status.NOT_FOUND)).when(handle).delete();
        assertThatCode(() -> timerPort.syncCronSchedule(deleted)).doesNotThrowAnyException();
        verify(handle).delete();
    }

    /**
     * 验证 {@code syncDateTriggers} 跨 Pod/重启后仅凭持久化 {@code previousEpochMillisList} 即可无状态 diff 取消失效旧点，
     * 且将触发器 {@code inputs} 完整透传至 {@link FlowDelayPayload}。
     */
    @Test
    void syncDateTriggersShouldStatelesslyCancelPreviousDatesAndForwardInputs() {
        WorkflowClient workflowClient = mock(WorkflowClient.class);
        WorkflowStub startStub = mock(WorkflowStub.class);
        WorkflowStub cancelStub20k = mock(WorkflowStub.class);
        WorkflowStub cancelStub30k = mock(WorkflowStub.class);
        WorkflowStub cancelStub40k = mock(WorkflowStub.class);

        when(workflowClient.newUntypedWorkflowStub(eq(FlowDelayWorkflow.WORKFLOW_TYPE), any(WorkflowOptions.class)))
            .thenReturn(startStub);
        when(workflowClient.newUntypedWorkflowStub("flow-date:t1:flow-1:dates:20000")).thenReturn(cancelStub20k);
        when(workflowClient.newUntypedWorkflowStub("flow-date:t1:flow-1:dates:30000")).thenReturn(cancelStub30k);
        when(workflowClient.newUntypedWorkflowStub("flow-date:t1:flow-1:dates:40000")).thenReturn(cancelStub40k);

        // 全新冷启动实例（内存缓存为空），收到新日期 [30_000, 40_000] 与持久化历史日期 [20_000, 30_000]
        TemporalFlowTimerPort coldPodTimerPort = new TemporalFlowTimerPort(
            workflowClient, null, FlowRuntimeProperties.defaults(), FlowClock.fixed(10_000L)
        );
        Map<String, Object> inputs = Map.of("tenantParam", "alpha");

        coldPodTimerPort.syncDateTriggers(
            "t1", "flow-1", "dates",
            List.of(5_000L, 30_000L, 40_000L),
            List.of(20_000L, 30_000L),
            inputs
        );

        // 20_000 不在新列表中，即使冷启动内存为空也必须被取消；30_000 保留不被取消
        verify(cancelStub20k).cancel();
        verify(cancelStub30k, never()).cancel();
        assertThat(coldPodTimerPort.trackedDateTriggers("t1", "flow-1", "dates")).containsExactly(30_000L, 40_000L);

        ArgumentCaptor<Object[]> startArgsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(startStub, times(2)).start(startArgsCaptor.capture());
        FlowDelayPayload startedFirst = (FlowDelayPayload) startArgsCaptor.getAllValues().get(0)[0];
        assertThat(startedFirst.inputs()).containsEntry("tenantParam", "alpha");
        assertThat(startedFirst.fireAtMillis()).isEqualTo(30_000L);

        // 清空全部（如流程禁用/删除） -> 取消 30_000 与 40_000
        coldPodTimerPort.syncDateTriggers("t1", "flow-1", "dates", List.of(), List.of(30_000L, 40_000L), Map.of());
        verify(cancelStub30k).cancel();
        verify(cancelStub40k).cancel();
        assertThat(coldPodTimerPort.trackedDateTriggers("t1", "flow-1", "dates")).isEmpty();
    }

    /**
     * 验证 {@link FlowWakeupActivityImpl} 按用途准确发布 {@code DELAY_FIRED} 或 {@code CRON_TRIGGER}，
     * 并校验 {@link FlowDelayPayload} 在 Temporal {@link DefaultDataConverter} 下的无损序列化往返。
     */
    @Test
    void wakeupActivityAndPayloadConverterShouldWorkEndToEnd() {
        FlowTransportPort transportPort = mock(FlowTransportPort.class);
        FlowClock clock = FlowClock.fixed(99_000L);
        FlowWakeupActivityImpl activity = new FlowWakeupActivityImpl(transportPort, clock);

        // 1. 执行内延迟唤醒 -> DELAY_FIRED
        DelayRequest delayReq = DelayRequest.from("wf-1", "t1", "exec-1", "tr-1", "d-1", 95_000L, "PAUSE_TIMEOUT");
        FlowDelayPayload delayPayload = FlowDelayPayload.forDelay(delayReq);

        Optional<Payloads> serialized = DefaultDataConverter.STANDARD_INSTANCE.toPayloads(delayPayload);
        assertThat(serialized).isPresent();
        FlowDelayPayload roundTripped = DefaultDataConverter.STANDARD_INSTANCE.fromPayloads(
            0, serialized, FlowDelayPayload.class, FlowDelayPayload.class
        );
        assertThat(roundTripped).isEqualTo(delayPayload);

        activity.dispatchWakeup(roundTripped, 95_000L);

        ArgumentCaptor<FlowAdvanceEvent> eventCaptor = ArgumentCaptor.forClass(FlowAdvanceEvent.class);
        verify(transportPort, times(1)).publishAdvanceSync(eventCaptor.capture());
        FlowAdvanceEvent delayEvent = eventCaptor.getValue();
        assertThat(delayEvent.type()).isEqualTo(FlowAdvanceEvent.Type.DELAY_FIRED);
        assertThat(delayEvent.tenantId()).isEqualTo("t1");
        assertThat(delayEvent.executionId()).isEqualTo("exec-1");
        assertThat(delayEvent.taskRunId()).isEqualTo("tr-1");
        assertThat(delayEvent.delayId()).isEqualTo("d-1");
        assertThat(delayEvent.occurredAt()).isEqualTo(99_000L);

        // 2. Cron 定时唤醒 -> CRON_TRIGGER 且确定性 executionId 在重试时完全一致
        FlowDelayPayload cronPayload = FlowDelayPayload.forCron("t1", "flow-cron", "daily", Map.of("env", "prod"));
        activity.dispatchWakeup(cronPayload, 120_000L);
        activity.dispatchWakeup(cronPayload, 120_000L);

        ArgumentCaptor<FlowAdvanceEvent> allEventsCaptor = ArgumentCaptor.forClass(FlowAdvanceEvent.class);
        verify(transportPort, times(3)).publishAdvanceSync(allEventsCaptor.capture());
        List<FlowAdvanceEvent> captured = allEventsCaptor.getAllValues();
        FlowAdvanceEvent cronEvent1 = captured.get(1);
        FlowAdvanceEvent cronEvent2 = captured.get(2);
        assertThat(cronEvent1.type()).isEqualTo(FlowAdvanceEvent.Type.CRON_TRIGGER);
        assertThat(cronEvent1.executionId()).isEqualTo(cronEvent2.executionId());
        assertThat(cronEvent1.triggerMeta())
            .containsEntry("flowId", "flow-cron")
            .containsEntry("triggerId", "daily")
            .containsEntry("fireAtMillis", 120_000L)
            .containsEntry("inputs", Map.of("env", "prod"));
    }

    /**
     * 验证 {@link FlowTemporalWorkerRegistrar} 基于复用的 {@link WorkflowClient} 内部托管私有 {@link WorkerFactory}：
     * 幂等启动、停机仅优雅关闭自身私有工厂，绝不与宿主 {@link WorkerFactory} 产生任何竞态或耦合。
     */
    @Test
    void workerRegistrarShouldOwnDedicatedPrivateWorkerFactoryWithoutTouchingHostFactory() {
        WorkflowClient workflowClient = mock(WorkflowClient.class);
        WorkerFactory dedicatedFactory = mock(WorkerFactory.class);
        Worker flowWorker = mock(Worker.class);
        FlowWakeupActivity wakeupActivity = mock(FlowWakeupActivity.class);
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();

        when(dedicatedFactory.newWorker("flow-delay")).thenReturn(flowWorker);
        when(dedicatedFactory.isShutdown()).thenReturn(false);

        FlowTemporalWorkerRegistrar registrar = new FlowTemporalWorkerRegistrar(
            workflowClient,
            wakeupActivity,
            properties,
            client -> dedicatedFactory
        );

        registrar.registerAndStart();
        registrar.registerAndStart();

        verify(dedicatedFactory, times(1)).newWorker("flow-delay");
        verify(flowWorker, times(1)).registerWorkflowImplementationTypes(FlowDelayWorkflowImpl.class);
        verify(flowWorker, times(1)).registerActivitiesImplementations(wakeupActivity);
        verify(dedicatedFactory, times(1)).start();

        registrar.stop();
        verify(flowWorker).suspendPolling();
        verify(dedicatedFactory).shutdown();
    }
}
