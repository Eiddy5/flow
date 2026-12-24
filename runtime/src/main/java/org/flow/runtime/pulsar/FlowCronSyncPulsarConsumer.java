package org.flow.runtime.pulsar;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.PulsarClient;
import org.apache.pulsar.client.api.PulsarClientException;
import org.apache.pulsar.client.api.SubscriptionType;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.property.Property;
import org.flow.core.models.property.PropertyContext;
import org.flow.core.models.triggers.AbstractTrigger;
import org.flow.core.runtime.events.CronSyncEvent;
import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.persistence.TriggerRepository;
import org.flow.core.runtime.ports.FlowTimerPort;
import org.flow.runtime.config.FlowRuntimeProperties;
import org.flow.runtime.temporal.TemporalFlowTimerPort;
import org.flow.plugin.core.trigger.Schedule;
import org.flow.plugin.core.trigger.ScheduleOnDates;
import org.paas.pulsar.JacksonSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * {@code flow_cron_sync} 定时配置同步独立消费者：使用独立的 {@link SubscriptionType#Key_Shared} 订阅，
 * 与 {@code flow_advance} 热路径彻底物理隔离；收到 {@link CronSyncEvent} 后通过
 * {@link TriggerRepository#findAllConfigsByFlow(String, String)}（不过滤禁用态）与
 * {@link FlowDefinitionRepository#findPreviousPublished(String, String, int)}（跳过草稿）
 * 精准识别新增、更新、禁用与跨草稿删除的 {@link Schedule}/{@link ScheduleOnDates} 触发器，
 * 幂等调用 {@link FlowTimerPort} 完成同步与无状态 diff 取消。
 */
@Singleton
@Requires(beans = { PulsarClient.class, TriggerRepository.class, FlowTimerPort.class })
@Requires(property = "flow.runtime.pulsar-enabled", value = "true", defaultValue = "true")
public class FlowCronSyncPulsarConsumer extends FlowPulsarConsumerSupport<CronSyncEvent> {
    private static final String LOGICAL_SUBSCRIPTION = "flow_cron_sync_sub";
    private static final Logger LOG = LoggerFactory.getLogger(FlowCronSyncPulsarConsumer.class);

    private PulsarClient pulsarClient;
    private PulsarTopicResolver topicResolver;
    private FlowRuntimeProperties properties;
    private TriggerRepository triggerRepository;
    private FlowTimerPort timerPort;
    private FlowDefinitionRepository flowDefinitionRepository;

    /**
     * 构造定时配置同步消费者。
     *
     * @param pulsarClient 原生 Pulsar 客户端；不能为 {@code null}
     * @param topicResolver 物理 Topic 与订阅名解析器；不能为 {@code null}
     * @param properties 运行期配置属性；不能为 {@code null}
     * @param triggerRepository 触发器配置仓储；不能为 {@code null}
     * @param timerPort 耐用计时与调度端口；不能为 {@code null}
     * @param flowDefinitionRepository 可选流程定义仓储，用于回查上一正式版以精准 diff 已移除触发器与旧日期点
     */
    @Inject
    public FlowCronSyncPulsarConsumer(
        PulsarClient pulsarClient,
        PulsarTopicResolver topicResolver,
        FlowRuntimeProperties properties,
        TriggerRepository triggerRepository,
        FlowTimerPort timerPort,
        @Nullable FlowDefinitionRepository flowDefinitionRepository
    ) {
        this.pulsarClient = Objects.requireNonNull(pulsarClient, "pulsarClient must not be null");
        this.topicResolver = Objects.requireNonNull(topicResolver, "topicResolver must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.triggerRepository = Objects.requireNonNull(triggerRepository, "triggerRepository must not be null");
        this.timerPort = Objects.requireNonNull(timerPort, "timerPort must not be null");
        this.flowDefinitionRepository = flowDefinitionRepository;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected String consumerName() {
        return "flow-cron-sync-consumer";
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected Consumer<CronSyncEvent> subscribeConsumer() throws PulsarClientException {
        String physicalTopic = topicResolver.resolvePhysicalTopic(properties.getCronSyncTopic(), CronSyncEvent.class);
        String subscription = topicResolver.resolveSubscriptionName(LOGICAL_SUBSCRIPTION);
        return pulsarClient.newConsumer(new JacksonSchema<>(CronSyncEvent.class))
            .topic(physicalTopic)
            .subscriptionName(subscription)
            .subscriptionType(SubscriptionType.Key_Shared)
            .receiverQueueSize(properties.getCronSyncReceiverQueueSize())
            .ackTimeout(properties.getCronSyncAckTimeoutMillis(), TimeUnit.MILLISECONDS)
            .negativeAckRedeliveryDelay(properties.getNegativeAckRedeliveryDelayMillis(), TimeUnit.MILLISECONDS)
            .isAckReceiptEnabled(true)
            .subscribe();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected int workerCount() {
        return properties.getCronSyncWorkers();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected boolean orderedByKey() {
        return true;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected long shutdownDrainTimeoutMillis() {
        return properties.getShutdownDrainTimeoutMillis();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected void processPayload(
        Consumer<CronSyncEvent> consumer,
        Message<CronSyncEvent> message,
        CronSyncEvent payload
    ) {
        String tenantId = payload.tenantId();
        String flowId = payload.flowId();

        Map<String, TriggerRecord> recordsByTriggerId = new LinkedHashMap<>();
        List<TriggerRecord> allFlowConfigs = triggerRepository.findAllConfigsByFlow(tenantId, flowId);
        if (allFlowConfigs != null) {
            for (TriggerRecord record : allFlowConfigs) {
                recordsByTriggerId.put(record.triggerId(), record);
            }
        }

        Map<String, AbstractTrigger> currentTriggers = new LinkedHashMap<>();
        Map<String, AbstractTrigger> previousPublishedTriggers = new LinkedHashMap<>();
        if (flowDefinitionRepository != null) {
            loadTriggersFromFlow(
                flowDefinitionRepository.findByRevision(tenantId, flowId, payload.revision(), true),
                currentTriggers
            );
            if (payload.revision() > 1) {
                loadTriggersFromFlow(
                    flowDefinitionRepository.findPreviousPublished(tenantId, flowId, payload.revision()),
                    previousPublishedTriggers
                );
            }
        }

        Set<String> allTriggerIds = new LinkedHashSet<>();
        allTriggerIds.addAll(recordsByTriggerId.keySet());
        allTriggerIds.addAll(currentTriggers.keySet());
        allTriggerIds.addAll(previousPublishedTriggers.keySet());

        for (String triggerId : allTriggerIds) {
            TriggerRecord repoRecord = recordsByTriggerId.get(triggerId);
            if (repoRecord == null) {
                repoRecord = triggerRepository.findConfig(tenantId, flowId, triggerId).orElse(null);
            }
            AbstractTrigger currentDef = currentTriggers.get(triggerId);
            AbstractTrigger previousDef = previousPublishedTriggers.get(triggerId);
            boolean removedInRevision = currentDef == null && repoRecord == null && previousDef != null;

            syncSingleTrigger(payload, triggerId, repoRecord, currentDef, previousDef, removedInRevision);
        }
    }

    /**
     * 从可选的流程定义中提取全部具名触发器定义。
     *
     * @param flowOpt 可选流程定义
     * @param sink 输出映射
     */
    private void loadTriggersFromFlow(Optional<FlowWithSource> flowOpt, Map<String, AbstractTrigger> sink) {
        if (flowOpt == null || flowOpt.isEmpty() || flowOpt.get().getTriggers() == null) {
            return;
        }
        for (AbstractTrigger trigger : flowOpt.get().getTriggers()) {
            if (trigger != null && trigger.getId() != null && !trigger.getId().isBlank()) {
                sink.put(trigger.getId(), trigger);
            }
        }
    }

    /**
     * 针对单个触发器判定其类别（Cron 或指定日期）并幂等调用 {@link FlowTimerPort} 完成同步。
     *
     * @param event 原始同步事件
     * @param triggerId 触发器标识
     * @param repoRecord 仓储最新配置记录；可能为 {@code null}
     * @param currentDef 当前版本流程定义中的触发器；可能为 {@code null}
     * @param previousDef 上一正式版本流程定义中的触发器；可能为 {@code null}
     * @param removedInRevision 该触发器是否已在新正式版中被移除
     */
    private void syncSingleTrigger(
        CronSyncEvent event,
        String triggerId,
        @Nullable TriggerRecord repoRecord,
        @Nullable AbstractTrigger currentDef,
        @Nullable AbstractTrigger previousDef,
        boolean removedInRevision
    ) {
        if (isCronTrigger(repoRecord, currentDef, previousDef)) {
            TriggerRecord effective = buildEffectiveCronRecord(event, triggerId, repoRecord, currentDef, removedInRevision);
            timerPort.syncCronSchedule(effective);
            return;
        }

        if (isDateTrigger(repoRecord, currentDef, previousDef)) {
            boolean shouldClear = event.deleted()
                || event.disabled()
                || removedInRevision
                || (repoRecord != null && repoRecord.disabled())
                || (currentDef != null && currentDef.isDisabled());
            List<Long> desiredEpochMillisList = shouldClear
                ? List.of()
                : extractDateEpochMillis(repoRecord, currentDef);
            List<Long> previousEpochMillisList = collectPreviousDateEpochMillis(repoRecord, currentDef, previousDef);
            Map<String, Object> inputs = extractTriggerInputs(repoRecord, currentDef);
            timerPort.syncDateTriggers(
                event.tenantId(),
                event.flowId(),
                triggerId,
                desiredEpochMillisList,
                previousEpochMillisList,
                inputs
            );
        }
    }

    /**
     * 汇总可能存在的历史指定日期时间点（上一正式版静态日期 + 当前仓储/定义快照中已落盘的日期），
     * 供 {@link FlowTimerPort#syncDateTriggers} 在跨 Pod 或重启场景下无状态计算 diff 并取消失效 Workflow。
     *
     * @param repoRecord 当前仓储记录
     * @param currentDef 当前正式版定义
     * @param previousDef 上一正式版定义
     * @return 去重后的历史日期 UTC 毫秒列表
     */
    private List<Long> collectPreviousDateEpochMillis(
        @Nullable TriggerRecord repoRecord,
        @Nullable AbstractTrigger currentDef,
        @Nullable AbstractTrigger previousDef
    ) {
        Set<Long> merged = new LinkedHashSet<>();
        if (previousDef != null) {
            merged.addAll(extractDateEpochMillis(null, previousDef));
        }
        if (repoRecord != null) {
            merged.addAll(extractDateEpochMillis(repoRecord, null));
        }
        if (currentDef != null) {
            merged.addAll(extractDateEpochMillis(null, currentDef));
        }
        return List.copyOf(merged);
    }

    /**
     * 判定触发器是否属于 {@link Schedule} Cron 定时触发器。
     *
     * @param repoRecord 仓储配置记录
     * @param currentDef 当前定义
     * @param previousDef 上一正式版定义
     * @return 属于 Cron 触发器返回 {@code true}
     */
    private boolean isCronTrigger(
        @Nullable TriggerRecord repoRecord,
        @Nullable AbstractTrigger currentDef,
        @Nullable AbstractTrigger previousDef
    ) {
        if (currentDef instanceof Schedule || previousDef instanceof Schedule) {
            return true;
        }
        if (repoRecord == null) {
            return false;
        }
        Map<String, Object> payload = repoRecord.statePayload();
        String type = stringVal(payload.get("triggerType"));
        if (type == null) {
            type = stringVal(payload.get("type"));
        }
        if (type != null && (Schedule.class.getName().equals(type) || "Schedule".equalsIgnoreCase(type))) {
            return true;
        }
        if (payload.containsKey("cron")) {
            return true;
        }
        String scheduleId = repoRecord.temporalScheduleId();
        return scheduleId != null && scheduleId.startsWith(TemporalFlowTimerPort.CRON_SCHEDULE_PREFIX);
    }

    /**
     * 判定触发器是否属于 {@link ScheduleOnDates} 指定日期触发器。
     *
     * @param repoRecord 仓储配置记录
     * @param currentDef 当前定义
     * @param previousDef 上一正式版定义
     * @return 属于指定日期触发器返回 {@code true}
     */
    private boolean isDateTrigger(
        @Nullable TriggerRecord repoRecord,
        @Nullable AbstractTrigger currentDef,
        @Nullable AbstractTrigger previousDef
    ) {
        if (currentDef instanceof ScheduleOnDates || previousDef instanceof ScheduleOnDates) {
            return true;
        }
        if (repoRecord == null) {
            return false;
        }
        Map<String, Object> payload = repoRecord.statePayload();
        String type = stringVal(payload.get("triggerType"));
        if (type == null) {
            type = stringVal(payload.get("type"));
        }
        if (type != null && (ScheduleOnDates.class.getName().equals(type) || "ScheduleOnDates".equalsIgnoreCase(type))) {
            return true;
        }
        if (payload.containsKey("dates")) {
            return true;
        }
        String scheduleId = repoRecord.temporalScheduleId();
        return scheduleId != null && scheduleId.startsWith(TemporalFlowTimerPort.DATE_TRIGGER_PREFIX);
    }

    /**
     * 合并仓储记录、当前流程定义与同步事件，构造交给 {@link FlowTimerPort#syncCronSchedule} 的最终配置记录
     * （完整保留 {@code cron}、{@code withSeconds}、{@code timezone}、{@code inputs} 与禁用/删除语义）。
     *
     * @param event 同步事件
     * @param triggerId 触发器标识
     * @param repoRecord 仓储配置记录
     * @param currentDef 当前定义
     * @param removedInRevision 是否已在最新正式版被移除
     * @return 规范化的 {@link TriggerRecord}
     */
    private TriggerRecord buildEffectiveCronRecord(
        CronSyncEvent event,
        String triggerId,
        @Nullable TriggerRecord repoRecord,
        @Nullable AbstractTrigger currentDef,
        boolean removedInRevision
    ) {
        Map<String, Object> mergedPayload = new LinkedHashMap<>();
        if (repoRecord != null && repoRecord.statePayload() != null) {
            mergedPayload.putAll(repoRecord.statePayload());
        }
        if (currentDef instanceof Schedule schedule) {
            if (!mergedPayload.containsKey("cron") && schedule.getCron() != null) {
                mergedPayload.put("cron", schedule.getCron());
            }
            if (!mergedPayload.containsKey("withSeconds")) {
                mergedPayload.put("withSeconds", Boolean.TRUE.equals(schedule.getWithSeconds()));
            }
            if (!mergedPayload.containsKey("timezone") && schedule.getTimezone() != null) {
                mergedPayload.put("timezone", schedule.getTimezone());
            }
            if (!mergedPayload.containsKey("inputs") && schedule.getInputs() != null) {
                mergedPayload.put("inputs", schedule.getInputs());
            }
            mergedPayload.putIfAbsent("triggerType", Schedule.class.getName());
        }
        boolean deleted = event.deleted() || removedInRevision || Boolean.TRUE.equals(mergedPayload.get("deleted"));
        if (deleted) {
            mergedPayload.put("deleted", true);
        }
        boolean disabled = deleted
            || event.disabled()
            || (repoRecord != null && repoRecord.disabled())
            || (currentDef != null && currentDef.isDisabled());
        String scheduleId = repoRecord != null && repoRecord.temporalScheduleId() != null
            ? repoRecord.temporalScheduleId()
            : TemporalFlowTimerPort.cronScheduleId(event.tenantId(), event.flowId(), triggerId);
        Long lastTriggeredAt = repoRecord == null ? null : repoRecord.lastTriggeredAt();
        return TriggerRecord.config(
            event.tenantId(),
            event.flowId(),
            triggerId,
            scheduleId,
            disabled,
            lastTriggeredAt,
            mergedPayload,
            event.occurredAt()
        );
    }

    /**
     * 提取触发器配置的静态流程输入映射（优先取仓储快照，缺失时回退至触发器定义）。
     *
     * @param repoRecord 仓储配置记录
     * @param currentDef 当前触发器定义
     * @return 不可变输入映射
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> extractTriggerInputs(
        @Nullable TriggerRecord repoRecord,
        @Nullable AbstractTrigger currentDef
    ) {
        if (repoRecord != null && repoRecord.statePayload() != null
            && repoRecord.statePayload().get("inputs") instanceof Map<?, ?> map
            && !map.isEmpty()) {
            return Collections.unmodifiableMap(new LinkedHashMap<>((Map<String, Object>) map));
        }
        if (currentDef instanceof ScheduleOnDates scheduleOnDates
            && scheduleOnDates.getInputs() != null
            && !scheduleOnDates.getInputs().isEmpty()) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(scheduleOnDates.getInputs()));
        }
        return Collections.emptyMap();
    }

    /**
     * 从仓储配置载荷或 {@link ScheduleOnDates} 定义中提取目标触发时间点（UTC 毫秒列表）。
     *
     * @param repoRecord 仓储配置记录
     * @param currentDef 当前定义
     * @return 解析成功的 UTC 毫秒时间戳列表
     */
    private List<Long> extractDateEpochMillis(
        @Nullable TriggerRecord repoRecord,
        @Nullable AbstractTrigger currentDef
    ) {
        List<Long> results = new ArrayList<>();
        Object rawDates = repoRecord == null ? null : repoRecord.statePayload().get("dates");
        if (rawDates instanceof Collection<?> collection) {
            for (Object item : collection) {
                Long epochMillis = parseEpochMillis(item);
                if (epochMillis != null) {
                    results.add(epochMillis);
                }
            }
            return Collections.unmodifiableList(results);
        }

        if (currentDef instanceof ScheduleOnDates scheduleOnDates && scheduleOnDates.getDates() != null) {
            try {
                PropertyContext staticOnlyContext = new PropertyContext() {
                    @Override
                    public String render(String inline, Map<String, Object> variables) {
                        return inline;
                    }

                    @Override
                    public Map<String, Object> render(Map<String, Object> inline, Map<String, Object> variables) {
                        return inline;
                    }
                };
                List<ZonedDateTime> staticDates = Property.asList(
                    scheduleOnDates.getDates(),
                    staticOnlyContext,
                    ZonedDateTime.class
                );
                if (staticDates != null) {
                    for (ZonedDateTime dateTime : staticDates) {
                        if (dateTime != null) {
                            results.add(dateTime.toInstant().toEpochMilli());
                        }
                    }
                }
            } catch (Exception e) {
                LOG.warn("Unable to extract static dates from ScheduleOnDates trigger '{}': {}",
                    scheduleOnDates.getId(), e.getMessage());
            }
        }
        return Collections.unmodifiableList(results);
    }

    /**
     * 将日期条目（毫秒数值、{@link ZonedDateTime}、{@link Instant} 或 ISO-8601 字符串）解析为 UTC 毫秒时间戳。
     *
     * @param item 待解析元素
     * @return UTC 毫秒时间戳；无法解析时返回 {@code null}
     */
    @Nullable
    private Long parseEpochMillis(@Nullable Object item) {
        if (item == null) {
            return null;
        }
        if (item instanceof Number number) {
            return number.longValue();
        }
        if (item instanceof Instant instant) {
            return instant.toEpochMilli();
        }
        if (item instanceof ZonedDateTime zonedDateTime) {
            return zonedDateTime.toInstant().toEpochMilli();
        }
        String text = String.valueOf(item).trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ignored) {
            // 继续尝试 ISO-8601 时间解析
        }
        try {
            return Instant.parse(text).toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // 继续尝试带时区的 ZonedDateTime 解析
        }
        try {
            return ZonedDateTime.parse(text).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            LOG.warn("Unable to parse schedule date value '{}' to epoch millis", text);
            return null;
        }
    }

    /**
     * 将对象转换为非空白字符串，空白或 {@code null} 返回 {@code null}。
     *
     * @param value 待转换对象
     * @return 非空白字符串或 {@code null}
     */
    @Nullable
    private static String stringVal(@Nullable Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
