package org.flow.core.services;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.runtime.engine.ExecutionStartCoordinator;
import org.flow.core.runtime.engine.StartOutcome;
import org.flow.core.runtime.engine.StartRequest;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.Snapshot;
import org.flow.core.runtime.persistence.ExecutionCasRepository;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.ports.ExecutionTerminalWaiter;
import org.flow.core.services.FlowWebhookService.WebhookRequest;
import org.flow.core.services.FlowWebhookService.WebhookResponse;
import org.flow.plugin.core.trigger.Webhook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link FlowWebhookService} 与 {@link ExecutionTerminalWaiter} 单元测试：
 * 覆盖凭证常量时间比对、禁用/草稿/不存在拦截、异步与同步等待唤醒、极速终结 DB 兜底及并发防泄漏。
 */
class FlowWebhookServiceTest {
    private static final long FIXED_NOW = 1_735_200_000_000L;

    private FlowDefinitionRepository flowDefinitionRepository;
    private ExecutionCasRepository executionCasRepository;
    private ExecutionStartCoordinator startCoordinator;
    private ExecutionTerminalWaiter terminalWaiter;
    private FlowWebhookService webhookService;

    /**
     * 初始化纯内存仓储替身与真实 {@link ExecutionTerminalWaiter}。
     */
    @BeforeEach
    void setUp() {
        flowDefinitionRepository = mock(FlowDefinitionRepository.class);
        executionCasRepository = mock(ExecutionCasRepository.class);
        startCoordinator = mock(ExecutionStartCoordinator.class);
        terminalWaiter = new ExecutionTerminalWaiter();
        webhookService = new FlowWebhookService(
            flowDefinitionRepository,
            executionCasRepository,
            startCoordinator,
            terminalWaiter,
            FlowClock.fixed(FIXED_NOW)
        );
    }

    /**
     * 构造包含单个 Webhook 触发器的流程定义。
     *
     * @param disabledFlow 流程是否禁用
     * @param disabledTrigger 触发器是否禁用
     * @param wait 是否同步等待终态
     * @param key 触发器密钥
     * @return 流程定义
     */
    private static FlowWithSource webhookFlow(
        boolean disabledFlow,
        boolean disabledTrigger,
        boolean wait,
        boolean returnOutputs,
        String key,
        Map<String, Object> triggerInputs
    ) {
        Webhook trigger = Webhook.builder()
            .id("wh_trigger")
            .type(Webhook.class.getName())
            .key(key)
            .wait(wait)
            .returnOutputs(returnOutputs)
            .disabled(disabledTrigger)
            .inputs(triggerInputs)
            .build();
        return FlowWithSource.builder()
            .tenantId("tenant-a")
            .id("hook_flow")
            .revision(1)
            .disabled(disabledFlow)
            .draft(false)
            .deleted(false)
            .triggers(List.of(trigger))
            .tasks(List.of())
            .build();
    }

    private static FlowWithSource webhookFlow(boolean disabledFlow, boolean disabledTrigger, boolean wait, String key) {
        return webhookFlow(disabledFlow, disabledTrigger, wait, wait, key, Map.of("fromTrigger", "yes"));
    }

    /**
     * 构造指定状态的执行对象。
     *
     * @param executionId 实例编号
     * @param stateType 状态类型
     * @return 执行对象
     */
    private static Execution executionOf(String executionId, State.Type stateType) {
        return Execution.builder()
            .tenantId("tenant-a")
            .id(executionId)
            .flowId("hook_flow")
            .flowRevision(1)
            .state(new State(stateType, List.of(new State.History(stateType, Instant.ofEpochMilli(FIXED_NOW)))))
            .build();
    }

    /**
     * 验证 ExecutionTerminalWaiter 支持同实例多并发等待者、忽略非终态事件并自动清理防泄漏。
     *
     * @throws Exception Future 获取异常
     */
    @Test
    void terminalWaiterSupportsMultipleWaitersAndCleansUpOnCompleteOrUnregister() throws Exception {
        CompletableFuture<FlowControlEvent> waiter1 = terminalWaiter.register("tenant-a", "exec-w1");
        CompletableFuture<FlowControlEvent> waiter2 = terminalWaiter.register("tenant-a", "exec-w1");
        assertThat(terminalWaiter.activeWaiterCount()).isEqualTo(2);

        // KILL 事件绝不应误唤醒终态等待者
        terminalWaiter.complete(FlowControlEvent.kill("ev-k", "tenant-a", "exec-w1", List.of(), FIXED_NOW));
        assertThat(waiter1.isDone()).isFalse();
        assertThat(waiter2.isDone()).isFalse();

        FlowControlEvent terminal = FlowControlEvent.executionTerminated(
            "ev-t", "tenant-a", "exec-w1", State.Type.SUCCESS, Map.of("ok", true), FIXED_NOW
        );
        terminalWaiter.complete(terminal);

        assertThat(waiter1.get(1, TimeUnit.SECONDS)).isEqualTo(terminal);
        assertThat(waiter2.get(1, TimeUnit.SECONDS)).isEqualTo(terminal);
        assertThat(terminalWaiter.activeWaiterCount()).isZero();

        CompletableFuture<FlowControlEvent> waiter3 = terminalWaiter.register("tenant-a", "exec-w2");
        assertThat(terminalWaiter.activeWaiterCount()).isEqualTo(1);
        terminalWaiter.unregister("tenant-a", "exec-w2");
        assertThat(waiter3.isCancelled()).isTrue();
        assertThat(terminalWaiter.activeWaiterCount()).isZero();
    }

    /**
     * 验证缺失正式版、禁用流程/触发器及错误凭证全部同步拒绝且不启动实例（TRG-07）。
     */
    @Test
    void rejectsMissingDisabledOrInvalidKeyRequests() {
        when(flowDefinitionRepository.findLatestPublished("tenant-a", "missing")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> webhookService.handle("tenant-a", "missing", "wh_trigger", "secret", null))
            .isInstanceOf(NoSuchElementException.class);

        when(flowDefinitionRepository.findLatestPublished("tenant-a", "hook_flow"))
            .thenReturn(Optional.of(webhookFlow(true, false, false, "secret-123")));
        assertThatThrownBy(() -> webhookService.handle("tenant-a", "hook_flow", "wh_trigger", "secret-123", null))
            .isInstanceOf(IllegalStateException.class);

        when(flowDefinitionRepository.findLatestPublished("tenant-a", "hook_flow"))
            .thenReturn(Optional.of(webhookFlow(false, true, false, "secret-123")));
        assertThatThrownBy(() -> webhookService.handle("tenant-a", "hook_flow", "wh_trigger", "secret-123", null))
            .isInstanceOf(IllegalStateException.class);

        when(flowDefinitionRepository.findLatestPublished("tenant-a", "hook_flow"))
            .thenReturn(Optional.of(webhookFlow(false, false, false, "secret-123")));
        assertThatThrownBy(() -> webhookService.handle("tenant-a", "hook_flow", "wh_trigger", "secret-124", null))
            .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> webhookService.handle("tenant-a", "hook_flow", "unknown_trigger", "secret-123", null))
            .isInstanceOf(NoSuchElementException.class);

        verifyNoInteractions(startCoordinator);
    }

    /**
     * 验证异步回调模式（wait=false）立即启动并返回初始态，不占用终态等待器（TRG-05）。
     */
    @Test
    void handlesAsyncWebhookWithoutBlocking() {
        when(flowDefinitionRepository.findLatestPublished("tenant-a", "hook_flow"))
            .thenReturn(Optional.of(webhookFlow(false, false, false, "secret-123")));
        when(startCoordinator.startSync(any(StartRequest.class))).thenAnswer(invocation -> {
            StartRequest req = invocation.getArgument(0);
            return StartOutcome.created(executionOf(req.executionId(), State.Type.CREATED));
        });

        WebhookRequest request = WebhookRequest.from(
            Map.of("orderId", "O-1"),
            Map.of("X-Source", List.of("crm")),
            Map.of("mode", List.of("fast")),
            Map.of("extra", "val"),
            null
        );
        WebhookResponse response = webhookService.handle("tenant-a", "hook_flow", "wh_trigger", "secret-123", request);

        assertThat(response.state()).isEqualTo(State.Type.CREATED);
        assertThat(response.outputs()).isEmpty();
        assertThat(terminalWaiter.activeWaiterCount()).isZero();

        ArgumentCaptor<StartRequest> reqCaptor = ArgumentCaptor.forClass(StartRequest.class);
        verify(startCoordinator).startSync(reqCaptor.capture());
        assertThat(reqCaptor.getValue().awaitingCaller()).isFalse();
        assertThat(reqCaptor.getValue().inputs()).containsEntry("fromTrigger", "yes").containsEntry("extra", "val");
    }

    /**
     * 验证同步回调模式（wait=true）先注册 Future 再启动，被跨 Pod 广播唤醒后返回终态输出且零泄漏（TRG-06）。
     */
    @Test
    void handlesSyncWebhookAndWakesOnTerminalBroadcast() {
        when(flowDefinitionRepository.findLatestPublished("tenant-a", "hook_flow"))
            .thenReturn(Optional.of(webhookFlow(false, false, true, "secret-123")));
        when(executionCasRepository.loadEnvelope(any(), any())).thenReturn(Optional.empty());
        when(startCoordinator.startSync(any(StartRequest.class))).thenAnswer(invocation -> {
            StartRequest req = invocation.getArgument(0);
            // 验证在 startSync 调用之前等待者已经完成注册（防竞态丢信号）
            assertThat(req.awaitingCaller()).isTrue();
            assertThat(terminalWaiter.activeWaiterCount()).isEqualTo(1);
            String execId = req.executionId();
            Thread notifier = new Thread(() -> terminalWaiter.complete(
                FlowControlEvent.executionTerminated(
                    "ev-term",
                    "tenant-a",
                    execId,
                    State.Type.SUCCESS,
                    Map.of("answer", "done"),
                    FIXED_NOW + 50L
                )
            ));
            notifier.start();
            return StartOutcome.created(executionOf(execId, State.Type.CREATED));
        });

        WebhookRequest request = WebhookRequest.from(null, null, null, null, 3_000L);
        WebhookResponse response = webhookService.handle("tenant-a", "hook_flow", "wh_trigger", "secret-123", request);

        assertThat(response.state()).isEqualTo(State.Type.SUCCESS);
        assertThat(response.outputs()).containsEntry("answer", "done");
        assertThat(terminalWaiter.activeWaiterCount()).isZero();
    }

    /**
     * 验证同步回调遇到极速终结（广播早到或尚未广播但 DB 已终态）时通过 DB 兜底回查立即返回。
     */
    @Test
    void syncWebhookFallsBackToDatabaseTerminalStateOnFastCompletion() {
        when(flowDefinitionRepository.findLatestPublished("tenant-a", "hook_flow"))
            .thenReturn(Optional.of(webhookFlow(false, false, true, "secret-123")));
        when(startCoordinator.startSync(any(StartRequest.class))).thenAnswer(invocation -> {
            StartRequest req = invocation.getArgument(0);
            Execution terminalExec = executionOf(req.executionId(), State.Type.SUCCESS);
            ExecutionEnvelope terminalEnvelope = ExecutionEnvelope.from(
                terminalExec,
                ExecutionKind.NORMAL,
                null,
                req.executionId(),
                null,
                null,
                null,
                true,
                Map.of("fast", 1),
                FIXED_NOW,
                FIXED_NOW + 5L,
                FIXED_NOW + 5L,
                Snapshot.from("900"),
                Map.of(),
                List.of()
            );
            when(executionCasRepository.loadEnvelope("tenant-a", req.executionId()))
                .thenReturn(Optional.of(terminalEnvelope));
            return StartOutcome.created(executionOf(req.executionId(), State.Type.CREATED));
        });

        WebhookResponse response = webhookService.handle(
            "tenant-a", "hook_flow", "wh_trigger", "secret-123", WebhookRequest.from(null, null, null, null, 500L)
        );

        assertThat(response.state()).isEqualTo(State.Type.SUCCESS);
        assertThat(response.outputs()).containsEntry("fast", 1);
        assertThat(terminalWaiter.activeWaiterCount()).isZero();
    }

    /**
     * 验证同步回调超时时抛出 IllegalStateException 且 finally 彻底注销等待者防内存泄漏。
     */
    @Test
    void syncWebhookTimeoutThrowsAndUnregistersWaiter() {
        when(flowDefinitionRepository.findLatestPublished("tenant-a", "hook_flow"))
            .thenReturn(Optional.of(webhookFlow(false, false, true, "secret-123")));
        when(executionCasRepository.loadEnvelope(any(), any())).thenReturn(Optional.empty());
        when(startCoordinator.startSync(any(StartRequest.class))).thenAnswer(invocation -> {
            StartRequest req = invocation.getArgument(0);
            return StartOutcome.created(executionOf(req.executionId(), State.Type.CREATED));
        });

        assertThatThrownBy(() -> webhookService.handle(
            "tenant-a", "hook_flow", "wh_trigger", "secret-123", WebhookRequest.from(null, null, null, null, 80L)
        )).isInstanceOf(IllegalStateException.class);
        assertThat(terminalWaiter.activeWaiterCount()).isZero();
    }

    /**
     * 验证 webhook.inputs 中的 Pebble 表达式按 trigger.body / headers / parameters 渲染并合并输入（#33 P1-15）。
     */
    @Test
    void rendersWebhookInputTemplatesWithTriggerPayload() {
        FlowWithSource templatedFlow = webhookFlow(
            false,
            false,
            false,
            false,
            "secret-123",
            Map.of(
                "orderId", "{{ trigger.body.orderId }}",
                "source", "{{ trigger.headers['X-Source'][0] }}",
                "mode", "{{ trigger.parameters.mode[0] }}"
            )
        );
        when(flowDefinitionRepository.findLatestPublished("tenant-a", "hook_flow"))
            .thenReturn(Optional.of(templatedFlow));
        when(startCoordinator.startSync(any(StartRequest.class))).thenAnswer(invocation -> {
            StartRequest req = invocation.getArgument(0);
            return StartOutcome.created(executionOf(req.executionId(), State.Type.CREATED));
        });

        WebhookRequest request = WebhookRequest.from(
            Map.of("orderId", "ORD-9001"),
            Map.of("X-Source", List.of("erp")),
            Map.of("mode", List.of("express")),
            Map.of("extra", "ok"),
            null
        );
        webhookService.handle("tenant-a", "hook_flow", "wh_trigger", "secret-123", request);

        ArgumentCaptor<StartRequest> reqCaptor = ArgumentCaptor.forClass(StartRequest.class);
        verify(startCoordinator).startSync(reqCaptor.capture());
        assertThat(reqCaptor.getValue().inputs())
            .containsEntry("orderId", "ORD-9001")
            .containsEntry("source", "erp")
            .containsEntry("mode", "express")
            .containsEntry("extra", "ok");
    }

    /**
     * 验证同步回调模式严格遵守 returnOutputs 开关：为 false 时返回空 outputs，为 true 时返回流程输出（#33 P1-15）。
     */
    @Test
    void syncWebhookRespectsReturnOutputsSwitch() {
        FlowWithSource waitNoOutputsFlow = webhookFlow(
            false,
            false,
            true,
            false,
            "secret-123",
            Map.of()
        );
        when(flowDefinitionRepository.findLatestPublished("tenant-a", "hook_flow"))
            .thenReturn(Optional.of(waitNoOutputsFlow));
        when(executionCasRepository.loadEnvelope(any(), any())).thenReturn(Optional.empty());
        when(startCoordinator.startSync(any(StartRequest.class))).thenAnswer(invocation -> {
            StartRequest req = invocation.getArgument(0);
            String execId = req.executionId();
            Thread notifier = new Thread(() -> terminalWaiter.complete(
                FlowControlEvent.executionTerminated(
                    "ev-hide",
                    "tenant-a",
                    execId,
                    State.Type.SUCCESS,
                    Map.of("secretOutput", "must-not-leak"),
                    FIXED_NOW + 10L
                )
            ));
            notifier.start();
            return StartOutcome.created(executionOf(execId, State.Type.CREATED));
        });

        WebhookResponse response = webhookService.handle(
            "tenant-a", "hook_flow", "wh_trigger", "secret-123", WebhookRequest.from(null, null, null, null, 3_000L)
        );
        assertThat(response.state()).isEqualTo(State.Type.SUCCESS);
        assertThat(response.outputs()).isEmpty();
        assertThat(terminalWaiter.activeWaiterCount()).isZero();
    }
}
