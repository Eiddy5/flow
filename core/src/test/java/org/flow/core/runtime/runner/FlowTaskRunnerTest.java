package org.flow.core.runtime.runner;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.flow.core.models.Label;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.State;
import org.flow.core.models.property.Property;
import org.flow.core.models.tasks.Output;
import org.flow.core.models.tasks.RunnableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.runners.DefaultRunContext;
import org.flow.core.runners.RunContext;
import org.flow.core.runners.RunContextFactory;
import org.flow.core.runners.RunContextLogger;
import org.flow.core.runners.VariableRenderer;
import org.flow.core.runners.configuration.VariableConfiguration;
import org.flow.core.runners.pebble.PebbleEngineFactory;
import org.flow.core.runtime.engine.support.EngineStateStore;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.flow.core.runtime.events.FlowTaskDispatchEvent;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.LoopRunMeta;
import org.flow.core.runtime.model.Snapshot;
import org.flow.core.runtime.model.TaskOutputReceipt;
import org.flow.core.runtime.persistence.ExecutionCasRepository;
import org.flow.core.runtime.persistence.TaskOutputRepository;
import org.flow.core.runtime.ports.FlowNodeContext;
import org.flow.core.runtime.ports.FlowSessionResolver;
import org.flow.core.runtime.support.InMemoryFlowTransport;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.flow.plugin.api.exceptions.FlowNodeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.paas.common.util.StringUtil;
import org.paas.session.DefaultSession;
import org.paas.session.User;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import io.micronaut.context.ApplicationContext;
import io.pebbletemplates.pebble.PebbleEngine;
import jakarta.inject.Inject;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link FlowTaskRunner}、{@link DefaultFlowNodeContext} 与 {@link FlowNodeContextHolder} 的纯内存单元测试，
 * 覆盖正常执行与防缓存串值渲染、C8 尝试级回执幂等与重试隔离、超时中断、{@link FlowNodeException} 语义透传、
 * 256KB 输出上限护栏、DI 注入及防漏杀双保险机制。
 */
class FlowTaskRunnerTest {
    private static final String TENANT_ID = "tenant-alpha";
    private static final String ACTOR_ID = "user-1001";
    private static final String FLOW_ID = "order-flow";

    private InMemoryTaskOutputRepository taskOutputRepository;
    private InMemoryExecutionCasRepository executionCasRepository;
    private InMemoryFlowTransport transport;
    private TestRunContextFactory runContextFactory;
    private FlowClock.MutableFlowClock clock;
    private AtomicInteger sessionResolveCalls;
    private FlowSessionResolver<DefaultSession, User> sessionResolver;
    private FlowTaskRunner runner;

    /**
     * 初始化纯内存仓储替身、传输替身、可控时钟与默认 {@link FlowTaskRunner} 实例。
     */
    @BeforeEach
    void setUp() {
        taskOutputRepository = new InMemoryTaskOutputRepository();
        executionCasRepository = new InMemoryExecutionCasRepository();
        transport = new InMemoryFlowTransport();
        runContextFactory = new TestRunContextFactory();
        clock = FlowClock.mutable(1_700_000_000_000L);
        sessionResolveCalls = new AtomicInteger(0);
        sessionResolver = (tenantId, actorId, labels) -> {
            sessionResolveCalls.incrementAndGet();
            DefaultSession session = new DefaultSession();
            session.setCompanyId(tenantId);
            User user = new User();
            user.setUserId(actorId);
            session.setUser(user);
            return Optional.of(session);
        };
        runner = new FlowTaskRunner(
            taskOutputRepository,
            executionCasRepository,
            transport,
            runContextFactory,
            clock,
            sessionResolver,
            null,
            null,
            FlowTaskRunnerProperties.of(5_000L, FlowTaskRunnerProperties.DEFAULT_MAX_OUTPUT_BYTES, 4),
            null
        );
    }

    /**
     * 测试结束后关闭运行器线程池并验证线程上下文无泄漏。
     */
    @AfterEach
    void tearDown() {
        if (runner != null) {
            runner.close();
        }
        FlowNodeContextHolder.clear();
    }

    /**
     * 验证正常执行路径：完整暴露 {@link FlowNodeContext} 字段、稳定幂等键、防缓存串值渲染、
     * 懒解析宿主会话、按需加载静态引用上游输出、持久化回执、同步发送 {@code TASK_RESULT}，
     * 并在退出后彻底清理本机在途表与线程上下文。
     */
    @Test
    void shouldExecuteTaskWithNodeContextIdempotencyKeyScopedOutputsAndSyncResult() {
        String executionId = StringUtil.newId();
        String taskRunId = StringUtil.newId();
        registerExecution(executionId, State.Type.RUNNING, List.of(new Label("env", "prod")));

        // 预置两个上游输出：仅 step_a 被静态引用，step_unused 不应被查询
        taskOutputRepository.upsertReceipt(
            TaskOutputReceipt.from(
                TENANT_ID,
                executionId,
                "step_a",
                StringUtil.newId(),
                1,
                State.Type.SUCCESS,
                Map.of("amount", 88),
                null,
                clock.nowMillis() - 1_000L
            )
        );
        taskOutputRepository.upsertReceipt(
            TaskOutputReceipt.from(
                TENANT_ID,
                executionId,
                "step_unused",
                StringUtil.newId(),
                1,
                State.Type.SUCCESS,
                Map.of("ignored", "yes"),
                null,
                clock.nowMillis() - 1_000L
            )
        );

        AtomicReference<String> capturedIdempotencyKey = new AtomicReference<>();
        AtomicReference<String> capturedRendered = new AtomicReference<>();
        AtomicReference<String> capturedProxyTenant = new AtomicReference<>();
        AtomicReference<Optional<Object>> capturedSessionFirst = new AtomicReference<>();
        AtomicReference<Optional<Object>> capturedSessionSecond = new AtomicReference<>();
        AtomicReference<String> capturedItemValue = new AtomicReference<>();
        AtomicReference<String> capturedParentItemValue = new AtomicReference<>();

        Property<String> sharedTemplateProp = Property.ofExpression("hello-{{ inputs.user }}-{{ outputs.step_a.amount }}");
        ContextualFlowNodeContext proxyContext = new ContextualFlowNodeContext();

        InlineRunnableTask task = InlineRunnableTask.of("pay_step", runContext -> {
            FlowNodeContext nodeContext = FlowNodeContextHolder.requireCurrent();
            assertThat(nodeContext.tenantId()).isEqualTo(TENANT_ID);
            assertThat(nodeContext.actorId()).isEqualTo(ACTOR_ID);
            assertThat(nodeContext.executionId()).isEqualTo(executionId);
            assertThat(nodeContext.taskRunId()).isEqualTo(taskRunId);
            assertThat(nodeContext.attempt()).isEqualTo(1);
            assertThatThrownBy(() -> nodeContext.idempotencyKey("   "))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> nodeContext.taskRunIdempotencyKey("   "))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(nodeContext.taskRunIdempotencyKey("charge"))
                .isEqualTo(TENANT_ID + ":" + executionId + ":" + taskRunId + ":charge");
            assertThat(proxyContext.taskRunIdempotencyKey("charge"))
                .isEqualTo(TENANT_ID + ":" + executionId + ":" + taskRunId + ":charge");

            capturedIdempotencyKey.set(nodeContext.idempotencyKey("charge"));
            capturedRendered.set(nodeContext.render(sharedTemplateProp, String.class));
            capturedProxyTenant.set(proxyContext.tenantId());
            capturedSessionFirst.set(nodeContext.hostSession());
            capturedSessionSecond.set(nodeContext.hostSession());
            capturedItemValue.set(runContext.render("{{ item.value }}"));
            capturedParentItemValue.set(runContext.render("{{ item.parent.value }}"));
            return MapOutput.of(Map.of("paid", true, "summary", capturedRendered.get()));
        });

        LoopRunMeta parentLoop = LoopRunMeta.from(
            StringUtil.newId(),
            "outer_loop",
            StringUtil.newId(),
            0,
            null,
            "outer-val",
            List.of()
        );
        LoopRunMeta innerLoop = parentLoop.pushChild(executionId, "inner_loop", StringUtil.newId(), 1, "k1", "inner-val");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(FlowTaskRunner.PAYLOAD_KEY_TASK, task);
        payload.put("expressionHint", "{{ outputs.step_a.amount }}");

        FlowTaskDispatchEvent event = FlowTaskDispatchEvent.from(
            StringUtil.newId(),
            TENANT_ID,
            executionId,
            FLOW_ID,
            1,
            "pay_step",
            taskRunId,
            1,
            ACTOR_ID,
            3_000L,
            Map.of("user", "alice"),
            Map.of("region", "cn"),
            innerLoop,
            payload,
            clock.nowMillis()
        );

        TaskExecutionOutcome outcome = runner.execute(event);

        assertThat(outcome.outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(outcome.replayedFromReceipt()).isFalse();
        assertThat(outcome.dropped()).isFalse();
        assertThat(outcome.outputs()).containsEntry("paid", true).containsEntry("summary", "hello-alice-88");

        assertThat(capturedIdempotencyKey.get())
            .isEqualTo(TENANT_ID + ":" + executionId + ":" + taskRunId + ":1:charge");
        assertThat(capturedRendered.get()).isEqualTo("hello-alice-88");
        assertThat(capturedProxyTenant.get()).isEqualTo(TENANT_ID);
        assertThat(capturedSessionFirst.get()).isPresent();
        assertThat(capturedSessionSecond.get()).isEqualTo(capturedSessionFirst.get());
        assertThat(sessionResolveCalls.get()).isEqualTo(1);
        assertThat(capturedItemValue.get()).isEqualTo("inner-val");
        assertThat(capturedParentItemValue.get()).isEqualTo("outer-val");

        // 断言仅按静态引用查询 step_a，绝不加载 step_unused
        assertThat(taskOutputRepository.lastQueriedTaskIds()).containsExactly("step_a");

        // 断言回执已落盘且同步发送 TASK_RESULT
        Optional<TaskOutputReceipt> savedReceipt = taskOutputRepository.findReceipt(TENANT_ID, taskRunId, 1);
        assertThat(savedReceipt).isPresent();
        assertThat(savedReceipt.get().outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(savedReceipt.get().values()).containsEntry("summary", "hello-alice-88");

        assertThat(transport.advanceEvents()).hasSize(1);
        FlowAdvanceEvent resultEvent = transport.advanceEvents().get(0);
        assertThat(resultEvent.type()).isEqualTo(FlowAdvanceEvent.Type.TASK_RESULT);
        assertThat(resultEvent.tenantId()).isEqualTo(TENANT_ID);
        assertThat(resultEvent.executionId()).isEqualTo(executionId);
        assertThat(resultEvent.taskRunId()).isEqualTo(taskRunId);
        assertThat(resultEvent.attempt()).isEqualTo(1);
        assertThat(resultEvent.outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(resultEvent.outputs()).containsEntry("paid", true);

        // 断言在途表与线程上下文严格清理
        assertThat(runner.inFlightCount()).isZero();
        assertThat(FlowNodeContextHolder.current()).isEmpty();
    }

    /**
     * 验证 {@link DefaultFlowNodeContext#render} 在同一 {@link Property} 实例跨不同上下文反复求值时绝不产生缓存串值。
     *
     * @throws Exception 当表达式求值异常时抛出
     */
    @Test
    void shouldPreventPropertyCacheBleedAcrossContexts() throws Exception {
        // 通过 JSON 反序列化得到 skipCache=false 的 Property 实例，模拟插件定义中的典型属性对象
        Property<String> prop = org.flow.core.serializers.JacksonMapper.ofJson()
            .readValue("\"user={{ inputs.name }}\"", new com.fasterxml.jackson.core.type.TypeReference<Property<String>>() {
            });

        RunContext ctxA = runContextFactory.of((Task) null, Map.of("inputs", Map.of("name", "alice")));
        RunContext ctxB = runContextFactory.of((Task) null, Map.of("inputs", Map.of("name", "bob")));

        // 故意先直接通过原生 Property.as 在 ctxA 上污染 prop 内部缓存
        assertThat(Property.as(prop, ctxA, String.class)).isEqualTo("user=alice");

        DefaultFlowNodeContext nodeCtxB = DefaultFlowNodeContext.create(
            TENANT_ID,
            ACTOR_ID,
            StringUtil.newId(),
            StringUtil.newId(),
            1,
            ctxB,
            Map.of(),
            null
        );

        // DefaultFlowNodeContext.render 必须彻底绕过旧缓存，正确渲染出 bob
        assertThat(nodeCtxB.render(prop, String.class)).isEqualTo("user=bob");
        assertThat(nodeCtxB.render(prop)).isEqualTo("user=bob");
        assertThat(nodeCtxB.render((Property<String>) null)).isNull();
        assertThat(nodeCtxB.render((Property<String>) null, String.class)).isNull();
    }

    /**
     * 验证任务反序列化与 Micronaut {@link ApplicationContext} 的 {@code @Inject} 依赖注入能力。
     */
    @Test
    void shouldDeserializeTaskPayloadAndInjectMicronautDependencies() {
        GreetingService greetingService = new GreetingService("Hi");
        Map<String, Object> properties = Map.of("pulsar.consumer.enabled", false);
        try (ApplicationContext appContext = ApplicationContext.builder(properties).deduceEnvironment(false).start()) {
            appContext.registerSingleton(GreetingService.class, greetingService);

            FlowTaskRunner diRunner = new FlowTaskRunner(
                taskOutputRepository,
                executionCasRepository,
                transport,
                runContextFactory,
                clock,
                sessionResolver,
                appContext,
                null,
                FlowTaskRunnerProperties.of(5_000L, FlowTaskRunnerProperties.DEFAULT_MAX_OUTPUT_BYTES, 2),
                null
            );
            try {
                String executionId = StringUtil.newId();
                String taskRunId = StringUtil.newId();
                registerExecution(executionId, State.Type.RUNNING, List.of());

                Map<String, Object> serializedTask = new LinkedHashMap<>();
                serializedTask.put("id", "greet_task");
                serializedTask.put("type", InjectableEchoTask.class.getName());
                serializedTask.put("message", "{{ inputs.target }}");

                FlowTaskDispatchEvent event = FlowTaskDispatchEvent.from(
                    StringUtil.newId(),
                    TENANT_ID,
                    executionId,
                    FLOW_ID,
                    1,
                    "greet_task",
                    taskRunId,
                    1,
                    ACTOR_ID,
                    2_000L,
                    Map.of("target", "world"),
                    Map.of(),
                    null,
                    Map.of(FlowTaskRunner.PAYLOAD_KEY_TASK, serializedTask),
                    clock.nowMillis()
                );

                TaskExecutionOutcome outcome = diRunner.execute(event);
                assertThat(outcome.outcomeState()).isEqualTo(State.Type.SUCCESS);
                assertThat(outcome.outputs())
                    .containsEntry("greeting", "Hi, world")
                    .containsEntry("idempotencyKey", TENANT_ID + ":" + executionId + ":" + taskRunId + ":1:greet");
            } finally {
                diRunner.close();
            }
        }
    }

    /**
     * 验证 C8 故障恢复与重试隔离：
     * 同 {@code (taskRunId, attempt=1)} 重投命中已落盘回执时跳过业务执行但仍补发 {@code TASK_RESULT}；
     * 而 {@code attempt=2} 重试不会被 {@code attempt=1} 的回执误短路，会真实再次执行业务。
     */
    @Test
    void shouldReplayReceiptForSameAttemptWithoutShortCircuitingNextAttempt() {
        String executionId = StringUtil.newId();
        String taskRunId = StringUtil.newId();
        registerExecution(executionId, State.Type.RUNNING, List.of());

        AtomicInteger invocationCount = new AtomicInteger(0);
        InlineRunnableTask task = InlineRunnableTask.of("idempotent_step", runContext -> {
            int seq = invocationCount.incrementAndGet();
            FlowNodeContext ctx = FlowNodeContextHolder.requireCurrent();
            return MapOutput.of(Map.of("seq", seq, "attempt", ctx.attempt()));
        });

        FlowTaskDispatchEvent attempt1Event = buildDispatchEvent(executionId, "idempotent_step", taskRunId, 1, 3_000L, task);
        TaskExecutionOutcome firstOutcome = runner.execute(attempt1Event);
        assertThat(firstOutcome.outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(firstOutcome.replayedFromReceipt()).isFalse();
        assertThat(invocationCount.get()).isEqualTo(1);
        assertThat(transport.advanceEvents()).hasSize(1);

        // 模拟 C8 崩溃重投：同一 (taskRunId, attempt=1) 再次到达
        clock.advanceMillis(500L);
        FlowTaskDispatchEvent redeliveredAttempt1 = buildDispatchEvent(executionId, "idempotent_step", taskRunId, 1, 3_000L, task);
        TaskExecutionOutcome replayedOutcome = runner.execute(redeliveredAttempt1);
        assertThat(replayedOutcome.replayedFromReceipt()).isTrue();
        assertThat(replayedOutcome.outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(replayedOutcome.outputs()).containsEntry("seq", 1).containsEntry("attempt", 1);
        // 业务代码绝不能重跑
        assertThat(invocationCount.get()).isEqualTo(1);
        // 但仍同步补发了 TASK_RESULT
        assertThat(transport.advanceEvents()).hasSize(2);
        assertThat(transport.advanceEvents().get(1).attempt()).isEqualTo(1);
        assertThat(transport.advanceEvents().get(1).outputs()).containsEntry("seq", 1);

        // 发起 attempt=2 重试：绝对不能被 attempt=1 的回执误短路
        clock.advanceMillis(500L);
        FlowTaskDispatchEvent attempt2Event = buildDispatchEvent(executionId, "idempotent_step", taskRunId, 2, 3_000L, task);
        TaskExecutionOutcome attempt2Outcome = runner.execute(attempt2Event);
        assertThat(attempt2Outcome.replayedFromReceipt()).isFalse();
        assertThat(attempt2Outcome.outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(attempt2Outcome.outputs()).containsEntry("seq", 2).containsEntry("attempt", 2);
        assertThat(invocationCount.get()).isEqualTo(2);
        assertThat(transport.advanceEvents()).hasSize(3);
        assertThat(transport.advanceEvents().get(2).attempt()).isEqualTo(2);
        assertThat(taskOutputRepository.findReceipt(TENANT_ID, taskRunId, 2)).isPresent();
    }

    /**
     * 验证单任务超时中断（ERR-03）：慢任务超过 {@code timeoutMillis} 后被立即中断并触发 {@code kill()} 钩子，
     * 落盘并上报 {@code FAILED}（含 {@code TASK_TIMEOUT} 与 {@code timedOut=true}）。
     *
     * @throws Exception 当等待中断信号被中断时抛出
     */
    @Test
    void shouldInterruptSlowTaskOnTimeoutAndReportFailed() throws Exception {
        String executionId = StringUtil.newId();
        String taskRunId = StringUtil.newId();
        registerExecution(executionId, State.Type.RUNNING, List.of());

        CountDownLatch interruptedLatch = new CountDownLatch(1);
        AtomicBoolean killHookCalled = new AtomicBoolean(false);
        InlineRunnableTask slowTask = InlineRunnableTask.of(
            "slow_step",
            runContext -> {
                try {
                    Thread.sleep(10_000L);
                    return MapOutput.of(Map.of("unexpected", true));
                } catch (InterruptedException e) {
                    interruptedLatch.countDown();
                    Thread.currentThread().interrupt();
                    throw e;
                }
            },
            () -> killHookCalled.set(true)
        );

        FlowTaskDispatchEvent event = buildDispatchEvent(executionId, "slow_step", taskRunId, 1, 120L, slowTask);
        TaskExecutionOutcome outcome = runner.execute(event);

        assertThat(outcome.outcomeState()).isEqualTo(State.Type.FAILED);
        assertThat(outcome.timedOut()).isTrue();
        assertThat(outcome.retryable()).isTrue();
        assertThat(outcome.errorCode()).isEqualTo(FlowTaskRunner.ERROR_CODE_TIMEOUT);
        assertThat(outcome.errorMessage()).contains("timed out");
        assertThat(killHookCalled.get()).isTrue();
        assertThat(interruptedLatch.await(2L, TimeUnit.SECONDS)).isTrue();
        assertThat(runner.inFlightCount()).isZero();

        assertThat(transport.advanceEvents()).hasSize(1);
        FlowAdvanceEvent resultEvent = transport.advanceEvents().get(0);
        assertThat(resultEvent.outcomeState()).isEqualTo(State.Type.FAILED);
        assertThat(resultEvent.triggerMeta())
            .containsEntry(FlowTaskRunner.RESULT_META_TIMED_OUT, true)
            .containsEntry(FlowTaskRunner.RESULT_META_RETRYABLE, true)
            .containsEntry(FlowTaskRunner.RESULT_META_ERROR_CODE, FlowTaskRunner.ERROR_CODE_TIMEOUT);
    }

    /**
     * 验证 {@link FlowNodeException#permanent}、{@link FlowNodeException#retryable} 与普通异常的错误语义准确透传。
     */
    @Test
    void shouldPropagateFlowNodeExceptionPermanentVsRetryableAndDefaultException() {
        String executionId = StringUtil.newId();
        registerExecution(executionId, State.Type.RUNNING, List.of());

        // 1. 业务永久错（retryable=false）
        String permanentRunId = StringUtil.newId();
        InlineRunnableTask permanentTask = InlineRunnableTask.of("perm_step", runContext -> {
            throw FlowNodeException.permanent("BIZ_INVALID", "invalid order payload");
        });
        TaskExecutionOutcome permanentOutcome = runner.execute(
            buildDispatchEvent(executionId, "perm_step", permanentRunId, 1, 2_000L, permanentTask)
        );
        assertThat(permanentOutcome.outcomeState()).isEqualTo(State.Type.FAILED);
        assertThat(permanentOutcome.retryable()).isFalse();
        assertThat(permanentOutcome.errorCode()).isEqualTo("BIZ_INVALID");
        assertThat(permanentOutcome.errorMessage()).isEqualTo("invalid order payload");
        assertThat(transport.advanceEvents().get(0).triggerMeta())
            .containsEntry(FlowTaskRunner.RESULT_META_RETRYABLE, false)
            .containsEntry(FlowTaskRunner.RESULT_META_ERROR_CODE, "BIZ_INVALID");

        // 2. 瞬时可重试错（retryable=true）
        String retryableRunId = StringUtil.newId();
        InlineRunnableTask retryableTask = InlineRunnableTask.of("retry_step", runContext -> {
            throw FlowNodeException.retryable("UPSTREAM_503", "gateway temporarily unavailable");
        });
        TaskExecutionOutcome retryableOutcome = runner.execute(
            buildDispatchEvent(executionId, "retry_step", retryableRunId, 1, 2_000L, retryableTask)
        );
        assertThat(retryableOutcome.outcomeState()).isEqualTo(State.Type.FAILED);
        assertThat(retryableOutcome.retryable()).isTrue();
        assertThat(retryableOutcome.errorCode()).isEqualTo("UPSTREAM_503");
        assertThat(retryableOutcome.errorMessage()).isEqualTo("gateway temporarily unavailable");
        assertThat(transport.advanceEvents().get(1).triggerMeta())
            .containsEntry(FlowTaskRunner.RESULT_META_RETRYABLE, true)
            .containsEntry(FlowTaskRunner.RESULT_META_ERROR_CODE, "UPSTREAM_503");

        // 3. 普通 RuntimeException 默认视为可重试失败
        String plainRunId = StringUtil.newId();
        InlineRunnableTask plainFailureTask = InlineRunnableTask.of("plain_step", runContext -> {
            throw new IllegalStateException("unexpected io glitch");
        });
        TaskExecutionOutcome plainOutcome = runner.execute(
            buildDispatchEvent(executionId, "plain_step", plainRunId, 1, 2_000L, plainFailureTask)
        );
        assertThat(plainOutcome.outcomeState()).isEqualTo(State.Type.FAILED);
        assertThat(plainOutcome.retryable()).isTrue();
        assertThat(plainOutcome.errorCode()).isNull();
        assertThat(plainOutcome.errorMessage()).isEqualTo("unexpected io glitch");
        assertThat(transport.advanceEvents().get(2).triggerMeta())
            .containsEntry(FlowTaskRunner.RESULT_META_RETRYABLE, true);
    }

    /**
     * 验证输出大小超过 256KB 上限护栏时被拦截为 {@code FAILED}，不持久化超大载荷。
     */
    @Test
    void shouldRejectTaskOutputExceeding256KbLimit() {
        String executionId = StringUtil.newId();
        String taskRunId = StringUtil.newId();
        registerExecution(executionId, State.Type.RUNNING, List.of());

        String oversizedPayload = "x".repeat(FlowTaskRunnerProperties.DEFAULT_MAX_OUTPUT_BYTES + 1024);
        assertThat(oversizedPayload.getBytes(StandardCharsets.UTF_8).length)
            .isGreaterThan(FlowTaskRunnerProperties.DEFAULT_MAX_OUTPUT_BYTES);

        InlineRunnableTask largeOutputTask = InlineRunnableTask.of(
            "large_step",
            runContext -> MapOutput.of(Map.of("blob", oversizedPayload))
        );

        TaskExecutionOutcome outcome = runner.execute(
            buildDispatchEvent(executionId, "large_step", taskRunId, 1, 3_000L, largeOutputTask)
        );

        assertThat(outcome.outcomeState()).isEqualTo(State.Type.FAILED);
        assertThat(outcome.retryable()).isFalse();
        assertThat(outcome.errorCode()).isEqualTo(FlowTaskRunner.ERROR_CODE_OUTPUT_TOO_LARGE);
        assertThat(outcome.outputs()).isEmpty();

        Optional<TaskOutputReceipt> receipt = taskOutputRepository.findReceipt(TENANT_ID, taskRunId, 1);
        assertThat(receipt).isPresent();
        assertThat(receipt.get().outcomeState()).isEqualTo(State.Type.FAILED);
        assertThat(receipt.get().values()).doesNotContainKey("blob");
        assertThat(transport.advanceEvents()).hasSize(1);
        assertThat(transport.advanceEvents().get(0).outcomeState()).isEqualTo(State.Type.FAILED);
        assertThat(transport.advanceEvents().get(0).outputs()).isEmpty();
    }

    /**
     * 验证 #33 P0-4 与 #33 P1-17：外部 {@link RunnableTask} 可直接读取 {@link EngineStateStore#inlineOutputs()}
     * 中的 {@code Pause.onResume}/{@code Pause.resumed.by}/{@code Return}/{@code Subflow} 产出，
     * 同一 {@code taskId} 以最新 {@code task_outputs} 为准，且 {@code execution.startDate} 为 {@link Instant} 类型。
     */
    @Test
    void shouldMergeInlineOutputsWithTaskOutputsAndExposeInstantStartDate() {
        String executionId = StringUtil.newId();
        String taskRunId = StringUtil.newId();
        EngineStateStore stateStore = new EngineStateStore();
        stateStore.putInlineOutput(
            "approval_pause",
            Map.of(
                "onResume", Map.of("approved", true, "comment", "LGTM"),
                "resumed", Map.of("by", "reviewer-007")
            )
        );
        stateStore.putInlineOutput("ret_step", Map.of("value", "inline-return"));
        stateStore.putInlineOutput("shared_step", Map.of("source", "inline-old"));

        Execution baseExecution = Execution.builder()
            .tenantId(TENANT_ID)
            .id(executionId)
            .flowId(FLOW_ID)
            .flowRevision(1)
            .state(new State(State.Type.RUNNING))
            .variables(Map.of("bizVar", "ok"))
            .build();
        Execution enriched = stateStore.writeInto(baseExecution);
        long startMillis = clock.nowMillis();
        executionCasRepository.put(
            ExecutionEnvelope.from(
                enriched,
                ExecutionKind.NORMAL,
                null,
                executionId,
                null,
                null,
                null,
                false,
                null,
                startMillis,
                null,
                startMillis,
                Snapshot.from("101"),
                Map.of(),
                List.of()
            )
        );

        // shared_step 在 task_outputs 中有更新产出，必须覆盖同名内联产出
        taskOutputRepository.upsertReceipt(
            TaskOutputReceipt.from(
                TENANT_ID,
                executionId,
                "shared_step",
                StringUtil.newId(),
                1,
                State.Type.SUCCESS,
                Map.of("source", "persisted-latest"),
                null,
                startMillis
            )
        );

        AtomicReference<Object> capturedStartDate = new AtomicReference<>();
        AtomicReference<Map<String, Object>> capturedVars = new AtomicReference<>();
        InlineRunnableTask task = InlineRunnableTask.of("downstream_step", runContext -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> execVar = (Map<String, Object>) runContext.getVariables().get("execution");
            capturedStartDate.set(execVar.get("startDate"));
            @SuppressWarnings("unchecked")
            Map<String, Object> varsMap = (Map<String, Object>) runContext.getVariables().get("vars");
            capturedVars.set(varsMap);
            String rendered = runContext.render(
                "{{ outputs.approval_pause.resumed.by }}|{{ outputs.approval_pause.onResume.comment }}|"
                    + "{{ outputs.ret_step.value }}|{{ outputs.shared_step.source }}"
            );
            return MapOutput.of(Map.of("merged", rendered));
        });

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(FlowTaskRunner.PAYLOAD_KEY_TASK, task);
        payload.put(FlowTaskRunner.PAYLOAD_KEY_REFERENCED_TASK_IDS, List.of("shared_step"));

        FlowTaskDispatchEvent event = FlowTaskDispatchEvent.from(
            StringUtil.newId(),
            TENANT_ID,
            executionId,
            FLOW_ID,
            1,
            "downstream_step",
            taskRunId,
            1,
            ACTOR_ID,
            3_000L,
            Map.of(),
            enriched.getVariables(),
            null,
            payload,
            startMillis
        );

        TaskExecutionOutcome outcome = runner.execute(event);
        assertThat(outcome.outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(outcome.outputs()).containsEntry("merged", "reviewer-007|LGTM|inline-return|persisted-latest");
        assertThat(capturedStartDate.get()).isEqualTo(Instant.ofEpochMilli(startMillis));
        assertThat(capturedVars.get()).containsEntry("bizVar", "ok")
            .doesNotContainKey(EngineStateStore.INTERNAL_STATE_KEY);
    }

    /**
     * 验证 #33 P0-3 与 #33 P1-11：
     * {@code afterExecution} 尾步携带 {@code forceExecution=true} 时在终态执行上仍正常运行；
     * 而目标 {@link TaskRun} 自身已处于终态（如被显式中断为 {@code CANCELLED}）时直接丢弃不复活。
     */
    @Test
    void shouldAllowAfterExecutionForceRunAndDropAlreadyTerminatedTaskRun() {
        String executionId = StringUtil.newId();
        String afterRunId = StringUtil.newId();
        String cancelledBrotherRunId = StringUtil.newId();

        TaskRun activeAfterRun = TaskRun.builder()
            .tenantId(TENANT_ID)
            .id(afterRunId)
            .executionId(executionId)
            .flowId(FLOW_ID)
            .taskId("after_notify")
            .state(new State(State.Type.RUNNING))
            .forceExecution(true)
            .build();
        TaskRun cancelledBrotherRun = TaskRun.builder()
            .tenantId(TENANT_ID)
            .id(cancelledBrotherRunId)
            .executionId(executionId)
            .flowId(FLOW_ID)
            .taskId("brother_step")
            .state(new State(State.Type.CANCELLED))
            .build();

        Execution execution = Execution.builder()
            .tenantId(TENANT_ID)
            .id(executionId)
            .flowId(FLOW_ID)
            .flowRevision(1)
            .state(new State(State.Type.SUCCESS))
            .taskRunList(List.of(activeAfterRun, cancelledBrotherRun))
            .build();
        long now = clock.nowMillis();
        executionCasRepository.put(
            ExecutionEnvelope.from(
                execution,
                ExecutionKind.NORMAL,
                null,
                executionId,
                null,
                null,
                null,
                false,
                null,
                now,
                now,
                now,
                Snapshot.from("102"),
                Map.of(),
                List.of()
            )
        );

        // 1. afterExecution (forceExecution=true) 且自身 TaskRun 处于 RUNNING -> 允许正常执行
        AtomicInteger afterCount = new AtomicInteger(0);
        InlineRunnableTask afterTask = InlineRunnableTask.of("after_notify", runContext -> {
            afterCount.incrementAndGet();
            return MapOutput.of(Map.of("notified", true));
        });
        Map<String, Object> afterPayload = new LinkedHashMap<>();
        afterPayload.put(FlowTaskRunner.PAYLOAD_KEY_TASK, afterTask);
        afterPayload.put(FlowTaskRunner.PAYLOAD_KEY_FORCE_EXECUTION, true);
        FlowTaskDispatchEvent afterEvent = FlowTaskDispatchEvent.from(
            StringUtil.newId(),
            TENANT_ID,
            executionId,
            FLOW_ID,
            1,
            "after_notify",
            afterRunId,
            1,
            ACTOR_ID,
            2_000L,
            Map.of(),
            Map.of(),
            null,
            afterPayload,
            now
        );

        TaskExecutionOutcome afterOutcome = runner.execute(afterEvent);
        assertThat(afterOutcome.outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(afterOutcome.dropped()).isFalse();
        assertThat(afterCount.get()).isEqualTo(1);
        assertThat(transport.advanceEvents()).hasSize(1);

        // 2. 目标 TaskRun 已被显式中断为 CANCELLED（即使 forceExecution=true 或实例仍在运行）-> 必须直接丢弃
        AtomicInteger brotherCount = new AtomicInteger(0);
        InlineRunnableTask brotherTask = InlineRunnableTask.of("brother_step", runContext -> {
            brotherCount.incrementAndGet();
            return MapOutput.of(Map.of("revived", true));
        });
        Map<String, Object> brotherPayload = new LinkedHashMap<>();
        brotherPayload.put(FlowTaskRunner.PAYLOAD_KEY_TASK, brotherTask);
        brotherPayload.put(FlowTaskRunner.PAYLOAD_KEY_FORCE_EXECUTION, true);
        FlowTaskDispatchEvent brotherEvent = FlowTaskDispatchEvent.from(
            StringUtil.newId(),
            TENANT_ID,
            executionId,
            FLOW_ID,
            1,
            "brother_step",
            cancelledBrotherRunId,
            2,
            ACTOR_ID,
            2_000L,
            Map.of(),
            Map.of(),
            null,
            brotherPayload,
            now
        );

        TaskExecutionOutcome droppedOutcome = runner.execute(brotherEvent);
        assertThat(droppedOutcome.dropped()).isTrue();
        assertThat(droppedOutcome.outcomeState()).isEqualTo(State.Type.CANCELLED);
        assertThat(brotherCount.get()).isZero();
        assertThat(transport.advanceEvents()).hasSize(1);
    }

    /**
     * 验证 #33 P1-17：C8 回执重放完整保留 {@link FlowNodeException#permanent} 的 {@code retryable=false}
     * 与 {@code errorCode} 语义，且内部元数据键绝不泄漏至 {@code TASK_RESULT.outputs()}。
     */
    @Test
    void shouldPreserveFailureRetryMetadataAcrossC8ReceiptReplayWithoutLeakingToOutputs() {
        String executionId = StringUtil.newId();
        String taskRunId = StringUtil.newId();
        registerExecution(executionId, State.Type.RUNNING, List.of());

        AtomicInteger runs = new AtomicInteger(0);
        InlineRunnableTask permanentFailTask = InlineRunnableTask.of("perm_c8_step", runContext -> {
            runs.incrementAndGet();
            throw FlowNodeException.permanent("BIZ_PERM_422", "permanent validation failure");
        });

        FlowTaskDispatchEvent firstAttempt = buildDispatchEvent(executionId, "perm_c8_step", taskRunId, 1, 2_000L, permanentFailTask);
        TaskExecutionOutcome firstOutcome = runner.execute(firstAttempt);
        assertThat(firstOutcome.outcomeState()).isEqualTo(State.Type.FAILED);
        assertThat(firstOutcome.retryable()).isFalse();
        assertThat(firstOutcome.errorCode()).isEqualTo("BIZ_PERM_422");
        assertThat(runs.get()).isEqualTo(1);

        // 模拟 C8 重投同一 (taskRunId, attempt=1)
        clock.advanceMillis(200L);
        FlowTaskDispatchEvent redelivered = buildDispatchEvent(executionId, "perm_c8_step", taskRunId, 1, 2_000L, permanentFailTask);
        TaskExecutionOutcome replayedOutcome = runner.execute(redelivered);

        assertThat(runs.get()).isEqualTo(1);
        assertThat(replayedOutcome.replayedFromReceipt()).isTrue();
        assertThat(replayedOutcome.outcomeState()).isEqualTo(State.Type.FAILED);
        assertThat(replayedOutcome.retryable()).isFalse();
        assertThat(replayedOutcome.errorCode()).isEqualTo("BIZ_PERM_422");
        assertThat(replayedOutcome.errorMessage()).isEqualTo("permanent validation failure");
        assertThat(replayedOutcome.outputs()).isEmpty();

        assertThat(transport.advanceEvents()).hasSize(2);
        FlowAdvanceEvent replayedAdvance = transport.advanceEvents().get(1);
        assertThat(replayedAdvance.outcomeState()).isEqualTo(State.Type.FAILED);
        assertThat(replayedAdvance.outputs()).isEmpty();
        assertThat(replayedAdvance.triggerMeta())
            .containsEntry(FlowTaskRunner.RESULT_META_RETRYABLE, false)
            .containsEntry(FlowTaskRunner.RESULT_META_ERROR_CODE, "BIZ_PERM_422");
    }

    /**
     * 验证 #33 P1-20：{@link DefaultFlowNodeContext#render(Property)} 对 {@code Property<Map>} 与
     * {@code Property<List>} 完整保留复合结构并渲染嵌套表达式，且在跨上下文反复渲染时绝不产生缓存串值。
     *
     * @throws Exception 当表达式求值或反序列化失败时抛出
     */
    @Test
    void shouldPreserveMapAndListStructureWhenRenderingPropertiesWithoutCacheBleed() throws Exception {
        Property<Map<String, Object>> mapProp = org.flow.core.serializers.JacksonMapper.ofJson()
            .readValue(
                "{\"user\":\"{{ inputs.name }}\",\"nested\":{\"env\":\"{{ inputs.env }}\"}}",
                new com.fasterxml.jackson.core.type.TypeReference<Property<Map<String, Object>>>() {
                }
            );
        Property<List<Object>> listProp = org.flow.core.serializers.JacksonMapper.ofJson()
            .readValue(
                "[\"hello-{{ inputs.name }}\",\"static\"]",
                new com.fasterxml.jackson.core.type.TypeReference<Property<List<Object>>>() {
                }
            );

        RunContext ctxA = runContextFactory.of((Task) null, Map.of("inputs", Map.of("name", "alice", "env", "staging")));
        RunContext ctxB = runContextFactory.of((Task) null, Map.of("inputs", Map.of("name", "bob", "env", "prod")));

        DefaultFlowNodeContext nodeCtxA = DefaultFlowNodeContext.create(
            TENANT_ID, ACTOR_ID, StringUtil.newId(), StringUtil.newId(), 1, ctxA, Map.of(), null
        );
        DefaultFlowNodeContext nodeCtxB = DefaultFlowNodeContext.create(
            TENANT_ID, ACTOR_ID, StringUtil.newId(), StringUtil.newId(), 1, ctxB, Map.of(), null
        );

        Map<String, Object> renderedMapA = nodeCtxA.render(mapProp);
        Map<String, Object> renderedMapB = nodeCtxB.render(mapProp);
        assertThat(renderedMapA).containsEntry("user", "alice");
        assertThat(renderedMapA.get("nested")).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) renderedMapA.get("nested")).get("env")).isEqualTo("staging");
        assertThat(renderedMapB).containsEntry("user", "bob");
        assertThat(((Map<?, ?>) renderedMapB.get("nested")).get("env")).isEqualTo("prod");

        List<Object> renderedListA = nodeCtxA.render(listProp);
        List<Object> renderedListB = nodeCtxB.render(listProp);
        assertThat(renderedListA).containsExactly("hello-alice", "static");
        assertThat(renderedListB).containsExactly("hello-bob", "static");
    }

    /**
     * 验证 #33 P2-2：显式传入空的 {@code referencedTaskIds} 时优先消费，不额外查询 {@link TaskOutputRepository}。
     */
    @Test
    void shouldHonorExplicitReferencedTaskIdsWithoutUnnecessaryQueries() {
        String executionId = StringUtil.newId();
        String taskRunId = StringUtil.newId();
        registerExecution(executionId, State.Type.RUNNING, List.of());

        InlineRunnableTask task = InlineRunnableTask.of("no_ref_step", runContext -> MapOutput.of(Map.of("ok", true)));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(FlowTaskRunner.PAYLOAD_KEY_TASK, task);
        payload.put(FlowTaskRunner.PAYLOAD_KEY_REFERENCED_TASK_IDS, List.of());
        payload.put("unrelatedText", "{{ outputs.should_not_query.value }}");

        FlowTaskDispatchEvent event = FlowTaskDispatchEvent.from(
            StringUtil.newId(),
            TENANT_ID,
            executionId,
            FLOW_ID,
            1,
            "no_ref_step",
            taskRunId,
            1,
            ACTOR_ID,
            2_000L,
            Map.of(),
            Map.of(),
            null,
            payload,
            clock.nowMillis()
        );

        TaskExecutionOutcome outcome = runner.execute(event);
        assertThat(outcome.outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(taskOutputRepository.lastQueriedTaskIds()).isEmpty();
    }

    /**
     * 验证 #75 局部兄弟定向 {@code KILL} 先于 {@link FlowTaskRunner#execute} 到达的乱序防漏杀：
     * {@code interruptLocal} 收到非空 {@code taskRunIds} 时写入 {@code killedTaskRunCache}（不污染整实例缓存），
     * 随后到达的目标任务跳过业务执行、落盘 {@code KILLED} 回执并同步回报 {@code TASK_RESULT(KILLED)}，
     * 而同实例的其他无关兄弟任务仍正常执行成功。
     */
    @Test
    void shouldPreventMissedScopedTaskRunKillArrivingBeforeExecute() {
        String executionId = StringUtil.newId();
        String killedBrotherRunId = StringUtil.newId();
        String survivingBrotherRunId = StringUtil.newId();
        registerExecution(executionId, State.Type.RUNNING, List.of());

        // 局部定向 KILL 广播先于 flow_task 派发到达本机（此时在途表为空）
        int interruptedNow = runner.interruptLocal(TENANT_ID, executionId, Set.of(killedBrotherRunId));
        assertThat(interruptedNow).isZero();
        assertThat(runner.isTaskRunKilled(TENANT_ID, executionId, killedBrotherRunId)).isTrue();
        assertThat(runner.isExecutionKilled(TENANT_ID, executionId)).isFalse();

        AtomicInteger killedBrotherRuns = new AtomicInteger(0);
        InlineRunnableTask killedBrotherTask = InlineRunnableTask.of("brother_killed", runContext -> {
            killedBrotherRuns.incrementAndGet();
            return MapOutput.of(Map.of("shouldNotRun", true));
        });

        TaskExecutionOutcome killedOutcome = runner.execute(
            buildDispatchEvent(executionId, "brother_killed", killedBrotherRunId, 1, 2_000L, killedBrotherTask)
        );
        assertThat(killedOutcome.outcomeState()).isEqualTo(State.Type.KILLED);
        assertThat(killedOutcome.dropped()).isFalse();
        assertThat(killedBrotherRuns.get()).isZero();

        Optional<TaskOutputReceipt> receipt = taskOutputRepository.findReceipt(TENANT_ID, killedBrotherRunId, 1);
        assertThat(receipt).isPresent();
        assertThat(receipt.get().outcomeState()).isEqualTo(State.Type.KILLED);

        assertThat(transport.advanceEvents()).hasSize(1);
        FlowAdvanceEvent killedAdvance = transport.advanceEvents().get(0);
        assertThat(killedAdvance.taskRunId()).isEqualTo(killedBrotherRunId);
        assertThat(killedAdvance.outcomeState()).isEqualTo(State.Type.KILLED);

        // 同执行实例中未被定向终止的兄弟任务不受局部缓存影响，正常执行成功
        AtomicInteger survivingRuns = new AtomicInteger(0);
        InlineRunnableTask survivingTask = InlineRunnableTask.of("brother_alive", runContext -> {
            survivingRuns.incrementAndGet();
            return MapOutput.of(Map.of("alive", true));
        });

        TaskExecutionOutcome aliveOutcome = runner.execute(
            buildDispatchEvent(executionId, "brother_alive", survivingBrotherRunId, 1, 2_000L, survivingTask)
        );
        assertThat(aliveOutcome.outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(aliveOutcome.outputs()).containsEntry("alive", true);
        assertThat(survivingRuns.get()).isEqualTo(1);
        assertThat(transport.advanceEvents()).hasSize(2);
    }

    /**
     * 验证 #75 跨节点 DB 预检防漏杀：即使本地缓存未命中，若数据库中目标 {@link TaskRun} 已处于
     * {@link State.Type#KILLING}，仍跳过业务执行、写入本地局部终止缓存、落盘 {@code KILLED} 回执并同步回报
     * {@code TASK_RESULT(KILLED)} 以驱动父容器中断屏障收敛。
     */
    @Test
    void shouldReportKilledWhenTargetTaskRunIsKillingInDatabasePrecheck() {
        String executionId = StringUtil.newId();
        String killingTaskRunId = StringUtil.newId();
        TaskRun killingRun = TaskRun.builder()
            .tenantId(TENANT_ID)
            .id(killingTaskRunId)
            .executionId(executionId)
            .flowId(FLOW_ID)
            .taskId("killing_brother")
            .state(new State(State.Type.KILLING))
            .build();
        Execution execution = Execution.builder()
            .tenantId(TENANT_ID)
            .id(executionId)
            .flowId(FLOW_ID)
            .flowRevision(1)
            .state(new State(State.Type.RUNNING))
            .taskRunList(List.of(killingRun))
            .build();
        long now = clock.nowMillis();
        executionCasRepository.put(
            ExecutionEnvelope.from(
                execution,
                ExecutionKind.NORMAL,
                null,
                executionId,
                null,
                null,
                null,
                false,
                null,
                now,
                null,
                now,
                Snapshot.from("103"),
                Map.of(),
                List.of()
            )
        );

        AtomicInteger runs = new AtomicInteger(0);
        InlineRunnableTask task = InlineRunnableTask.of("killing_brother", runContext -> {
            runs.incrementAndGet();
            return MapOutput.of(Map.of("shouldNotRun", true));
        });

        TaskExecutionOutcome outcome = runner.execute(
            buildDispatchEvent(executionId, "killing_brother", killingTaskRunId, 1, 2_000L, task)
        );
        assertThat(outcome.outcomeState()).isEqualTo(State.Type.KILLED);
        assertThat(outcome.dropped()).isFalse();
        assertThat(runs.get()).isZero();
        assertThat(runner.isTaskRunKilled(TENANT_ID, executionId, killingTaskRunId)).isTrue();
        assertThat(runner.isExecutionKilled(TENANT_ID, executionId)).isFalse();

        Optional<TaskOutputReceipt> receipt = taskOutputRepository.findReceipt(TENANT_ID, killingTaskRunId, 1);
        assertThat(receipt).isPresent();
        assertThat(receipt.get().outcomeState()).isEqualTo(State.Type.KILLED);
        assertThat(transport.advanceEvents()).hasSize(1);
        assertThat(transport.advanceEvents().get(0).outcomeState()).isEqualTo(State.Type.KILLED);
    }

    /**
     * 验证防漏杀双保险机制（执行前本地缓存命中、DB 预检命中 {@code KILLING}、已终态丢弃，
     * 以及业务执行中被并发 {@link FlowTaskRunner#interruptLocal} 精准中断并上报 {@code KILLED}）。
     *
     * @throws Exception 当并发等待或线程池操作异常时抛出
     */
    @Test
    void shouldPreventMissedKillBeforeAndDuringExecution() throws Exception {
        // 1. 执行前已写入 killedExecutionCache -> 直接跳过业务上报 KILLED
        String cachedExecId = StringUtil.newId();
        String cachedTaskRunId = StringUtil.newId();
        registerExecution(cachedExecId, State.Type.RUNNING, List.of());
        runner.markExecutionKilled(TENANT_ID, cachedExecId);

        AtomicInteger cachedRunCounter = new AtomicInteger(0);
        InlineRunnableTask skippedTask = InlineRunnableTask.of("cached_step", runContext -> {
            cachedRunCounter.incrementAndGet();
            return MapOutput.of(Map.of("ok", true));
        });
        TaskExecutionOutcome cachedOutcome = runner.execute(
            buildDispatchEvent(cachedExecId, "cached_step", cachedTaskRunId, 1, 2_000L, skippedTask)
        );
        assertThat(cachedOutcome.outcomeState()).isEqualTo(State.Type.KILLED);
        assertThat(cachedRunCounter.get()).isZero();
        assertThat(transport.advanceEvents()).hasSize(1);
        assertThat(transport.advanceEvents().get(0).outcomeState()).isEqualTo(State.Type.KILLED);

        // 2. DB 预检已处于 KILLING -> 写入本地缓存、不跑业务并上报 KILLED
        String killingExecId = StringUtil.newId();
        String killingTaskRunId = StringUtil.newId();
        registerExecution(killingExecId, State.Type.KILLING, List.of());
        TaskExecutionOutcome killingOutcome = runner.execute(
            buildDispatchEvent(killingExecId, "killing_step", killingTaskRunId, 1, 2_000L, skippedTask)
        );
        assertThat(killingOutcome.outcomeState()).isEqualTo(State.Type.KILLED);
        assertThat(cachedRunCounter.get()).isZero();
        assertThat(runner.isExecutionKilled(TENANT_ID, killingExecId)).isTrue();
        assertThat(transport.advanceEvents()).hasSize(2);
        assertThat(transport.advanceEvents().get(1).outcomeState()).isEqualTo(State.Type.KILLED);

        // 3. DB 预检已进入不可变终态 SUCCESS -> 直接丢弃，不跑业务也不发推进事件
        String doneExecId = StringUtil.newId();
        String doneTaskRunId = StringUtil.newId();
        registerExecution(doneExecId, State.Type.SUCCESS, List.of());
        TaskExecutionOutcome droppedOutcome = runner.execute(
            buildDispatchEvent(doneExecId, "done_step", doneTaskRunId, 1, 2_000L, skippedTask)
        );
        assertThat(droppedOutcome.dropped()).isTrue();
        assertThat(cachedRunCounter.get()).isZero();
        assertThat(transport.advanceEvents()).hasSize(2);

        // 4. 执行中被并发 interruptLocal 精准中断 -> 立刻打断业务线程并上报 KILLED
        String liveExecId = StringUtil.newId();
        String liveTaskRunId = StringUtil.newId();
        registerExecution(liveExecId, State.Type.RUNNING, List.of());

        CountDownLatch startedLatch = new CountDownLatch(1);
        CountDownLatch interruptedLatch = new CountDownLatch(1);
        AtomicBoolean killHookCalled = new AtomicBoolean(false);
        InlineRunnableTask blockingTask = InlineRunnableTask.of(
            "blocking_step",
            runContext -> {
                startedLatch.countDown();
                try {
                    Thread.sleep(10_000L);
                    return MapOutput.of(Map.of("finished", true));
                } catch (InterruptedException e) {
                    interruptedLatch.countDown();
                    Thread.currentThread().interrupt();
                    throw e;
                }
            },
            () -> killHookCalled.set(true)
        );

        ExecutorService callerPool = Executors.newSingleThreadExecutor();
        try {
            Future<TaskExecutionOutcome> execFuture = callerPool.submit(
                () -> runner.execute(buildDispatchEvent(liveExecId, "blocking_step", liveTaskRunId, 1, 5_000L, blockingTask))
            );
            assertThat(startedLatch.await(2L, TimeUnit.SECONDS)).isTrue();
            assertThat(runner.inFlightCount()).isEqualTo(1);

            int interrupted = runner.interruptLocal(TENANT_ID, liveExecId, Set.of(liveTaskRunId));
            assertThat(interrupted).isEqualTo(1);

            TaskExecutionOutcome killedOutcome = execFuture.get(3L, TimeUnit.SECONDS);
            assertThat(killedOutcome.outcomeState()).isEqualTo(State.Type.KILLED);
            assertThat(killHookCalled.get()).isTrue();
            assertThat(interruptedLatch.await(2L, TimeUnit.SECONDS)).isTrue();
            assertThat(runner.inFlightCount()).isZero();
            assertThat(transport.advanceEvents()).hasSize(3);
            assertThat(transport.advanceEvents().get(2).outcomeState()).isEqualTo(State.Type.KILLED);
        } finally {
            callerPool.shutdownNow();
        }
    }

    /**
     * 验证同一 {@code taskRunId} 跨 {@code attempt=1} 与 {@code attempt=2} 重试时，
     * {@link FlowNodeContext#taskRunIdempotencyKey(String)} 保持完全一致，而
     * {@link FlowNodeContext#idempotencyKey(String)} 随尝试序号变化。
     */
    @Test
    void taskRunIdempotencyKeyRemainsStableAcrossAttemptsWhileAttemptKeyDiffers() {
        String executionId = StringUtil.newId();
        String taskRunId = StringUtil.newId();
        registerExecution(executionId, State.Type.RUNNING, List.of());

        List<String> capturedTaskRunKeys = new ArrayList<>();
        List<String> capturedAttemptKeys = new ArrayList<>();
        ContextualFlowNodeContext proxyContext = new ContextualFlowNodeContext();

        InlineRunnableTask task = InlineRunnableTask.of("retryable_charge", runContext -> {
            FlowNodeContext nodeContext = FlowNodeContextHolder.requireCurrent();
            String taskRunKey = nodeContext.taskRunIdempotencyKey("charge");
            String attemptKey = nodeContext.idempotencyKey("charge");
            assertThat(proxyContext.taskRunIdempotencyKey("charge")).isEqualTo(taskRunKey);
            assertThat(proxyContext.idempotencyKey("charge")).isEqualTo(attemptKey);
            capturedTaskRunKeys.add(taskRunKey);
            capturedAttemptKeys.add(attemptKey);
            return MapOutput.of(Map.of("attempt", nodeContext.attempt()));
        });

        TaskExecutionOutcome firstOutcome = runner.execute(
            buildDispatchEvent(executionId, "retryable_charge", taskRunId, 1, 3_000L, task)
        );
        TaskExecutionOutcome secondOutcome = runner.execute(
            buildDispatchEvent(executionId, "retryable_charge", taskRunId, 2, 3_000L, task)
        );

        assertThat(firstOutcome.outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(secondOutcome.outcomeState()).isEqualTo(State.Type.SUCCESS);
        assertThat(capturedTaskRunKeys).hasSize(2);
        assertThat(capturedTaskRunKeys.get(0)).isEqualTo(capturedTaskRunKeys.get(1));
        assertThat(capturedTaskRunKeys.get(0))
            .isEqualTo(TENANT_ID + ":" + executionId + ":" + taskRunId + ":charge");
        assertThat(capturedAttemptKeys).containsExactly(
            TENANT_ID + ":" + executionId + ":" + taskRunId + ":1:charge",
            TENANT_ID + ":" + executionId + ":" + taskRunId + ":2:charge"
        );
    }

    /**
     * 在内存执行仓储中注册指定状态的测试 {@link ExecutionEnvelope}。
     *
     * @param executionId 执行实例编号
     * @param state 当前执行状态
     * @param labels 执行实例标签列表
     */
    private void registerExecution(String executionId, State.Type state, List<Label> labels) {
        Execution execution = Execution.builder()
            .tenantId(TENANT_ID)
            .id(executionId)
            .flowId(FLOW_ID)
            .flowRevision(1)
            .state(new State(state))
            .labels(labels)
            .build();
        long now = clock.nowMillis();
        ExecutionEnvelope envelope = ExecutionEnvelope.from(
            execution,
            ExecutionKind.NORMAL,
            null,
            executionId,
            null,
            null,
            null,
            false,
            null,
            now,
            state.isTerminated() ? now : null,
            now,
            Snapshot.from("100"),
            Map.of(),
            List.of()
        );
        executionCasRepository.put(envelope);
    }

    /**
     * 构造带内存任务实例的 {@link FlowTaskDispatchEvent}。
     *
     * @param executionId 执行实例编号
     * @param taskId 步骤定义标识
     * @param taskRunId 步骤运行记录标识
     * @param attempt 尝试序号
     * @param timeoutMillis 超时毫秒数
     * @param task 待执行任务实例
     * @return 构造好的派发事件
     */
    private FlowTaskDispatchEvent buildDispatchEvent(
        String executionId,
        String taskId,
        String taskRunId,
        int attempt,
        Long timeoutMillis,
        Task task
    ) {
        return FlowTaskDispatchEvent.from(
            StringUtil.newId(),
            TENANT_ID,
            executionId,
            FLOW_ID,
            1,
            taskId,
            taskRunId,
            attempt,
            ACTOR_ID,
            timeoutMillis,
            Map.of(),
            Map.of(),
            null,
            Map.of(FlowTaskRunner.PAYLOAD_KEY_TASK, task),
            clock.nowMillis()
        );
    }

    /**
     * 纯内存 {@link TaskOutputRepository} 替身，仅覆盖出站仓储边界方法，记录上游查询集合以便断言防 O(N²)。
     */
    static class InMemoryTaskOutputRepository extends TaskOutputRepository {
        private ConcurrentHashMap<String, TaskOutputReceipt> storage;
        private AtomicReference<Set<String>> lastQueriedIds;

        /**
         * 使用占位的模拟事务包装器构造纯内存回执仓储。
         */
        InMemoryTaskOutputRepository() {
            super(Mockito.mock(JooqDSLContextWrapper.class));
            this.storage = new ConcurrentHashMap<>();
            this.lastQueriedIds = new AtomicReference<>(Collections.emptySet());
        }

        /**
         * 从内存表精确查询单次尝试回执。
         *
         * @param tenantId 企业标识
         * @param taskRunId 步骤运行记录标识
         * @param attempt 尝试序号
         * @return 命中的回执或空
         */
        @Override
        public Optional<TaskOutputReceipt> findReceipt(String tenantId, String taskRunId, int attempt) {
            return Optional.ofNullable(storage.get(TaskOutputReceipt.buildKey(tenantId, taskRunId, attempt)));
        }

        /**
         * 幂等写入或覆盖内存中的单次尝试回执。
         *
         * @param receipt 待写入回执
         */
        @Override
        public void upsertReceipt(TaskOutputReceipt receipt) {
            storage.put(receipt.primaryKey(), receipt);
        }

        /**
         * 按步骤标识集合从内存表筛选每个步骤最新 {@code attempt} 的回执，并记录本次查询的集合。
         *
         * @param tenantId 企业标识
         * @param executionId 执行实例编号
         * @param taskIds 查询步骤标识集合
         * @return 按 {@code taskId} 索引的最新回执映射
         */
        @Override
        public Map<String, TaskOutputReceipt> findLatestByTaskIds(
            String tenantId,
            String executionId,
            Set<String> taskIds
        ) {
            lastQueriedIds.set(taskIds == null ? Collections.emptySet() : Set.copyOf(taskIds));
            if (taskIds == null || taskIds.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<String, TaskOutputReceipt> latest = new LinkedHashMap<>();
            for (TaskOutputReceipt receipt : storage.values()) {
                if (!tenantId.equals(receipt.tenantId())
                    || !executionId.equals(receipt.executionId())
                    || !taskIds.contains(receipt.taskId())) {
                    continue;
                }
                TaskOutputReceipt existing = latest.get(receipt.taskId());
                if (existing == null || receipt.attempt() > existing.attempt()) {
                    latest.put(receipt.taskId(), receipt);
                }
            }
            return Collections.unmodifiableMap(latest);
        }

        /**
         * 返回最近一次 {@link #findLatestByTaskIds} 调用传入的步骤标识集合。
         *
         * @return 最近一次查询的步骤标识不可变集合
         */
        Set<String> lastQueriedTaskIds() {
            return lastQueriedIds.get();
        }
    }

    /**
     * 纯内存 {@link ExecutionCasRepository} 替身，仅覆盖读取执行信封边界方法。
     */
    static class InMemoryExecutionCasRepository extends ExecutionCasRepository {
        private ConcurrentHashMap<String, ExecutionEnvelope> storage;

        /**
         * 使用占位的模拟事务包装器构造纯内存执行信封仓储。
         */
        InMemoryExecutionCasRepository() {
            super(Mockito.mock(JooqDSLContextWrapper.class));
            this.storage = new ConcurrentHashMap<>();
        }

        /**
         * 向内存表写入或覆盖执行信封。
         *
         * @param envelope 执行实例信封
         */
        void put(ExecutionEnvelope envelope) {
            storage.put(envelope.primaryKey(), envelope);
        }

        /**
         * 按企业标识与执行编号从内存表读取执行信封。
         *
         * @param tenantId 企业标识
         * @param executionId 执行实例编号
         * @return 命中的执行信封或空
         */
        @Override
        public Optional<ExecutionEnvelope> loadEnvelope(String tenantId, String executionId) {
            return Optional.ofNullable(storage.get(ExecutionEnvelope.buildKey(tenantId, executionId)));
        }
    }

    /**
     * 轻量纯内存 {@link RunContextFactory} 替身，内置真实 Pebble 渲染引擎而无需启动外部基础设施。
     */
    static class TestRunContextFactory extends RunContextFactory {
        private VariableRenderer renderer;

        /**
         * 初始化基于真实 {@link PebbleEngine} 的 {@link VariableRenderer}。
         */
        TestRunContextFactory() {
            PebbleEngine pebbleEngine = new PebbleEngine.Builder()
                .strictVariables(false)
                .build();
            PebbleEngineFactory factoryStub = Mockito.mock(PebbleEngineFactory.class);
            Mockito.when(factoryStub.create()).thenReturn(pebbleEngine);
            this.renderer = new VariableRenderer(factoryStub, new VariableConfiguration());
        }

        /**
         * 为单个任务构建独立的 {@link DefaultRunContext} 实例。
         *
         * @param task 当前任务对象；允许为 {@code null}
         * @param variables 当前任务可见变量映射；不能为 {@code null}
         * @return 独立的 {@link RunContext} 实例
         */
        @Override
        public RunContext of(Task task, Map<String, Object> variables) {
            return new DefaultRunContext.Builder()
                .withVariableRenderer(renderer)
                .withVariables(variables)
                .withTask(task)
                .withLogger(new RunContextLogger())
                .build();
        }
    }

    /**
     * 业务函数接口，便于在单测中以内联 Lambda 编写可控 {@link RunnableTask}。
     */
    @FunctionalInterface
    interface TaskAction {
        /**
         * 执行单测业务动作并返回节点输出。
         *
         * @param runContext 当前任务运行上下文
         * @return 节点输出对象
         * @throws Exception 允许抛出任意受检或运行期异常以验证错误处理
         */
        Output execute(RunContext runContext) throws Exception;
    }

    /**
     * 测试专用内联 {@link RunnableTask} 实现，支持自定义执行体与 {@code kill()} 钩子。
     */
    static class InlineRunnableTask extends Task implements RunnableTask<Output> {
        private TaskAction action;
        private Runnable killHook;

        /**
         * 使用步骤标识、执行动作与可选终止钩子构造内联任务。
         *
         * @param id 步骤标识
         * @param action 执行动作
         * @param killHook 终止钩子；允许为 {@code null}
         */
        private InlineRunnableTask(String id, TaskAction action, Runnable killHook) {
            this.id = id;
            this.type = InlineRunnableTask.class.getName();
            this.action = action;
            this.killHook = killHook;
        }

        /**
         * 创建不带终止钩子的内联测试任务。
         *
         * @param id 步骤标识
         * @param action 执行动作
         * @return 新建的内联测试任务
         */
        static InlineRunnableTask of(String id, TaskAction action) {
            return new InlineRunnableTask(id, action, null);
        }

        /**
         * 创建带自定义终止钩子的内联测试任务。
         *
         * @param id 步骤标识
         * @param action 执行动作
         * @param killHook 终止钩子
         * @return 新建的内联测试任务
         */
        static InlineRunnableTask of(String id, TaskAction action, Runnable killHook) {
            return new InlineRunnableTask(id, action, killHook);
        }

        /**
         * 执行注册的测试动作。
         *
         * @param runContext 当前任务运行上下文
         * @return 测试动作产出
         * @throws Exception 透传测试动作抛出的异常
         */
        @Override
        public Output run(RunContext runContext) throws Exception {
            return action.execute(runContext);
        }

        /**
         * 若配置了终止钩子则回调该钩子。
         */
        @Override
        public void kill() {
            if (killHook != null) {
                killHook.run();
            }
        }
    }

    /**
     * 简单键值输出实现，用于测试产出序列化与大小护栏。
     */
    static class MapOutput implements Output {
        private Map<String, Object> data;

        /**
         * 使用键值映射构造输出对象。
         *
         * @param data 输出键值映射
         */
        private MapOutput(Map<String, Object> data) {
            this.data = new LinkedHashMap<>(data);
        }

        /**
         * 创建键值输出实例。
         *
         * @param data 输出键值映射
         * @return {@link MapOutput} 实例
         */
        static MapOutput of(Map<String, Object> data) {
            return new MapOutput(data);
        }

        /**
         * 返回输出键值映射副本。
         *
         * @return 输出键值映射
         */
        @Override
        public Map<String, Object> toMap() {
            return new LinkedHashMap<>(data);
        }
    }

    /**
     * 用于验证 Micronaut {@code @Inject} 依赖注入的测试服务 Bean。
     */
    static class GreetingService {
        private String prefix;

        /**
         * 使用问候前缀构造测试服务。
         *
         * @param prefix 问候前缀
         */
        GreetingService(String prefix) {
            this.prefix = prefix;
        }

        /**
         * 拼接带前缀的问候文本。
         *
         * @param name 目标名称
         * @return 拼接后的问候文本
         */
        String greet(String name) {
            return prefix + ", " + name;
        }
    }

    /**
     * 支持从 JSON 反序列化并接受 Micronaut {@code @Inject} 字段注入的测试 {@link RunnableTask}。
     */
    @Getter
    @Setter
    @NoArgsConstructor
    @JsonDeserialize
    public static class InjectableEchoTask extends Task implements RunnableTask<Output> {
        private Property<String> message;

        @Inject
        private GreetingService greetingService;

        @Inject
        private FlowNodeContext injectedNodeContext;

        /**
         * 使用注入的 {@link GreetingService} 与 {@link FlowNodeContext} 渲染并产出问候语与幂等键。
         *
         * @param runContext 当前任务运行上下文
         * @return 包含 {@code greeting} 与 {@code idempotencyKey} 键的输出对象
         * @throws Exception 当渲染失败时抛出
         */
        @Override
        public Output run(RunContext runContext) throws Exception {
            FlowNodeContext nodeContext = injectedNodeContext != null
                ? injectedNodeContext
                : FlowNodeContextHolder.requireCurrent();
            String renderedTarget = nodeContext.render(message, String.class);
            List<String> parts = new ArrayList<>();
            parts.add(greetingService.greet(renderedTarget));
            return MapOutput.of(
                Map.of(
                    "greeting", parts.get(0),
                    "idempotencyKey", nodeContext.idempotencyKey("greet")
                )
            );
        }
    }
}
