package org.flow.runtime.temporal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import org.flow.core.runtime.events.DelayRequest;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.runtime.ports.FlowTimerPort;
import org.flow.runtime.config.FlowRuntimeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.client.schedules.Schedule;
import io.temporal.client.schedules.ScheduleActionStartWorkflow;
import io.temporal.client.schedules.ScheduleAlreadyRunningException;
import io.temporal.client.schedules.ScheduleCalendarSpec;
import io.temporal.client.schedules.ScheduleClient;
import io.temporal.client.schedules.ScheduleHandle;
import io.temporal.client.schedules.ScheduleOptions;
import io.temporal.client.schedules.ScheduleRange;
import io.temporal.client.schedules.ScheduleSpec;
import io.temporal.client.schedules.ScheduleState;
import io.temporal.client.schedules.ScheduleUpdate;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 基于纯净 {@code io.temporal:temporal-sdk} 的 {@link FlowTimerPort} 耐用计时与调度端口实现。
 * 支持：
 * <ul>
 *   <li>{@link #scheduleDelaySync(DelayRequest)}：幂等启动 {@link FlowDelayWorkflow} 并吸收已存在冲突；</li>
 *   <li>{@link #cancelDelaySync(String)}：取消或终止工作流并幂等吸收 {@code NOT_FOUND}；</li>
 *   <li>{@link #syncCronSchedule(TriggerRecord)}：通过 {@link ScheduleClient} 幂等创建/更新/暂停/删除 Cron 调度
 *       （同时支持标准 5 段表达式与 {@code withSeconds=true} 的 6 段含秒表达式映射至 {@link ScheduleCalendarSpec}）；</li>
 *   <li>{@link #syncDateTriggers}：结合持久化历史时间点与本地缓存跨 Pod 无状态 diff 取消失效时间点，
 *       对未来时间点启动 {@code flow-date:...} 延迟工作流并完整透传触发器 {@code inputs}。</li>
 * </ul>
 */
@Singleton
@Requires(beans = WorkflowClient.class)
@Requires(property = "flow.runtime.temporal-enabled", value = "true", defaultValue = "true")
public class TemporalFlowTimerPort implements FlowTimerPort {
    /** Cron Temporal Schedule 标识前缀。 */
    public static final String CRON_SCHEDULE_PREFIX = "flow-cron:";
    /** 指定日期触发 Temporal 工作流标识前缀。 */
    public static final String DATE_TRIGGER_PREFIX = "flow-date:";

    private static final Logger LOG = LoggerFactory.getLogger(TemporalFlowTimerPort.class);

    private static final Map<String, Integer> MONTH_ALIASES = Map.ofEntries(
        Map.entry("JAN", 1),
        Map.entry("FEB", 2),
        Map.entry("MAR", 3),
        Map.entry("APR", 4),
        Map.entry("MAY", 5),
        Map.entry("JUN", 6),
        Map.entry("JUL", 7),
        Map.entry("AUG", 8),
        Map.entry("SEP", 9),
        Map.entry("OCT", 10),
        Map.entry("NOV", 11),
        Map.entry("DEC", 12)
    );

    private static final Map<String, Integer> DAY_OF_WEEK_ALIASES = Map.ofEntries(
        Map.entry("SUN", 0),
        Map.entry("MON", 1),
        Map.entry("TUE", 2),
        Map.entry("WED", 3),
        Map.entry("THU", 4),
        Map.entry("FRI", 5),
        Map.entry("SAT", 6)
    );

    private WorkflowClient workflowClient;
    private ScheduleClient scheduleClient;
    private FlowRuntimeProperties properties;
    private FlowClock clock;
    private ConcurrentHashMap<String, Set<Long>> trackedDateTriggers;

    /**
     * 构造 Temporal 计时与定时调度端口实现。
     *
     * @param workflowClient Temporal 工作流客户端；不能为 {@code null}
     * @param scheduleClient 可选 Temporal Schedule 客户端（使用 Cron 调度时必需）
     * @param properties 运行期配置属性；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     */
    @Inject
    public TemporalFlowTimerPort(
        WorkflowClient workflowClient,
        @Nullable ScheduleClient scheduleClient,
        FlowRuntimeProperties properties,
        FlowClock clock
    ) {
        this.workflowClient = Objects.requireNonNull(workflowClient, "workflowClient must not be null");
        this.scheduleClient = scheduleClient;
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.trackedDateTriggers = new ConcurrentHashMap<>();
    }

    /**
     * 按规范格式拼装 Cron 调度在 Temporal 中的唯一 Schedule 标识。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param triggerId 触发器标识
     * @return {@code flow-cron:{tenantId}:{flowId}:{triggerId}}
     */
    public static String cronScheduleId(String tenantId, String flowId, String triggerId) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(flowId, "flowId");
        requireNonBlank(triggerId, "triggerId");
        return CRON_SCHEDULE_PREFIX + tenantId + ":" + flowId + ":" + triggerId;
    }

    /**
     * 按规范格式拼装指定日期触发器单个时间点在 Temporal 中的工作流标识。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param triggerId 触发器标识
     * @param epochMillis 触发时间 UTC 毫秒值
     * @return {@code flow-date:{tenantId}:{flowId}:{triggerId}:{epochMillis}}
     */
    public static String dateTriggerWorkflowId(String tenantId, String flowId, String triggerId, long epochMillis) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(flowId, "flowId");
        requireNonBlank(triggerId, "triggerId");
        return DATE_TRIGGER_PREFIX + tenantId + ":" + flowId + ":" + triggerId + ":" + epochMillis;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void scheduleDelaySync(DelayRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        FlowDelayPayload payload = FlowDelayPayload.forDelay(request);
        startDelayWorkflowIdempotently(request.workflowId(), payload);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void cancelDelaySync(String workflowId) {
        requireNonBlank(workflowId, "workflowId");
        WorkflowStub stub = workflowClient.newUntypedWorkflowStub(workflowId);
        try {
            stub.cancel();
        } catch (RuntimeException cancelError) {
            if (isWorkflowAlreadyGone(cancelError)) {
                LOG.debug("Delay workflow '{}' already completed or not found during cancel; ignoring idempotently", workflowId);
                return;
            }
            LOG.warn("Cancel failed for delay workflow '{}', attempting terminate fallback: {}", workflowId, cancelError.getMessage());
            try {
                stub.terminate("Flow delay cancelled");
            } catch (RuntimeException terminateError) {
                if (isWorkflowAlreadyGone(terminateError)) {
                    LOG.debug("Delay workflow '{}' already gone during terminate fallback; ignoring idempotently", workflowId);
                    return;
                }
                throw terminateError;
            }
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @SuppressWarnings("unchecked")
    public void syncCronSchedule(TriggerRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        if (scheduleClient == null) {
            throw new IllegalStateException("ScheduleClient bean is required to sync Cron schedule");
        }

        String scheduleId = (record.temporalScheduleId() != null && !record.temporalScheduleId().isBlank())
            ? record.temporalScheduleId()
            : cronScheduleId(record.tenantId(), record.flowId(), record.triggerId());

        Map<String, Object> payload = record.statePayload();
        boolean deleted = Boolean.TRUE.equals(payload.get("deleted"));
        String cron = extractString(payload.get("cron"));

        if (deleted || cron == null) {
            deleteScheduleIdempotently(scheduleId);
            return;
        }

        String timezone = extractString(payload.get("timezone"));
        boolean withSeconds = Boolean.TRUE.equals(payload.get("withSeconds"));
        Map<String, Object> inputs = payload.get("inputs") instanceof Map<?, ?> map
            ? new LinkedHashMap<>((Map<String, Object>) map)
            : Collections.emptyMap();

        Schedule schedule = buildCronSchedule(
            scheduleId,
            record.tenantId(),
            record.flowId(),
            record.triggerId(),
            cron,
            withSeconds,
            timezone,
            inputs,
            record.disabled()
        );

        try {
            scheduleClient.createSchedule(scheduleId, schedule, ScheduleOptions.newBuilder().build());
        } catch (ScheduleAlreadyRunningException alreadyRunning) {
            updateExistingSchedule(scheduleId, schedule);
        } catch (RuntimeException error) {
            if (isAlreadyExists(error)) {
                updateExistingSchedule(scheduleId, schedule);
                return;
            }
            throw error;
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void syncDateTriggers(
        String tenantId,
        String flowId,
        String triggerId,
        List<Long> epochMillisList,
        @Nullable List<Long> previousEpochMillisList,
        @Nullable Map<String, Object> inputs
    ) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(flowId, "flowId");
        requireNonBlank(triggerId, "triggerId");
        Objects.requireNonNull(epochMillisList, "epochMillisList must not be null");

        long now = clock.nowMillis();
        Set<Long> desiredFutureDates = new TreeSet<>();
        for (Long epochMillis : epochMillisList) {
            if (epochMillis != null && epochMillis > now) {
                desiredFutureDates.add(epochMillis);
            }
        }

        String trackingKey = dateTrackingKey(tenantId, flowId, triggerId);
        Set<Long> candidatesToCancel = new LinkedHashSet<>(trackedDateTriggers.getOrDefault(trackingKey, Set.of()));
        if (previousEpochMillisList != null) {
            for (Long previousEpoch : previousEpochMillisList) {
                if (previousEpoch != null) {
                    candidatesToCancel.add(previousEpoch);
                }
            }
        }
        candidatesToCancel.removeAll(desiredFutureDates);

        for (Long obsoleteEpoch : candidatesToCancel) {
            cancelDelaySync(dateTriggerWorkflowId(tenantId, flowId, triggerId, obsoleteEpoch));
        }

        Map<String, Object> safeInputs = (inputs == null || inputs.isEmpty())
            ? Collections.emptyMap()
            : Collections.unmodifiableMap(new LinkedHashMap<>(inputs));

        for (Long futureEpoch : desiredFutureDates) {
            String workflowId = dateTriggerWorkflowId(tenantId, flowId, triggerId, futureEpoch);
            FlowDelayPayload payload = FlowDelayPayload.forDateTrigger(
                tenantId,
                flowId,
                triggerId,
                futureEpoch,
                safeInputs
            );
            startDelayWorkflowIdempotently(workflowId, payload);
        }

        if (desiredFutureDates.isEmpty()) {
            trackedDateTriggers.remove(trackingKey);
        } else {
            trackedDateTriggers.put(trackingKey, Collections.unmodifiableSet(desiredFutureDates));
        }
    }

    /**
     * 返回指定日期触发器当前已追踪的未来时间点只读视图（供测试与观测核验）。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param triggerId 触发器标识
     * @return 当前追踪的未来时间点集合
     */
    public Set<Long> trackedDateTriggers(String tenantId, String flowId, String triggerId) {
        return trackedDateTriggers.getOrDefault(dateTrackingKey(tenantId, flowId, triggerId), Set.of());
    }

    /**
     * 幂等异步启动单个 {@link FlowDelayWorkflow}，遇相同 {@code workflowId} 已存在时静默吸收。
     *
     * @param workflowId Temporal 工作流唯一标识
     * @param payload 工作流输入载荷
     */
    private void startDelayWorkflowIdempotently(String workflowId, FlowDelayPayload payload) {
        WorkflowOptions options = WorkflowOptions.newBuilder()
            .setWorkflowId(workflowId)
            .setTaskQueue(properties.getTemporalTaskQueue())
            .build();
        WorkflowStub stub = workflowClient.newUntypedWorkflowStub(FlowDelayWorkflow.WORKFLOW_TYPE, options);
        try {
            stub.start(payload);
        } catch (WorkflowExecutionAlreadyStarted alreadyStarted) {
            LOG.debug("Delay workflow '{}' already started; absorbing idempotently", workflowId);
        } catch (RuntimeException error) {
            if (isAlreadyExists(error)) {
                LOG.debug("Delay workflow '{}' already exists (gRPC ALREADY_EXISTS); absorbing idempotently", workflowId);
                return;
            }
            throw error;
        }
    }

    /**
     * 构造 Temporal Cron {@link Schedule} 描述对象，动作指向 {@link FlowDelayWorkflow} 立即发 {@code CRON_TRIGGER}。
     * 5 段表达式走 {@link ScheduleSpec.Builder#setCronExpressions(List)}；
     * {@code withSeconds=true} 的 6 段含秒表达式映射为 {@link ScheduleCalendarSpec} 以精准保留秒级语义。
     *
     * @param scheduleId Schedule 唯一标识
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param triggerId 触发器标识
     * @param cron Cron 表达式
     * @param withSeconds 是否为 6 段含秒精度表达式
     * @param timezone 可选时区名
     * @param inputs 触发器附加输入
     * @param paused 是否处于暂停态
     * @return 不可变的 Temporal {@link Schedule} 定义
     */
    private Schedule buildCronSchedule(
        String scheduleId,
        String tenantId,
        String flowId,
        String triggerId,
        String cron,
        boolean withSeconds,
        @Nullable String timezone,
        Map<String, Object> inputs,
        boolean paused
    ) {
        FlowDelayPayload cronPayload = FlowDelayPayload.forCron(tenantId, flowId, triggerId, inputs);
        WorkflowOptions actionWorkflowOptions = WorkflowOptions.newBuilder()
            .setWorkflowId(scheduleId + "-run")
            .setTaskQueue(properties.getTemporalTaskQueue())
            .build();
        ScheduleActionStartWorkflow action = ScheduleActionStartWorkflow.newBuilder()
            .setWorkflowType(FlowDelayWorkflow.WORKFLOW_TYPE)
            .setArguments(cronPayload)
            .setOptions(actionWorkflowOptions)
            .build();

        ScheduleSpec.Builder specBuilder = ScheduleSpec.newBuilder();
        String trimmedCron = cron.trim();
        String[] parts = trimmedCron.split("\\s+");
        if (withSeconds || (!trimmedCron.startsWith("@") && parts.length == 6)) {
            if (parts.length != 6) {
                throw new IllegalArgumentException(
                    "Cron expression with withSeconds=true must contain 6 fields, actual: '" + cron + "'"
                );
            }
            specBuilder.setCalendars(List.of(parseSixFieldCronToCalendarSpec(parts)));
        } else {
            specBuilder.setCronExpressions(List.of(trimmedCron));
        }
        if (timezone != null) {
            specBuilder.setTimeZoneName(timezone);
        }

        ScheduleState state = ScheduleState.newBuilder()
            .setPaused(paused)
            .setNote(paused ? "Paused by flow definition" : "Active flow schedule")
            .build();

        return Schedule.newBuilder()
            .setAction(action)
            .setSpec(specBuilder.build())
            .setState(state)
            .build();
    }

    /**
     * 将 6 段含秒 Cron 表达式（{@code second minute hour dayOfMonth month dayOfWeek}）
     * 映射为 Temporal {@link ScheduleCalendarSpec}。
     *
     * @param fields 长度固定为 6 的 Cron 字段数组
     * @return 对应的 {@link ScheduleCalendarSpec}
     */
    static ScheduleCalendarSpec parseSixFieldCronToCalendarSpec(String[] fields) {
        List<ScheduleRange> seconds = parseCronFieldRanges(fields[0], 0, 59, Map.of(), false);
        List<ScheduleRange> minutes = parseCronFieldRanges(fields[1], 0, 59, Map.of(), false);
        List<ScheduleRange> hours = parseCronFieldRanges(fields[2], 0, 23, Map.of(), false);
        List<ScheduleRange> daysOfMonth = parseCronFieldRanges(fields[3], 1, 31, Map.of(), false);
        List<ScheduleRange> months = parseCronFieldRanges(fields[4], 1, 12, MONTH_ALIASES, false);
        List<ScheduleRange> daysOfWeek = parseCronFieldRanges(fields[5], 0, 6, DAY_OF_WEEK_ALIASES, true);

        return ScheduleCalendarSpec.newBuilder()
            .setSeconds(seconds)
            .setMinutes(minutes)
            .setHour(hours)
            .setDayOfMonth(daysOfMonth)
            .setMonth(months)
            .setDayOfWeek(daysOfWeek)
            .build();
    }

    /**
     * 解析单个 Cron 字段表达式（支持 {@code *}、{@code ?}、{@code *\/step}、{@code a}、{@code a-b}、{@code a-b/step} 及逗号列表）
     * 为 Temporal {@link ScheduleRange} 列表。
     *
     * @param expression 单个字段表达式
     * @param min 允许最小值
     * @param max 允许最大值
     * @param aliases 英文名称映射表（月份或星期）
     * @param mapSevenToZero 是否将 {@code 7} 映射为 {@code 0}（周日）
     * @return 解析后的 {@link ScheduleRange} 列表
     */
    private static List<ScheduleRange> parseCronFieldRanges(
        String expression,
        int min,
        int max,
        Map<String, Integer> aliases,
        boolean mapSevenToZero
    ) {
        String trimmed = expression.trim();
        if ("*".equals(trimmed) || "?".equals(trimmed)) {
            return List.of(new ScheduleRange(min, max, 1));
        }

        String[] tokens = trimmed.split(",");
        List<ScheduleRange> ranges = new ArrayList<>(tokens.length);
        for (String rawToken : tokens) {
            String token = rawToken.trim();
            if (token.isEmpty()) {
                continue;
            }
            int step = 1;
            String rangePart = token;
            int slashIndex = token.indexOf('/');
            if (slashIndex >= 0) {
                rangePart = token.substring(0, slashIndex).trim();
                step = Integer.parseInt(token.substring(slashIndex + 1).trim());
                if (step <= 0) {
                    throw new IllegalArgumentException("Cron step must be > 0 in expression: " + expression);
                }
            }

            if ("*".equals(rangePart) || "?".equals(rangePart)) {
                ranges.add(new ScheduleRange(min, max, step));
                continue;
            }

            int dashIndex = rangePart.indexOf('-');
            if (dashIndex >= 0) {
                int start = parseCronAtom(rangePart.substring(0, dashIndex), min, max, aliases, mapSevenToZero);
                int end = parseCronAtom(rangePart.substring(dashIndex + 1), min, max, aliases, mapSevenToZero);
                if (start > end) {
                    throw new IllegalArgumentException("Cron range start > end in expression: " + expression);
                }
                ranges.add(new ScheduleRange(start, end, step));
            } else {
                int single = parseCronAtom(rangePart, min, max, aliases, mapSevenToZero);
                if (slashIndex >= 0) {
                    ranges.add(new ScheduleRange(single, max, step));
                } else {
                    ranges.add(new ScheduleRange(single, single, 1));
                }
            }
        }
        if (ranges.isEmpty()) {
            throw new IllegalArgumentException("Empty cron field expression: " + expression);
        }
        return List.copyOf(ranges);
    }

    /**
     * 解析单个 Cron 数值或别名原子并执行上下界合法性校验。
     *
     * @param raw 原始原子文本
     * @param min 最小值
     * @param max 最大值
     * @param aliases 别名表
     * @param mapSevenToZero 是否将 7 归一化为 0
     * @return 解析后的整型值
     */
    private static int parseCronAtom(
        String raw,
        int min,
        int max,
        Map<String, Integer> aliases,
        boolean mapSevenToZero
    ) {
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        Integer mapped = aliases.get(normalized);
        int value = mapped != null ? mapped : Integer.parseInt(normalized);
        if (mapSevenToZero && value == 7) {
            value = 0;
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(
                "Cron value " + raw + " out of valid range [" + min + ", " + max + "]"
            );
        }
        return value;
    }

    /**
     * 幂等更新已存在的 Temporal Cron Schedule（同步更新 Spec、Action 与暂停状态）。
     *
     * @param scheduleId Schedule 标识
     * @param desired 期望 Schedule 定义
     */
    private void updateExistingSchedule(String scheduleId, Schedule desired) {
        ScheduleHandle handle = scheduleClient.getHandle(scheduleId);
        handle.update(input -> new ScheduleUpdate(desired));
    }

    /**
     * 幂等删除指定 Temporal Schedule，不存在时静默忽略。
     *
     * @param scheduleId Schedule 标识
     */
    private void deleteScheduleIdempotently(String scheduleId) {
        ScheduleHandle handle = scheduleClient.getHandle(scheduleId);
        try {
            handle.delete();
        } catch (RuntimeException error) {
            if (isWorkflowAlreadyGone(error)) {
                LOG.debug("Cron schedule '{}' not found during delete; ignoring idempotently", scheduleId);
                return;
            }
            throw error;
        }
    }

    /**
     * 判断异常链是否代表资源已不存在或已进入终态（gRPC {@code NOT_FOUND} 或 {@code FAILED_PRECONDITION}）。
     *
     * @param error 捕获异常
     * @return 可幂等忽略返回 {@code true}
     */
    private static boolean isWorkflowAlreadyGone(Throwable error) {
        Status.Code code = extractGrpcStatusCode(error);
        return code == Status.Code.NOT_FOUND || code == Status.Code.FAILED_PRECONDITION;
    }

    /**
     * 判断异常链是否代表资源已存在（{@link WorkflowExecutionAlreadyStarted}、
     * {@link ScheduleAlreadyRunningException} 或 gRPC {@code ALREADY_EXISTS}）。
     *
     * @param error 捕获异常
     * @return 已存在冲突返回 {@code true}
     */
    private static boolean isAlreadyExists(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth < 8) {
            if (cursor instanceof WorkflowExecutionAlreadyStarted
                || cursor instanceof ScheduleAlreadyRunningException) {
                return true;
            }
            if (cursor instanceof StatusRuntimeException statusError
                && statusError.getStatus().getCode() == Status.Code.ALREADY_EXISTS) {
                return true;
            }
            cursor = cursor.getCause();
            depth++;
        }
        return false;
    }

    /**
     * 从异常因果链中提取 gRPC {@link Status.Code}。
     *
     * @param error 捕获异常
     * @return 对应的状态码；非 gRPC 异常时返回 {@code null}
     */
    @Nullable
    private static Status.Code extractGrpcStatusCode(Throwable error) {
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth < 8) {
            if (cursor instanceof StatusRuntimeException statusError) {
                return statusError.getStatus().getCode();
            }
            cursor = cursor.getCause();
            depth++;
        }
        return null;
    }

    /**
     * 提取非空白字符串值，空白或 {@code null} 时返回 {@code null}。
     *
     * @param raw 原始对象
     * @return 去首尾空白后的字符串或 {@code null}
     */
    @Nullable
    private static String extractString(@Nullable Object raw) {
        if (raw == null) {
            return null;
        }
        String text = String.valueOf(raw).trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * 生成指定日期触发器内存追踪键。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param triggerId 触发器标识
     * @return 追踪键
     */
    private static String dateTrackingKey(String tenantId, String flowId, String triggerId) {
        return tenantId + ":" + flowId + ":" + triggerId;
    }

    /**
     * 校验字符串非空且非空白。
     *
     * @param value 待校验值
     * @param name 参数名称
     */
    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
