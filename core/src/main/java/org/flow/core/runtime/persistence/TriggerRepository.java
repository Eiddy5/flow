package org.flow.core.runtime.persistence;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.runtime.model.TriggerRecordType;
import org.flow.core.runtime.persistence.entries.TriggerEntry;
import org.flow.gen.flow.records.TriggersRecord;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.InsertOnDuplicateSetMoreStep;
import org.jooq.UpdateSetMoreStep;
import org.jooq.impl.DSL;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import static org.flow.gen.flow.Tables.TRIGGERS;

/**
 * {@code triggers} 表仓储实现，统一管理触发器配置快照（{@link TriggerRecordType#CONFIG}）
 * 与多上游条件汇聚窗口（{@link TriggerRecordType#WINDOW}），提供强企业隔离与行级 {@code xmin::text} CAS 窗口合并。
 */
@Singleton
@FlowDatasourceEnabled
public class TriggerRepository {
    private static final String XMIN_ALIAS = "xmin";
    private static final String WINDOW_SATISFIED_KEY = "_satisfied";
    private static final int MAX_WINDOW_CAS_RETRIES = 3;

    private JooqDSLContextWrapper dslContextWrapper;
    private FlowClock clock;

    /**
     * 使用 Flow 数据源事务包装器与可控时钟构造触发器仓储。
     *
     * @param dslContextWrapper PostgreSQL jOOQ 事务包装器；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     * @throws NullPointerException 当任意参数为 {@code null} 时抛出
     */
    @Inject
    public TriggerRepository(JooqDSLContextWrapper dslContextWrapper, FlowClock clock) {
        this.dslContextWrapper = Objects.requireNonNull(dslContextWrapper, "dslContextWrapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * 在独立事务内按期望配置列表全量对齐指定流程的 {@code CONFIG} 触发器记录。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param configs 目标配置记录列表；为空列表时删除该流程下全部 {@code CONFIG} 记录
     */
    public void upsertConfigs(String tenantId, String flowId, List<TriggerRecord> configs) {
        dslContextWrapper.transaction(configuration -> upsertConfigs(DSL.using(configuration), tenantId, flowId, configs));
    }

    /**
     * 复用调用方事务上下文全量对齐指定流程的 {@code CONFIG} 触发器记录：清理已移除的触发器并幂等更新保留项。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param configs 目标配置记录列表；允许为空列表，不能为 {@code null}
     * @throws IllegalArgumentException 当列表中包含非 {@link TriggerRecordType#CONFIG} 或跨流程/跨企业记录时抛出
     */
    public void upsertConfigs(DSLContext dsl, String tenantId, String flowId, List<TriggerRecord> configs) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");
        Objects.requireNonNull(configs, "configs must not be null");

        List<String> retainedTriggerIds = new ArrayList<>(configs.size());
        for (TriggerRecord config : configs) {
            Objects.requireNonNull(config, "config record must not be null");
            if (config.recordType() != TriggerRecordType.CONFIG) {
                throw new IllegalArgumentException("upsertConfigs only accepts CONFIG records");
            }
            if (!tenantId.equals(config.tenantId()) || !flowId.equals(config.flowId())) {
                throw new IllegalArgumentException("TriggerRecord tenantId/flowId must match target flow");
            }
            retainedTriggerIds.add(config.triggerId());
        }

        if (retainedTriggerIds.isEmpty()) {
            dsl.deleteFrom(TRIGGERS)
                .where(TRIGGERS.TENANT_ID.eq(tenantId))
                .and(TRIGGERS.FLOW_ID.eq(flowId))
                .and(TRIGGERS.RECORD_TYPE.eq(TriggerRecordType.CONFIG.name()))
                .execute();
            return;
        }

        dsl.deleteFrom(TRIGGERS)
            .where(TRIGGERS.TENANT_ID.eq(tenantId))
            .and(TRIGGERS.FLOW_ID.eq(flowId))
            .and(TRIGGERS.RECORD_TYPE.eq(TriggerRecordType.CONFIG.name()))
            .and(TRIGGERS.TRIGGER_ID.notIn(retainedTriggerIds))
            .execute();

        for (TriggerRecord config : configs) {
            TriggerEntry entry = TriggerEntry.from(config);
            InsertOnDuplicateSetMoreStep<TriggersRecord> upsert = dsl.insertInto(TRIGGERS)
                .set(entry.buildInsertMap())
                .onConflict(TRIGGERS.KEY)
                .doUpdate()
                .set(entry.buildUpdateMap());
            if (entry.temporalScheduleId == null) {
                upsert = upsert.set(TRIGGERS.TEMPORAL_SCHEDULE_ID, (String) null);
            }
            if (entry.lastTriggeredAt == null) {
                upsert = upsert.set(TRIGGERS.LAST_TRIGGERED_AT, (Long) null);
            }
            if (entry.windowExpireAt == null) {
                upsert = upsert.set(TRIGGERS.WINDOW_EXPIRE_AT, (Long) null);
            }
            upsert.execute();
        }
    }

    /**
     * 按企业、流程与触发器标识查询单条触发器配置记录（{@link TriggerRecordType#CONFIG}）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param triggerId 触发器标识；不能为 {@code null} 或空白
     * @return 对应的触发器配置记录；不存在时返回 {@link Optional#empty()}
     */
    public Optional<TriggerRecord> findConfig(String tenantId, String flowId, String triggerId) {
        return dslContextWrapper.transactionResult(
            configuration -> findConfig(DSL.using(configuration), tenantId, flowId, triggerId)
        );
    }

    /**
     * 复用调用方事务上下文查询单条触发器配置记录。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param triggerId 触发器标识；不能为 {@code null} 或空白
     * @return 对应的触发器配置记录；不存在时返回 {@link Optional#empty()}
     */
    public Optional<TriggerRecord> findConfig(DSLContext dsl, String tenantId, String flowId, String triggerId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");
        requireText(triggerId, "triggerId");

        String key = TriggerRecord.buildKey(
            tenantId,
            flowId,
            triggerId,
            TriggerRecordType.CONFIG,
            TriggerRecord.CONFIG_WINDOW_KEY
        );
        TriggerEntry entry = dsl.select(TRIGGERS.fields())
            .from(TRIGGERS)
            .where(TRIGGERS.KEY.eq(key))
            .and(TRIGGERS.TENANT_ID.eq(tenantId))
            .fetchOneInto(TriggerEntry.class);
        return entry == null ? Optional.empty() : Optional.of(entry.to());
    }

    /**
     * 查询指定企业与流程下全部 {@code CONFIG} 触发器记录（不过滤 {@code disabled} 状态），
     * 供 Cron 与指定日期同步消费端精准感知已禁用或待清理的触发器。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 按 {@code trigger_id ASC} 排列的全部配置记录不可变列表
     */
    public List<TriggerRecord> findAllConfigsByFlow(String tenantId, String flowId) {
        return dslContextWrapper.transactionResult(
            configuration -> findAllConfigsByFlow(DSL.using(configuration), tenantId, flowId)
        );
    }

    /**
     * 复用调用方事务上下文查询指定企业与流程下全部 {@code CONFIG} 触发器记录（不过滤 {@code disabled}）。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 按 {@code trigger_id ASC} 排列的全部配置记录不可变列表
     */
    public List<TriggerRecord> findAllConfigsByFlow(DSLContext dsl, String tenantId, String flowId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");

        List<TriggerEntry> entries = dsl.select(TRIGGERS.fields())
            .from(TRIGGERS)
            .where(TRIGGERS.TENANT_ID.eq(tenantId))
            .and(TRIGGERS.FLOW_ID.eq(flowId))
            .and(TRIGGERS.RECORD_TYPE.eq(TriggerRecordType.CONFIG.name()))
            .orderBy(TRIGGERS.TRIGGER_ID.asc())
            .fetchInto(TriggerEntry.class);
        List<TriggerRecord> result = new ArrayList<>(entries.size());
        for (TriggerEntry entry : entries) {
            result.add(entry.to());
        }
        return List.copyOf(result);
    }

    /**
     * 查询指定企业下所有未禁用的 {@code CONFIG} 触发器记录（强企业隔离，命中 {@code idx_triggers_config_active}）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @return 同企业已启用配置记录的不可变列表
     */
    public List<TriggerRecord> findEnabledConfigsByTenant(String tenantId) {
        return dslContextWrapper.transactionResult(
            configuration -> findEnabledConfigsByTenant(DSL.using(configuration), tenantId)
        );
    }

    /**
     * 复用调用方事务上下文查询指定企业下所有未禁用的 {@code CONFIG} 触发器记录。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @return 同企业已启用配置记录的不可变列表
     */
    public List<TriggerRecord> findEnabledConfigsByTenant(DSLContext dsl, String tenantId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");

        List<TriggerEntry> entries = dsl.select(TRIGGERS.fields())
            .from(TRIGGERS)
            .where(TRIGGERS.TENANT_ID.eq(tenantId))
            .and(TRIGGERS.RECORD_TYPE.eq(TriggerRecordType.CONFIG.name()))
            .and(TRIGGERS.DISABLED.isFalse())
            .orderBy(TRIGGERS.FLOW_ID.asc(), TRIGGERS.TRIGGER_ID.asc())
            .fetchInto(TriggerEntry.class);
        List<TriggerRecord> result = new ArrayList<>(entries.size());
        for (TriggerEntry entry : entries) {
            result.add(entry.to());
        }
        return List.copyOf(result);
    }

    /**
     * 在短事务内基于行级 {@code xmin::text} CAS 合并多上游汇聚窗口（最多重试 3 次，默认达标后封存该窗口直至过期）。
     *
     * @param incoming 待合并的窗口记录（必须为 {@link TriggerRecordType#WINDOW}）；不能为 {@code null}
     * @param satisfiedCheck 根据合并后载荷判断是否满足全部触发条件的谓词；不能为 {@code null}
     * @return 合并后的窗口匹配结果
     * @throws FlowConflictException 当连续 3 次行级 CAS 仍冲突时抛出
     */
    public WindowMergeResult mergeMultiConditionWindow(
        TriggerRecord incoming,
        Predicate<Map<String, Object>> satisfiedCheck
    ) {
        return mergeMultiConditionWindow(incoming, satisfiedCheck, false);
    }

    /**
     * 在短事务内基于行级 {@code xmin::text} CAS 合并多上游汇聚窗口（最多重试 3 次），支持过期自动重置及调用方控制达标后封存或清空重置。
     *
     * @param incoming 待合并的窗口记录（必须为 {@link TriggerRecordType#WINDOW}）；不能为 {@code null}
     * @param satisfiedCheck 根据合并后载荷判断是否满足全部上游与附加条件（如 {@code when}）的谓词；不能为 {@code null}
     * @param resetOnMatch 为 {@code true} 时在首次达标后清空持久化窗口载荷以供滑动窗口开启新一轮汇聚（返回的 {@code record} 保留达标瞬间完整载荷）；
     *                     为 {@code false} 时在首次达标后写入封存标记直至窗口过期
     * @return 合并后的窗口匹配结果
     * @throws FlowConflictException 当连续 3 次行级 CAS 仍冲突时抛出
     */
    public WindowMergeResult mergeMultiConditionWindow(
        TriggerRecord incoming,
        Predicate<Map<String, Object>> satisfiedCheck,
        boolean resetOnMatch
    ) {
        Objects.requireNonNull(incoming, "incoming must not be null");
        Objects.requireNonNull(satisfiedCheck, "satisfiedCheck must not be null");
        if (incoming.recordType() != TriggerRecordType.WINDOW) {
            throw new IllegalArgumentException("mergeMultiConditionWindow requires WINDOW recordType");
        }

        for (int attempt = 0; attempt < MAX_WINDOW_CAS_RETRIES; attempt++) {
            Optional<WindowMergeResult> result = dslContextWrapper.transactionResult(
                configuration -> tryMergeWindowOnce(DSL.using(configuration), incoming, satisfiedCheck, resetOnMatch)
            );
            if (result.isPresent()) {
                return result.get();
            }
        }
        throw FlowConflictException.casConflict(incoming.tenantId(), incoming.primaryKey());
    }

    /**
     * 复用调用方事务上下文执行行级 {@code xmin::text} CAS 多上游窗口合并（最多重试 3 次，默认达标后封存）。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param incoming 待合并的窗口记录（必须为 {@link TriggerRecordType#WINDOW}）；不能为 {@code null}
     * @param satisfiedCheck 根据合并后载荷判断是否满足全部上游条件的谓词；不能为 {@code null}
     * @return 合并后的窗口匹配结果
     * @throws FlowConflictException 当连续 3 次行级 CAS 仍冲突时抛出
     */
    public WindowMergeResult mergeMultiConditionWindow(
        DSLContext dsl,
        TriggerRecord incoming,
        Predicate<Map<String, Object>> satisfiedCheck
    ) {
        return mergeMultiConditionWindow(dsl, incoming, satisfiedCheck, false);
    }

    /**
     * 复用调用方事务上下文执行行级 {@code xmin::text} CAS 多上游窗口合并（最多重试 3 次），支持过期自动重置及达标后重置或封存控制。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param incoming 待合并的窗口记录（必须为 {@link TriggerRecordType#WINDOW}）；不能为 {@code null}
     * @param satisfiedCheck 根据合并后载荷判断是否满足全部上游与附加条件的谓词；不能为 {@code null}
     * @param resetOnMatch 为 {@code true} 时达标后清空持久化载荷并保留返回值中的达标快照；为 {@code false} 时封存窗口直至过期
     * @return 合并后的窗口匹配结果
     * @throws FlowConflictException 当连续 3 次行级 CAS 仍冲突时抛出
     */
    public WindowMergeResult mergeMultiConditionWindow(
        DSLContext dsl,
        TriggerRecord incoming,
        Predicate<Map<String, Object>> satisfiedCheck,
        boolean resetOnMatch
    ) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        Objects.requireNonNull(incoming, "incoming must not be null");
        Objects.requireNonNull(satisfiedCheck, "satisfiedCheck must not be null");
        if (incoming.recordType() != TriggerRecordType.WINDOW) {
            throw new IllegalArgumentException("mergeMultiConditionWindow requires WINDOW recordType");
        }

        for (int attempt = 0; attempt < MAX_WINDOW_CAS_RETRIES; attempt++) {
            Optional<WindowMergeResult> result = tryMergeWindowOnce(dsl, incoming, satisfiedCheck, resetOnMatch);
            if (result.isPresent()) {
                return result.get();
            }
        }
        throw FlowConflictException.casConflict(incoming.tenantId(), incoming.primaryKey());
    }

    /**
     * 清理所有已过期的多上游窗口记录（命中 {@code idx_triggers_window_expire} 部分索引）。
     *
     * @param nowMillis 当前 UTC 毫秒时间戳；早于或等于该时间点的窗口将被删除
     * @return 本次删除的过期窗口行数
     */
    public int deleteExpiredWindows(long nowMillis) {
        return dslContextWrapper.transactionResult(
            configuration -> deleteExpiredWindows(DSL.using(configuration), nowMillis)
        );
    }

    /**
     * 复用调用方事务上下文清理已过期的多上游窗口记录。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param nowMillis 当前 UTC 毫秒时间戳；{@code window_expire_at <= nowMillis} 的窗口将被删除
     * @return 本次删除的过期窗口行数
     */
    public int deleteExpiredWindows(DSLContext dsl, long nowMillis) {
        Objects.requireNonNull(dsl, "dsl must not be null");

        return dsl.deleteFrom(TRIGGERS)
            .where(TRIGGERS.RECORD_TYPE.eq(TriggerRecordType.WINDOW.name()))
            .and(TRIGGERS.WINDOW_EXPIRE_AT.isNotNull())
            .and(TRIGGERS.WINDOW_EXPIRE_AT.le(nowMillis))
            .execute();
    }

    /**
     * 执行单次窗口读取、过期重置校验、载荷合并与 {@code INSERT ON CONFLICT DO NOTHING} / {@code xmin::text} CAS 写入尝试。
     *
     * @param dsl 当前事务的 jOOQ 上下文
     * @param incoming 待合并窗口记录
     * @param satisfiedCheck 达标判断谓词
     * @param resetOnMatch 达标后是否清空持久化窗口载荷以供滑动窗口继续复用
     * @return 写入成功或已封存时返回匹配结果；发生并发冲突需要重试时返回 {@link Optional#empty()}
     */
    private Optional<WindowMergeResult> tryMergeWindowOnce(
        DSLContext dsl,
        TriggerRecord incoming,
        Predicate<Map<String, Object>> satisfiedCheck,
        boolean resetOnMatch
    ) {
        String key = incoming.primaryKey();
        TriggerEntry existingEntry = dsl.select(TRIGGERS.fields())
            .select(xminField().as(XMIN_ALIAS))
            .from(TRIGGERS)
            .where(TRIGGERS.KEY.eq(key))
            .and(TRIGGERS.TENANT_ID.eq(incoming.tenantId()))
            .fetchOneInto(TriggerEntry.class);

        long now = clock.nowMillis();
        if (existingEntry == null) {
            Map<String, Object> mergedPayload = new LinkedHashMap<>(incoming.statePayload());
            boolean satisfied = satisfiedCheck.test(Collections.unmodifiableMap(new LinkedHashMap<>(mergedPayload)));
            Long triggeredAt = satisfied ? Long.valueOf(now) : null;
            Map<String, Object> persistedPayload = buildPersistedPayload(mergedPayload, satisfied, resetOnMatch);

            TriggerRecord persistedRecord = TriggerRecord.from(
                incoming.tenantId(),
                incoming.flowId(),
                incoming.triggerId(),
                TriggerRecordType.WINDOW,
                incoming.windowKey(),
                null,
                false,
                triggeredAt,
                incoming.windowExpireAt(),
                persistedPayload,
                now
            );
            TriggerEntry toInsert = TriggerEntry.from(persistedRecord);
            int inserted = dsl.insertInto(TRIGGERS)
                .set(toInsert.buildInsertMap())
                .onConflict(TRIGGERS.KEY)
                .doNothing()
                .execute();
            if (inserted != 1) {
                return Optional.empty();
            }
            TriggerRecord returnedRecord = buildReturnedRecord(persistedRecord, mergedPayload, satisfied, resetOnMatch);
            return Optional.of(WindowMergeResult.from(satisfied, returnedRecord));
        }

        TriggerRecord existing = existingEntry.to();
        boolean expired = existing.windowExpireAt() != null && existing.windowExpireAt() <= now;
        if (!expired && Boolean.TRUE.equals(existing.statePayload().get(WINDOW_SATISFIED_KEY))) {
            return Optional.of(WindowMergeResult.from(false, existing));
        }

        Map<String, Object> mergedPayload = new LinkedHashMap<>();
        if (!expired) {
            mergedPayload.putAll(existing.statePayload());
            mergedPayload.remove(WINDOW_SATISFIED_KEY);
        }
        mergedPayload.putAll(incoming.statePayload());

        boolean satisfied = satisfiedCheck.test(Collections.unmodifiableMap(new LinkedHashMap<>(mergedPayload)));
        Long triggeredAt;
        if (satisfied) {
            triggeredAt = Long.valueOf(now);
        } else if (expired) {
            triggeredAt = null;
        } else {
            triggeredAt = existing.lastTriggeredAt();
        }
        Long resolvedExpireAt = resolveWindowExpireAt(existing.windowExpireAt(), incoming.windowExpireAt(), expired, resetOnMatch);
        Map<String, Object> persistedPayload = buildPersistedPayload(mergedPayload, satisfied, resetOnMatch);

        TriggerRecord persistedRecord = TriggerRecord.from(
            existing.tenantId(),
            existing.flowId(),
            existing.triggerId(),
            TriggerRecordType.WINDOW,
            existing.windowKey(),
            null,
            false,
            triggeredAt,
            resolvedExpireAt,
            persistedPayload,
            now
        );
        TriggerEntry toUpdate = TriggerEntry.from(persistedRecord);
        UpdateSetMoreStep<TriggersRecord> update = dsl.update(TRIGGERS)
            .set(toUpdate.buildUpdateMap());
        if (toUpdate.lastTriggeredAt == null) {
            update = update.set(TRIGGERS.LAST_TRIGGERED_AT, (Long) null);
        }
        if (toUpdate.windowExpireAt == null) {
            update = update.set(TRIGGERS.WINDOW_EXPIRE_AT, (Long) null);
        }
        int affected = update
            .where(TRIGGERS.KEY.eq(key))
            .and(TRIGGERS.TENANT_ID.eq(existing.tenantId()))
            .and(xminField().eq(existingEntry.getXmin()))
            .execute();
        if (affected != 1) {
            return Optional.empty();
        }
        TriggerRecord returnedRecord = buildReturnedRecord(persistedRecord, mergedPayload, satisfied, resetOnMatch);
        return Optional.of(WindowMergeResult.from(satisfied, returnedRecord));
    }

    /**
     * 根据是否达标及是否启用达标重置，构建写入数据库的窗口载荷。
     *
     * @param mergedPayload 本次合并后的载荷快照
     * @param satisfied 是否满足全部触发条件
     * @param resetOnMatch 达标后是否清空窗口载荷
     * @return 写入 {@code triggers.value} 的载荷映射
     */
    private static Map<String, Object> buildPersistedPayload(
        Map<String, Object> mergedPayload,
        boolean satisfied,
        boolean resetOnMatch
    ) {
        if (!satisfied) {
            return mergedPayload;
        }
        if (resetOnMatch) {
            return Collections.emptyMap();
        }
        Map<String, Object> sealed = new LinkedHashMap<>(mergedPayload);
        sealed.put(WINDOW_SATISFIED_KEY, true);
        return sealed;
    }

    /**
     * 构造返回给调用方的窗口记录：当滑窗达标并清空落库载荷时，返回记录仍保留达标瞬间的完整合并载荷。
     *
     * @param persistedRecord 已持久化的窗口记录
     * @param mergedPayload 达标瞬间的完整合并载荷
     * @param satisfied 是否首次达标
     * @param resetOnMatch 是否启用达标重置
     * @return 返回给调用方的 {@link TriggerRecord}
     */
    private static TriggerRecord buildReturnedRecord(
        TriggerRecord persistedRecord,
        Map<String, Object> mergedPayload,
        boolean satisfied,
        boolean resetOnMatch
    ) {
        if (satisfied && resetOnMatch) {
            return TriggerRecord.from(
                persistedRecord.tenantId(),
                persistedRecord.flowId(),
                persistedRecord.triggerId(),
                persistedRecord.recordType(),
                persistedRecord.windowKey(),
                persistedRecord.temporalScheduleId(),
                persistedRecord.disabled(),
                persistedRecord.lastTriggeredAt(),
                persistedRecord.windowExpireAt(),
                mergedPayload,
                persistedRecord.updatedAt()
            );
        }
        return persistedRecord;
    }

    /**
     * 计算本次窗口更新后的过期时间：过期重置或滑动窗口按最新截止时间推进，未过期固定窗口保留已有截止时间。
     *
     * @param existingExpireAt 原窗口过期 UTC 毫秒值；允许为 {@code null}
     * @param incomingExpireAt 新请求建议过期 UTC 毫秒值；允许为 {@code null}
     * @param expired 原窗口是否已过期
     * @param slidingMode 是否为滑动窗口重置模式
     * @return 更新后的过期 UTC 毫秒值；允许为 {@code null}
     */
    private static Long resolveWindowExpireAt(
        Long existingExpireAt,
        Long incomingExpireAt,
        boolean expired,
        boolean slidingMode
    ) {
        if (expired || existingExpireAt == null) {
            return incomingExpireAt;
        }
        if (incomingExpireAt == null) {
            return existingExpireAt;
        }
        if (slidingMode) {
            return Math.max(existingExpireAt, incomingExpireAt);
        }
        return existingExpireAt;
    }

    /**
     * 返回 PostgreSQL 系统隐藏列 {@code xmin::text} 字段表达式。
     *
     * @return {@code xmin::text} 字段
     */
    private static Field<String> xminField() {
        return DSL.field("xmin::text", String.class);
    }

    /**
     * 校验字符串参数非空且非空白。
     *
     * @param value 待校验值
     * @param fieldName 参数名
     * @return 原始字符串
     * @throws IllegalArgumentException 当参数为空或空白时抛出
     */
    private static String requireText(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value;
    }

    /**
     * 多上游汇聚窗口合并结果，明确指示本次写入是否首次达成触发条件。
     *
     * @param matched 本次合并是否首次满足全部上游条件并应派发下游实例
     * @param record 合并完成后的窗口记录（滑窗达标重置时保留达标瞬间的完整合并载荷）；不能为 {@code null}
     */
    public record WindowMergeResult(boolean matched, TriggerRecord record) {
        /**
         * 紧凑构造方法，校验窗口记录非空。
         *
         * @param matched 是否首次达标
         * @param record 最新窗口记录；不能为 {@code null}
         * @throws NullPointerException 当 {@code record} 为 {@code null} 时抛出
         */
        public WindowMergeResult {
            Objects.requireNonNull(record, "record must not be null");
        }

        /**
         * 创建窗口合并结果实例。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
         *
         * @param matched 是否首次达标
         * @param record 最新窗口记录；不能为 {@code null}
         * @return 不可变的 {@link WindowMergeResult} 实例
         */
        public static WindowMergeResult from(boolean matched, TriggerRecord record) {
            return new WindowMergeResult(matched, record);
        }
    }
}
