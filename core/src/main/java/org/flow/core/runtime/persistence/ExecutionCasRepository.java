package org.flow.core.runtime.persistence;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.flow.core.models.flows.State;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionKind;
import org.flow.core.runtime.model.ExecutionSummary;
import org.flow.core.runtime.model.Snapshot;
import org.flow.core.runtime.persistence.codec.JsonMapCodec;
import org.flow.core.runtime.persistence.entries.ExecutionEntry;
import org.flow.gen.flow.records.ExecutionsRecord;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.Record;
import org.jooq.Record1;
import org.jooq.Result;
import org.jooq.UpdateSetMoreStep;
import org.jooq.impl.DSL;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import static org.flow.gen.flow.Tables.EXECUTIONS;

/**
 * {@code executions} 表纯 CAS 仓储实现，基于 PostgreSQL 隐藏列 {@code xmin::text}、
 * 事务顾问锁 {@code pg_advisory_xact_lock} 与部分索引提供无行锁并发控制与窄列查询能力。
 */
@Singleton
@FlowDatasourceEnabled
public class ExecutionCasRepository {
    private static final String XMIN_ALIAS = "xmin";

    private JooqDSLContextWrapper dslContextWrapper;

    /**
     * 使用 Flow 数据源事务包装器构造执行实例 CAS 仓储。
     *
     * @param dslContextWrapper PostgreSQL jOOQ 事务包装器；不能为 {@code null}
     * @throws NullPointerException 当 {@code dslContextWrapper} 为 {@code null} 时抛出
     */
    @Inject
    public ExecutionCasRepository(JooqDSLContextWrapper dslContextWrapper) {
        this.dslContextWrapper = Objects.requireNonNull(dslContextWrapper, "dslContextWrapper must not be null");
    }

    /**
     * 在只读事务内按单条 SQL 加载执行实例全列及 PostgreSQL 隐藏列 {@code xmin::text}。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 包装了领域对象与 {@link Snapshot} 的信封；记录不存在或已删除时返回 {@link Optional#empty()}
     */
    public Optional<ExecutionEnvelope> loadEnvelope(String tenantId, String executionId) {
        return dslContextWrapper.transactionResult(
            configuration -> loadEnvelope(DSL.using(configuration), tenantId, executionId)
        );
    }

    /**
     * 复用调用方事务上下文按单条 SQL 加载执行实例全列及 {@code xmin::text} 并发凭据。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 包装了领域对象与 {@link Snapshot} 的信封；不存在或已删除时返回 {@link Optional#empty()}
     */
    public Optional<ExecutionEnvelope> loadEnvelope(DSLContext dsl, String tenantId, String executionId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(executionId, "executionId");

        String key = ExecutionEnvelope.buildKey(tenantId, executionId);
        ExecutionEntry entry = dsl.select(EXECUTIONS.fields())
            .select(xminField().as(XMIN_ALIAS))
            .from(EXECUTIONS)
            .where(EXECUTIONS.KEY.eq(key))
            .and(EXECUTIONS.TENANT_ID.eq(tenantId))
            .and(EXECUTIONS.DELETED.isFalse())
            .fetchOneInto(ExecutionEntry.class);
        return entry == null ? Optional.empty() : Optional.of(entry.to());
    }

    /**
     * 复用调用方事务上下文尝试插入新执行实例（主键 {@code tenantId_executionId}）；
     * 若同企业主键已存在则静默忽略并返回 {@code false}，供上层区分自定义编号冲突与定时幂等。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param envelope 待写入的执行实例信封；不能为 {@code null}
     * @return 插入成功返回 {@code true}；主键已存在发生冲突返回 {@code false}
     */
    public boolean insertIfAbsent(DSLContext dsl, ExecutionEnvelope envelope) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        Objects.requireNonNull(envelope, "envelope must not be null");

        ExecutionEntry entry = ExecutionEntry.from(envelope);
        int affected = dsl.insertInto(EXECUTIONS)
            .set(entry.buildInsertMap())
            .onConflict(EXECUTIONS.KEY)
            .doNothing()
            .execute();
        return affected == 1;
    }

    /**
     * 复用调用方事务上下文按 {@code WHERE key = ? AND tenant_id = ? AND xmin::text = ? RETURNING xmin::text}
     * 执行无锁 CAS 更新，并对可空列显式置 {@code NULL}。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param envelope 待写回的最新执行实例信封；不能为 {@code null}
     * @param expected 调用方读取时的旧并发凭据；不能为 {@code null}
     * @return CAS 命中时返回数据库生成的新 {@link Snapshot}；发生并发写冲突或行不存在时返回 {@link Optional#empty()}
     */
    public Optional<Snapshot> compareAndSwap(DSLContext dsl, ExecutionEnvelope envelope, Snapshot expected) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        Objects.requireNonNull(envelope, "envelope must not be null");
        Objects.requireNonNull(expected, "expected snapshot must not be null");

        ExecutionEntry entry = ExecutionEntry.from(envelope);
        UpdateSetMoreStep<ExecutionsRecord> update = dsl.update(EXECUTIONS)
            .set(entry.buildUpdateMap());
        if (entry.parentExecutionId == null) {
            update = update.set(EXECUTIONS.PARENT_EXECUTION_ID, (String) null);
        }
        if (entry.originalExecutionId == null) {
            update = update.set(EXECUTIONS.ORIGINAL_EXECUTION_ID, (String) null);
        }
        if (entry.parentTaskRunId == null) {
            update = update.set(EXECUTIONS.PARENT_TASK_RUN_ID, (String) null);
        }
        if (entry.queuedSeq == null) {
            update = update.set(EXECUTIONS.QUEUED_SEQ, (Long) null);
        }
        if (entry.outputs == null) {
            update = update.set(EXECUTIONS.OUTPUTS, (JSONB) null);
        }
        if (entry.endDate == null) {
            update = update.set(EXECUTIONS.END_DATE, (Long) null);
        }

        Record1<String> result = update
            .where(EXECUTIONS.KEY.eq(entry.key))
            .and(EXECUTIONS.TENANT_ID.eq(entry.tenantId))
            .and(xminField().eq(expected.xmin()))
            .returningResult(xminField())
            .fetchOne();
        if (result == null || result.value1() == null || result.value1().isBlank()) {
            return Optional.empty();
        }
        return Optional.of(Snapshot.from(result.value1()));
    }

    /**
     * 在当前事务内获取按 {@code tenantId:flowId} 哈希的 PostgreSQL 事务级顾问锁，
     * 用于串行化流程级并发配额的占槽与终态出队，事务提交或回滚时自动释放。
     *
     * @param dsl 调用方传入的 jOOQ 上下文（必须位于事务中）；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     */
    public void lockFlowConcurrency(DSLContext dsl, String tenantId, String flowId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");

        dsl.execute("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", tenantId + ":" + flowId);
    }

    /**
     * 统计指定企业与流程当前处于活跃占槽状态的实例数（命中 {@code idx_executions_active_for_flow} 部分索引）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 活跃占槽实例总数（包含 {@code CREATED}/{@code RUNNING}/{@code PAUSED}/{@code RESTARTED}/{@code RETRYING}/{@code KILLING}）
     */
    public int countActiveForFlow(String tenantId, String flowId) {
        return dslContextWrapper.transactionResult(
            configuration -> countActiveForFlow(DSL.using(configuration), tenantId, flowId)
        );
    }

    /**
     * 复用调用方事务上下文统计指定企业与流程的活跃占槽实例数（命中 {@code idx_executions_active_for_flow}）。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 活跃占槽实例总数
     */
    public int countActiveForFlow(DSLContext dsl, String tenantId, String flowId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");

        Integer count = dsl.selectCount()
            .from(EXECUTIONS)
            .where(EXECUTIONS.TENANT_ID.eq(tenantId))
            .and(EXECUTIONS.FLOW_ID.eq(flowId))
            .and(EXECUTIONS.DELETED.isFalse())
            .and(EXECUTIONS.STATE_CURRENT.in(activeStates()))
            .fetchOne(0, Integer.class);
        return count == null ? 0 : count;
    }

    /**
     * 在持有流程并发顾问锁的事务内计算下一个单调递增的排队序号 {@code queued_seq}。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 下一个正整数排队序号（队列为空时返回 {@code 1L}）
     */
    public long allocateNextQueuedSeq(DSLContext dsl, String tenantId, String flowId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");

        Long currentMax = dsl.select(DSL.max(EXECUTIONS.QUEUED_SEQ))
            .from(EXECUTIONS)
            .where(EXECUTIONS.TENANT_ID.eq(tenantId))
            .and(EXECUTIONS.FLOW_ID.eq(flowId))
            .and(EXECUTIONS.DELETED.isFalse())
            .and(EXECUTIONS.STATE_CURRENT.eq(State.Type.QUEUED.name()))
            .fetchOne(0, Long.class);
        return currentMax == null ? 1L : currentMax + 1L;
    }

    /**
     * 复用调用方事务上下文按 {@code queued_seq ASC} 读取指定流程最早排队的队头实例（含 {@code xmin::text}），
     * 命中 {@code idx_executions_queued_for_flow} 部分索引。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 队头排队实例信封；当前无排队实例时返回 {@link Optional#empty()}
     */
    public Optional<ExecutionEnvelope> pollOldestQueued(DSLContext dsl, String tenantId, String flowId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");

        ExecutionEntry entry = dsl.select(EXECUTIONS.fields())
            .select(xminField().as(XMIN_ALIAS))
            .from(EXECUTIONS)
            .where(EXECUTIONS.TENANT_ID.eq(tenantId))
            .and(EXECUTIONS.FLOW_ID.eq(flowId))
            .and(EXECUTIONS.DELETED.isFalse())
            .and(EXECUTIONS.STATE_CURRENT.eq(State.Type.QUEUED.name()))
            .orderBy(EXECUTIONS.QUEUED_SEQ.asc().nullsLast())
            .limit(1)
            .fetchOneInto(ExecutionEntry.class);
        return entry == null ? Optional.empty() : Optional.of(entry.to());
    }

    /**
     * 查询指定父执行实例下尚未进入终态的子执行编号列表（命中 {@code idx_executions_parent}）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param parentExecutionId 父执行实例编号；不能为 {@code null} 或空白
     * @return 未终态子执行编号列表；无未终态子执行时返回空列表
     */
    public List<String> findOpenChildren(String tenantId, String parentExecutionId) {
        return dslContextWrapper.transactionResult(
            configuration -> findOpenChildren(DSL.using(configuration), tenantId, parentExecutionId)
        );
    }

    /**
     * 复用调用方事务上下文查询指定父执行实例下尚未进入终态的子执行编号列表。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param parentExecutionId 父执行实例编号；不能为 {@code null} 或空白
     * @return 未终态子执行编号列表
     */
    public List<String> findOpenChildren(DSLContext dsl, String tenantId, String parentExecutionId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(parentExecutionId, "parentExecutionId");

        List<String> ids = dsl.select(EXECUTIONS.ID)
            .from(EXECUTIONS)
            .where(EXECUTIONS.TENANT_ID.eq(tenantId))
            .and(EXECUTIONS.PARENT_EXECUTION_ID.eq(parentExecutionId))
            .and(EXECUTIONS.DELETED.isFalse())
            .and(EXECUTIONS.STATE_CURRENT.notIn(terminalStates()))
            .fetch(EXECUTIONS.ID);
        return List.copyOf(ids);
    }

    /**
     * 扫描超过阈值仍存在未销账 {@code pending_actions} 的执行实例信封（命中空部分索引 {@code idx_executions_pending_actions}）。
     *
     * @param updatedBeforeMillis 更新时间早于此 UTC 毫秒时间戳的记录将被捞出
     * @param limit 单次最大返回条数；必须大于 0
     * @return 按 {@code updated_at ASC} 排序的待恢复执行信封列表
     */
    public List<ExecutionEnvelope> findStalePendingActions(long updatedBeforeMillis, int limit) {
        return dslContextWrapper.transactionResult(
            configuration -> findStalePendingActions(DSL.using(configuration), updatedBeforeMillis, limit)
        );
    }

    /**
     * 复用调用方事务上下文扫描滞留未销账 {@code pending_actions} 的执行实例信封。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param updatedBeforeMillis 更新时间早于此 UTC 毫秒时间戳的记录将被捞出
     * @param limit 单次最大返回条数；必须大于 0
     * @return 待恢复执行信封列表
     */
    public List<ExecutionEnvelope> findStalePendingActions(DSLContext dsl, long updatedBeforeMillis, int limit) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be > 0");
        }

        List<ExecutionEntry> entries = dsl.select(EXECUTIONS.fields())
            .select(xminField().as(XMIN_ALIAS))
            .from(EXECUTIONS)
            .where(DSL.condition("{0} <> '{}'::jsonb", EXECUTIONS.PENDING_ACTIONS))
            .and(EXECUTIONS.UPDATED_AT.lt(updatedBeforeMillis))
            .and(EXECUTIONS.DELETED.isFalse())
            .orderBy(EXECUTIONS.UPDATED_AT.asc())
            .limit(limit)
            .fetchInto(ExecutionEntry.class);
        List<ExecutionEnvelope> result = new ArrayList<>(entries.size());
        for (ExecutionEntry entry : entries) {
            result.add(entry.to());
        }
        return List.copyOf(result);
    }

    /**
     * 按企业与流程分页查询执行实例窄列列表（按 {@code start_date DESC} 排序，绝不查询 {@code outputs} 与 {@code value} 列）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param offset 偏移量；必须大于等于 0
     * @param limit 返回条数上限；必须大于 0
     * @return 窄列投影列表；无记录时返回空列表
     */
    public List<ExecutionSummary> findByFlowId(String tenantId, String flowId, int offset, int limit) {
        return dslContextWrapper.transactionResult(
            configuration -> findByFlowId(DSL.using(configuration), tenantId, flowId, offset, limit)
        );
    }

    /**
     * 复用调用方事务上下文按企业与流程分页查询窄列执行列表（绝不读取 {@code outputs} 与大 {@code value} 列）。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param offset 偏移量；必须大于等于 0
     * @param limit 返回条数上限；必须大于 0
     * @return 窄列投影列表
     */
    public List<ExecutionSummary> findByFlowId(DSLContext dsl, String tenantId, String flowId, int offset, int limit) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be >= 0");
        }
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be > 0");
        }

        Result<? extends Record> rows = dsl.select(
                EXECUTIONS.TENANT_ID,
                EXECUTIONS.ID,
                EXECUTIONS.FLOW_ID,
                EXECUTIONS.FLOW_REVISION,
                EXECUTIONS.KIND,
                EXECUTIONS.STATE_CURRENT,
                EXECUTIONS.PARENT_EXECUTION_ID,
                EXECUTIONS.ORIGINAL_EXECUTION_ID,
                EXECUTIONS.PARENT_TASK_RUN_ID,
                EXECUTIONS.QUEUED_SEQ,
                EXECUTIONS.AWAITING_CALLER,
                EXECUTIONS.START_DATE,
                EXECUTIONS.END_DATE,
                EXECUTIONS.UPDATED_AT,
                EXECUTIONS.DELETED
            )
            .from(EXECUTIONS)
            .where(EXECUTIONS.TENANT_ID.eq(tenantId))
            .and(EXECUTIONS.FLOW_ID.eq(flowId))
            .and(EXECUTIONS.DELETED.isFalse())
            .orderBy(EXECUTIONS.START_DATE.desc(), EXECUTIONS.ID.desc())
            .limit(limit)
            .offset(offset)
            .fetch();
        List<ExecutionSummary> summaries = new ArrayList<>(rows.size());
        for (Record row : rows) {
            summaries.add(
                ExecutionSummary.from(
                    row.get(EXECUTIONS.TENANT_ID),
                    row.get(EXECUTIONS.ID),
                    row.get(EXECUTIONS.FLOW_ID),
                    row.get(EXECUTIONS.FLOW_REVISION),
                    ExecutionKind.fromValue(row.get(EXECUTIONS.KIND)),
                    State.Type.valueOf(row.get(EXECUTIONS.STATE_CURRENT)),
                    row.get(EXECUTIONS.PARENT_EXECUTION_ID),
                    row.get(EXECUTIONS.ORIGINAL_EXECUTION_ID),
                    row.get(EXECUTIONS.PARENT_TASK_RUN_ID),
                    row.get(EXECUTIONS.QUEUED_SEQ),
                    Boolean.TRUE.equals(row.get(EXECUTIONS.AWAITING_CALLER)),
                    row.get(EXECUTIONS.START_DATE),
                    row.get(EXECUTIONS.END_DATE),
                    row.get(EXECUTIONS.UPDATED_AT),
                    Boolean.TRUE.equals(row.get(EXECUTIONS.DELETED))
                )
            );
        }
        return List.copyOf(summaries);
    }

    /**
     * 仅读取指定执行实例的流程级 {@code outputs} 列，避免加载其余大 JSONB 列。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 实例存在时返回输出映射（{@code outputs} 列为 {@code NULL} 时返回空映射）；实例不存在或已删除时返回 {@link Optional#empty()}
     */
    public Optional<Map<String, Object>> getOutputs(String tenantId, String executionId) {
        return dslContextWrapper.transactionResult(
            configuration -> getOutputs(DSL.using(configuration), tenantId, executionId)
        );
    }

    /**
     * 复用调用方事务上下文仅查询指定执行实例的 {@code outputs} 列。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 实例存在时返回输出映射；实例不存在或已删除时返回 {@link Optional#empty()}
     */
    public Optional<Map<String, Object>> getOutputs(DSLContext dsl, String tenantId, String executionId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(executionId, "executionId");

        String key = ExecutionEnvelope.buildKey(tenantId, executionId);
        Record1<JSONB> row = dsl.select(EXECUTIONS.OUTPUTS)
            .from(EXECUTIONS)
            .where(EXECUTIONS.KEY.eq(key))
            .and(EXECUTIONS.TENANT_ID.eq(tenantId))
            .and(EXECUTIONS.DELETED.isFalse())
            .fetchOne();
        if (row == null) {
            return Optional.empty();
        }
        return Optional.of(JsonMapCodec.decode(row.value1()));
    }

    /**
     * 返回 PostgreSQL 系统隐藏列 {@code xmin::text} 的 jOOQ 字段表达式。
     *
     * @return {@code xmin::text} 文本字段
     */
    private static Field<String> xminField() {
        return DSL.field("xmin::text", String.class);
    }

    /**
     * 返回与 {@code idx_executions_active_for_flow} 部分索引完全对齐的活跃状态集合。
     *
     * @return 活跃态状态名称不可变列表
     */
    private static List<String> activeStates() {
        return List.of(
            State.Type.CREATED.name(),
            State.Type.RUNNING.name(),
            State.Type.PAUSED.name(),
            State.Type.RESTARTED.name(),
            State.Type.RETRYING.name(),
            State.Type.KILLING.name()
        );
    }

    /**
     * 返回执行实例终态集合，用于筛选尚未终结的子执行实例。
     *
     * @return 终态名称不可变列表
     */
    private static List<String> terminalStates() {
        return List.of(
            State.Type.SUCCESS.name(),
            State.Type.WARNING.name(),
            State.Type.FAILED.name(),
            State.Type.KILLED.name(),
            State.Type.CANCELLED.name(),
            State.Type.RETRIED.name(),
            State.Type.SKIPPED.name(),
            State.Type.RESUBMITTED.name()
        );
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
}
