package org.flow.core.services;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.ExecutionTrigger;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.models.triggers.AbstractTrigger;
import org.flow.core.runtime.engine.ExecutionStartCoordinator;
import org.flow.core.runtime.engine.StartOutcome;
import org.flow.core.runtime.engine.StartRequest;
import org.flow.core.runtime.engine.support.EngineExpressionEvaluator;
import org.flow.core.runtime.events.FlowControlEvent;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.persistence.ExecutionCasRepository;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.ports.ExecutionTerminalWaiter;
import org.flow.core.utils.ListUtils;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.plugin.core.trigger.AbstractWebhookTrigger;
import org.flow.plugin.core.trigger.Webhook;
import org.paas.common.util.StringUtil;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 宿主侧外部回调（Webhook）统一受理门面，覆盖 {@code TRG-05}/{@code TRG-06}/{@code TRG-07}/{@code TRG-08}：
 * <ul>
 *   <li>仅匹配同企业最新非草稿、未删除、未禁用正式版本及其启用的 Webhook 触发器；</li>
 *   <li>使用 {@link MessageDigest#isEqual(byte[], byte[])} 常量时间比对回调凭证，防时序侧信道攻击；</li>
 *   <li>{@code wait = false} 立即异步返回新建执行编号；{@code wait = true} 先向 {@link ExecutionTerminalWaiter}
 *       注册终态 Future、启动实例后兜底回查一次 DB 防极速终结丢信号，再超时等待终态返回并自动注销防泄漏。</li>
 * </ul>
 */
@Singleton
@FlowDatasourceEnabled
public class FlowWebhookService {
    /** 同步回调模式默认终态等待超时时长（60 秒）。 */
    public static final long DEFAULT_WAIT_TIMEOUT_MILLIS = 60_000L;

    private FlowDefinitionRepository flowDefinitionRepository;
    private ExecutionCasRepository executionCasRepository;
    private ExecutionStartCoordinator executionStartCoordinator;
    private ExecutionTerminalWaiter executionTerminalWaiter;
    private EngineExpressionEvaluator expressionEvaluator;
    private FlowClock clock;

    /**
     * 使用流程与执行仓储、统一启动协调器、跨 Pod 终态等待器、表达式求值器与可控时钟构造外部回调门面。
     *
     * @param flowDefinitionRepository 流程定义仓储；不能为 {@code null}
     * @param executionCasRepository 执行实例 CAS 仓储（用于同步等待兜底回查 DB 终态）；不能为 {@code null}
     * @param executionStartCoordinator 统一启动协调器；不能为 {@code null}
     * @param executionTerminalWaiter 跨 Pod 终态等待器；不能为 {@code null}
     * @param expressionEvaluator 模板表达式求值器（用于渲染 {@code webhook.inputs}）；为 {@code null} 时自动创建独立实例
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     * @throws NullPointerException 当核心依赖为 {@code null} 时抛出
     */
    @Inject
    public FlowWebhookService(
        FlowDefinitionRepository flowDefinitionRepository,
        ExecutionCasRepository executionCasRepository,
        ExecutionStartCoordinator executionStartCoordinator,
        ExecutionTerminalWaiter executionTerminalWaiter,
        @Nullable EngineExpressionEvaluator expressionEvaluator,
        FlowClock clock
    ) {
        this.flowDefinitionRepository = Objects.requireNonNull(flowDefinitionRepository, "flowDefinitionRepository must not be null");
        this.executionCasRepository = Objects.requireNonNull(executionCasRepository, "executionCasRepository must not be null");
        this.executionStartCoordinator = Objects.requireNonNull(executionStartCoordinator, "executionStartCoordinator must not be null");
        this.executionTerminalWaiter = Objects.requireNonNull(executionTerminalWaiter, "executionTerminalWaiter must not be null");
        this.expressionEvaluator = expressionEvaluator != null ? expressionEvaluator : EngineExpressionEvaluator.standalone();
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * 兼容构造重载：使用默认独立 {@link EngineExpressionEvaluator} 构造外部回调门面。
     *
     * @param flowDefinitionRepository 流程定义仓储；不能为 {@code null}
     * @param executionCasRepository 执行实例 CAS 仓储；不能为 {@code null}
     * @param executionStartCoordinator 统一启动协调器；不能为 {@code null}
     * @param executionTerminalWaiter 跨 Pod 终态等待器；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     */
    public FlowWebhookService(
        FlowDefinitionRepository flowDefinitionRepository,
        ExecutionCasRepository executionCasRepository,
        ExecutionStartCoordinator executionStartCoordinator,
        ExecutionTerminalWaiter executionTerminalWaiter,
        FlowClock clock
    ) {
        this(
            flowDefinitionRepository,
            executionCasRepository,
            executionStartCoordinator,
            executionTerminalWaiter,
            null,
            clock
        );
    }

    /**
     * 受理一条宿主外部回调请求：校验同企业最新正式版与启用 Webhook 触发器、常量时间比对凭证 {@code key}，
     * 复走 {@link ExecutionStartCoordinator} 完成输入解析、前检与并发限流，按触发器 {@code wait} 标志异步或同步等待返回。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 目标流程标识；不能为 {@code null} 或空白
     * @param triggerId 目标 Webhook 触发器标识；不能为 {@code null} 或空白
     * @param key 外部请求携带的回调密钥；不能为 {@code null} 或空白
     * @param request 外部请求载体（请求体、请求头、查询参数、附加输入与可选等待超时）；允许为 {@code null}
     * @return 回调受理响应（异步模式返回初始态，同步等待模式返回终态与流程级输出）
     * @throws IllegalArgumentException 当必填标识或凭证为空白或超时时长非法时抛出
     * @throws NoSuchElementException 当流程不存在/仅有草稿/已删或触发器不存在时抛出
     * @throws IllegalStateException 当流程或触发器已禁用，或同步等待超时/被中断时抛出
     * @throws SecurityException 当回调凭证 {@code key} 不匹配时抛出
     */
    public WebhookResponse handle(
        String tenantId,
        String flowId,
        String triggerId,
        String key,
        @Nullable WebhookRequest request
    ) {
        String normalizedTenantId = requireText(tenantId, "tenantId");
        String normalizedFlowId = requireText(flowId, "flowId");
        String normalizedTriggerId = requireText(triggerId, "triggerId");
        String normalizedKey = requireText(key, "key");
        WebhookRequest effectiveRequest = request != null ? request : WebhookRequest.empty();

        // 1. 仅匹配同企业最新非草稿、未删除正式版（DEF-06 / TRG-07）
        FlowWithSource flow = flowDefinitionRepository.findLatestPublished(normalizedTenantId, normalizedFlowId)
            .orElseThrow(() -> new NoSuchElementException(
                "Published flow '" + normalizedFlowId + "' not found for tenant '" + normalizedTenantId + "'"
            ));
        if (flow.isDeleted() || flow.isDraft()) {
            throw new NoSuchElementException(
                "Published flow '" + normalizedFlowId + "' is not available for webhook execution"
            );
        }
        if (flow.isDisabled()) {
            throw new IllegalStateException("Flow '" + normalizedFlowId + "' is disabled");
        }

        // 2. 定位并校验目标 Webhook 触发器
        AbstractWebhookTrigger webhookTrigger = findWebhookTrigger(flow, normalizedTriggerId)
            .orElseThrow(() -> new NoSuchElementException(
                "Webhook trigger '" + normalizedTriggerId + "' not found on flow '" + normalizedFlowId + "'"
            ));
        if (webhookTrigger.isDisabled()) {
            throw new IllegalStateException("Webhook trigger '" + normalizedTriggerId + "' is disabled");
        }

        // 3. 常量时间比对回调凭证（TRG-07）
        String expectedKey = webhookTrigger.getKey();
        if (expectedKey == null
            || expectedKey.isBlank()
            || !MessageDigest.isEqual(
                expectedKey.getBytes(StandardCharsets.UTF_8),
                normalizedKey.getBytes(StandardCharsets.UTF_8)
            )) {
            throw new SecurityException("Invalid webhook key for trigger '" + normalizedTriggerId + "'");
        }

        // 4. 拼装触发器元数据与合并输入参数
        Map<String, Object> triggerVars = new LinkedHashMap<>();
        if (effectiveRequest.body() != null) {
            triggerVars.put("body", effectiveRequest.body());
        }
        triggerVars.put("headers", effectiveRequest.headers());
        triggerVars.put("parameters", effectiveRequest.parameters());
        triggerVars.put("receivedAt", clock.nowMillis());

        ExecutionTrigger executionTrigger = ExecutionTrigger.builder()
            .id(webhookTrigger.getId())
            .type(webhookTrigger.getType())
            .variables(triggerVars)
            .build();

        Map<String, Object> mergedInputs = new LinkedHashMap<>();
        if (webhookTrigger.getInputs() != null && !webhookTrigger.getInputs().isEmpty()) {
            Map<String, Object> evalContext = new LinkedHashMap<>();
            evalContext.put("trigger", Collections.unmodifiableMap(triggerVars));
            Map<String, Object> flowMeta = new LinkedHashMap<>();
            flowMeta.put("id", flow.getId());
            flowMeta.put("tenantId", normalizedTenantId);
            flowMeta.put("revision", flow.getRevision());
            evalContext.put("flow", Collections.unmodifiableMap(flowMeta));
            try {
                Map<String, Object> renderedTriggerInputs = expressionEvaluator.renderMap(
                    webhookTrigger.getInputs(),
                    evalContext
                );
                mergedInputs.putAll(renderedTriggerInputs);
            } catch (IllegalVariableEvaluationException e) {
                throw new IllegalArgumentException(
                    "Failed to render webhook inputs for trigger '" + normalizedTriggerId + "': " + e.getMessage(),
                    e
                );
            }
        }
        mergedInputs.putAll(effectiveRequest.inputs());

        boolean wait = (webhookTrigger instanceof Webhook webhook) && Boolean.TRUE.equals(webhook.getWait());
        boolean returnOutputs = (webhookTrigger instanceof Webhook webhook) && Boolean.TRUE.equals(webhook.getReturnOutputs());
        String executionId = StringUtil.newId();

        StartRequest startRequest = StartRequest.from(
            normalizedTenantId,
            normalizedFlowId,
            flow.getRevision(),
            executionId,
            false,
            ExecutionKind.NORMAL,
            null,
            null,
            null,
            null,
            mergedInputs,
            null,
            List.of(),
            executionTrigger,
            null,
            wait,
            null,
            0,
            1,
            null,
            flow,
            null
        );

        // 5. 异步模式立即返回（TRG-05）
        if (!wait) {
            StartOutcome outcome = executionStartCoordinator.startSync(startRequest);
            Execution created = outcome.execution();
            return WebhookResponse.from(created.getId(), created.getState().getCurrent(), Map.of());
        }

        // 6. 同步等待模式（TRG-06）：先注册 Future -> 启动实例 -> 兜底查一次 DB 终态 -> 超时等待 -> 清理注销
        long waitTimeoutMillis = effectiveRequest.timeoutMillis() != null
            ? effectiveRequest.timeoutMillis()
            : DEFAULT_WAIT_TIMEOUT_MILLIS;
        CompletableFuture<FlowControlEvent> terminalFuture = executionTerminalWaiter.register(
            normalizedTenantId,
            executionId
        );
        try {
            StartOutcome outcome = executionStartCoordinator.startSync(startRequest);
            Execution started = outcome.execution();

            // 若启动即到达终态（如前检 FAIL_EXECUTION 或并发限流 CANCEL/FAIL）直接返回
            if (started.getState().isTerminated()) {
                Map<String, Object> outputs = returnOutputs
                    ? loadOutputsOrEmpty(normalizedTenantId, started.getId())
                    : Collections.emptyMap();
                return WebhookResponse.from(
                    started.getId(),
                    started.getState().getCurrent(),
                    outputs
                );
            }

            // 兜底查一次数据库终态，防止极速执行在回调线程返回前已结束导致丢失广播信号
            Optional<ExecutionEnvelope> immediateCheck = executionCasRepository.loadEnvelope(
                normalizedTenantId,
                executionId
            );
            if (immediateCheck.isPresent() && immediateCheck.get().execution().getState().isTerminated()) {
                ExecutionEnvelope terminalEnvelope = immediateCheck.get();
                return WebhookResponse.from(
                    executionId,
                    terminalEnvelope.execution().getState().getCurrent(),
                    returnOutputs ? terminalEnvelope.outputs() : Collections.emptyMap()
                );
            }

            FlowControlEvent event = terminalFuture.get(waitTimeoutMillis, TimeUnit.MILLISECONDS);
            return WebhookResponse.from(
                executionId,
                event.finalState(),
                returnOutputs ? event.outputs() : Collections.emptyMap()
            );
        } catch (TimeoutException timeoutException) {
            // 超时前最后再兜底查一次 DB 终态，避免广播延迟导致的误超时
            Optional<ExecutionEnvelope> fallbackCheck = executionCasRepository.loadEnvelope(
                normalizedTenantId,
                executionId
            );
            if (fallbackCheck.isPresent() && fallbackCheck.get().execution().getState().isTerminated()) {
                ExecutionEnvelope terminalEnvelope = fallbackCheck.get();
                return WebhookResponse.from(
                    executionId,
                    terminalEnvelope.execution().getState().getCurrent(),
                    returnOutputs ? terminalEnvelope.outputs() : Collections.emptyMap()
                );
            }
            throw new IllegalStateException(
                "Timed out waiting for webhook execution '" + executionId + "' after " + waitTimeoutMillis + "ms",
                timeoutException
            );
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                "Interrupted while waiting for webhook execution '" + executionId + "'",
                interruptedException
            );
        } catch (ExecutionException executionException) {
            throw new IllegalStateException(
                "Failed while waiting for webhook execution '" + executionId + "'",
                executionException.getCause()
            );
        } finally {
            executionTerminalWaiter.unregister(normalizedTenantId, executionId, terminalFuture);
        }
    }

    /**
     * 在流程触发器列表中按标识查找 {@link AbstractWebhookTrigger}。
     *
     * @param flow 流程定义
     * @param triggerId 目标触发器标识
     * @return 匹配的 Webhook 触发器；不存在或类型不匹配时返回 {@link Optional#empty()}
     */
    private static Optional<AbstractWebhookTrigger> findWebhookTrigger(FlowWithSource flow, String triggerId) {
        for (AbstractTrigger trigger : ListUtils.emptyOnNull(flow.getTriggers())) {
            if (trigger instanceof AbstractWebhookTrigger webhookTrigger && triggerId.equals(trigger.getId())) {
                return Optional.of(webhookTrigger);
            }
        }
        return Optional.empty();
    }

    /**
     * 查询执行实例的流程级输出映射，不存在时返回空映射。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @return 输出映射
     */
    private Map<String, Object> loadOutputsOrEmpty(String tenantId, String executionId) {
        return executionCasRepository.getOutputs(tenantId, executionId).orElse(Collections.emptyMap());
    }

    /**
     * 校验字符串参数非空非空白并返回去空白后的值。
     *
     * @param value 待校验值
     * @param fieldName 参数名称
     * @return 去空白后的字符串
     * @throws IllegalArgumentException 当值为空白时抛出
     */
    private static String requireText(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value.trim();
    }

    /**
     * 外部回调请求不可变载体。
     *
     * @param body 请求体载荷（JSON 对象、数组或文本）；允许为 {@code null}
     * @param headers 请求头映射；防御性复制为不可变映射
     * @param parameters 查询参数映射；防御性复制为不可变映射
     * @param inputs 宿主解析后附加传入的流程输入映射；防御性复制为不可变映射
     * @param timeoutMillis 同步等待模式下的超时毫秒数；为 {@code null} 时使用默认值 {@value #DEFAULT_WAIT_TIMEOUT_MILLIS}
     */
    public record WebhookRequest(
        Object body,
        Map<String, List<String>> headers,
        Map<String, List<String>> parameters,
        Map<String, Object> inputs,
        Long timeoutMillis
    ) {
        /**
         * 紧凑构造方法，校验超时参数合法性并对请求头、查询参数与输入映射执行防御性不可变复制。
         *
         * @param body 请求体；允许为 {@code null}
         * @param headers 请求头映射；允许为 {@code null}
         * @param parameters 查询参数映射；允许为 {@code null}
         * @param inputs 附加输入映射；允许为 {@code null}
         * @param timeoutMillis 等待超时毫秒数；非空时必须大于 0
         * @throws IllegalArgumentException 当 {@code timeoutMillis <= 0} 时抛出
         */
        public WebhookRequest {
            if (timeoutMillis != null && timeoutMillis <= 0L) {
                throw new IllegalArgumentException("timeoutMillis must be > 0");
            }
            headers = copyMultiValueMap(headers);
            parameters = copyMultiValueMap(parameters);
            inputs = copyNullableValueMap(inputs);
        }

        /**
         * 创建外部回调请求载体实例。外部调用方必须通过本工厂构造，不得直接调用构造方法。
         *
         * @param body 请求体载荷；允许为 {@code null}
         * @param headers 请求头映射；允许为 {@code null}
         * @param parameters 查询参数映射；允许为 {@code null}
         * @param inputs 附加输入映射；允许为 {@code null}
         * @param timeoutMillis 可选同步等待超时毫秒数；允许为 {@code null}
         * @return 不可变的 {@link WebhookRequest} 实例
         */
        public static WebhookRequest from(
            @Nullable Object body,
            @Nullable Map<String, List<String>> headers,
            @Nullable Map<String, List<String>> parameters,
            @Nullable Map<String, Object> inputs,
            @Nullable Long timeoutMillis
        ) {
            return new WebhookRequest(body, headers, parameters, inputs, timeoutMillis);
        }

        /**
         * 创建空回调请求载体。
         *
         * @return 空白的不可变 {@link WebhookRequest} 实例
         */
        public static WebhookRequest empty() {
            return from(null, null, null, null, null);
        }
    }

    /**
     * 外部回调受理结果不可变响应。
     *
     * @param executionId 创建的执行实例编号；不能为 {@code null} 或空白
     * @param state 异步模式下的初始状态或同步等待模式下的最终状态；不能为 {@code null}
     * @param outputs 同步等待模式下的流程级输出映射；防御性复制为不可变映射
     */
    public record WebhookResponse(
        String executionId,
        State.Type state,
        Map<String, Object> outputs
    ) {
        /**
         * 紧凑构造方法，校验必填执行编号与状态并防御性复制输出映射。
         *
         * @param executionId 执行实例编号；不能为 {@code null} 或空白
         * @param state 执行状态；不能为 {@code null}
         * @param outputs 输出映射；允许为 {@code null}
         * @throws IllegalArgumentException 当 {@code executionId} 为空白时抛出
         * @throws NullPointerException 当 {@code state} 为 {@code null} 时抛出
         */
        public WebhookResponse {
            if (executionId == null || executionId.isBlank()) {
                throw new IllegalArgumentException("executionId must not be blank");
            }
            Objects.requireNonNull(state, "state must not be null");
            outputs = copyNullableValueMap(outputs);
        }

        /**
         * 创建外部回调响应实例。外部调用方必须通过本工厂构造，不得直接调用构造方法。
         *
         * @param executionId 执行实例编号；不能为 {@code null} 或空白
         * @param state 执行状态；不能为 {@code null}
         * @param outputs 输出映射；允许为 {@code null}
         * @return 不可变的 {@link WebhookResponse} 实例
         */
        public static WebhookResponse from(
            String executionId,
            State.Type state,
            @Nullable Map<String, Object> outputs
        ) {
            return new WebhookResponse(executionId, state, outputs);
        }
    }

    /**
     * 防御性复制允许包含 {@code null} 值的映射为不可变映射。
     *
     * @param source 待复制映射；允许为 {@code null}
     * @return 不可变映射
     */
    private static Map<String, Object> copyNullableValueMap(@Nullable Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    /**
     * 防御性复制多值字符串映射（如请求头/查询参数）为不可变映射。
     *
     * @param source 待复制映射；允许为 {@code null}
     * @return 不可变多值映射
     */
    private static Map<String, List<String>> copyMultiValueMap(@Nullable Map<String, List<String>> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, List<String>> copy = new LinkedHashMap<>(source.size());
        for (Map.Entry<String, List<String>> entry : source.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            List<String> values = entry.getValue();
            copy.put(entry.getKey(), values == null ? List.of() : List.copyOf(values));
        }
        return Collections.unmodifiableMap(copy);
    }
}
