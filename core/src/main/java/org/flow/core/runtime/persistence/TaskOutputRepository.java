package org.flow.core.runtime.persistence;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.flow.core.runtime.model.TaskOutputReceipt;
import org.flow.core.runtime.persistence.entries.TaskOutputEntry;
import org.flow.gen.flow.records.TaskOutputsRecord;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.InsertOnDuplicateSetMoreStep;
import org.jooq.impl.DSL;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import static org.flow.gen.flow.Tables.TASK_OUTPUTS;

/**
 * {@code task_outputs} 表仓储实现，提供按 {@code (tenantId, taskRunId, attempt)} 维度的幂等产出回执读写、
 * 按步骤精准取最新尝试产出与整实例轨迹批量查询能力。
 */
@Singleton
@FlowDatasourceEnabled
public class TaskOutputRepository {
    private JooqDSLContextWrapper dslContextWrapper;

    /**
     * 使用 Flow 数据源事务包装器构造节点产出回执仓储。
     *
     * @param dslContextWrapper PostgreSQL jOOQ 事务包装器；不能为 {@code null}
     * @throws NullPointerException 当 {@code dslContextWrapper} 为 {@code null} 时抛出
     */
    @Inject
    public TaskOutputRepository(JooqDSLContextWrapper dslContextWrapper) {
        this.dslContextWrapper = Objects.requireNonNull(dslContextWrapper, "dslContextWrapper must not be null");
    }

    /**
     * 按企业、步骤运行记录标识与尝试序号精确查询回执，用于在任务重投时幂等复用已固化结果且避免误短路重试。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param attempt 尝试序号（从 1 开始）；必须大于等于 1
     * @return 对应的尝试回执；不存在时返回 {@link Optional#empty()}
     */
    public Optional<TaskOutputReceipt> findReceipt(String tenantId, String taskRunId, int attempt) {
        return dslContextWrapper.transactionResult(
            configuration -> findReceipt(DSL.using(configuration), tenantId, taskRunId, attempt)
        );
    }

    /**
     * 复用调用方事务上下文按 {@code (tenantId, taskRunId, attempt)} 查询尝试回执。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param taskRunId 步骤运行记录标识；不能为 {@code null} 或空白
     * @param attempt 尝试序号；必须大于等于 1
     * @return 对应的尝试回执；不存在时返回 {@link Optional#empty()}
     */
    public Optional<TaskOutputReceipt> findReceipt(DSLContext dsl, String tenantId, String taskRunId, int attempt) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(taskRunId, "taskRunId");
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt must be >= 1");
        }

        String key = TaskOutputReceipt.buildKey(tenantId, taskRunId, attempt);
        TaskOutputEntry entry = dsl.select(TASK_OUTPUTS.fields())
            .from(TASK_OUTPUTS)
            .where(TASK_OUTPUTS.KEY.eq(key))
            .and(TASK_OUTPUTS.TENANT_ID.eq(tenantId))
            .fetchOneInto(TaskOutputEntry.class);
        return entry == null ? Optional.empty() : Optional.of(entry.to());
    }

    /**
     * 在独立事务内幂等写入或覆盖单次尝试回执（{@code ON CONFLICT (key) DO UPDATE}）。
     *
     * @param receipt 待写入的节点尝试回执；不能为 {@code null}
     */
    public void upsertReceipt(TaskOutputReceipt receipt) {
        dslContextWrapper.transaction(configuration -> upsertReceipt(DSL.using(configuration), receipt));
    }

    /**
     * 复用调用方事务上下文执行 {@code ON CONFLICT (key) DO UPDATE} 幂等写入单次尝试回执，
     * 并在 {@code value} 或 {@code errorMessage} 为空时显式置 {@code NULL}。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param receipt 待写入的节点尝试回执；不能为 {@code null}
     */
    public void upsertReceipt(DSLContext dsl, TaskOutputReceipt receipt) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        Objects.requireNonNull(receipt, "receipt must not be null");

        TaskOutputEntry entry = TaskOutputEntry.from(receipt);
        InsertOnDuplicateSetMoreStep<TaskOutputsRecord> upsert = dsl.insertInto(TASK_OUTPUTS)
            .set(entry.buildInsertMap())
            .onConflict(TASK_OUTPUTS.KEY)
            .doUpdate()
            .set(entry.buildUpdateMap());
        if (entry.value == null) {
            upsert = upsert.set(TASK_OUTPUTS.VALUE, (JSONB) null);
        }
        if (entry.errorMessage == null) {
            upsert = upsert.set(TASK_OUTPUTS.ERROR_MESSAGE, (String) null);
        }
        upsert.execute();
    }

    /**
     * 使用 PostgreSQL {@code DISTINCT ON (task_id)} 按步骤集合精准读取每个步骤最大 {@code attempt} 的最新产出。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskIds 需要查询的步骤标识集合；为空时直接返回空映射，不访问数据库
     * @return 以 {@code taskId} 为键、最新尝试回执为值的不可变映射
     */
    public Map<String, TaskOutputReceipt> findLatestByTaskIds(String tenantId, String executionId, Set<String> taskIds) {
        if (taskIds == null || taskIds.isEmpty()) {
            return Collections.emptyMap();
        }
        return dslContextWrapper.transactionResult(
            configuration -> findLatestByTaskIds(DSL.using(configuration), tenantId, executionId, taskIds)
        );
    }

    /**
     * 复用调用方事务上下文按步骤集合精准读取每个步骤最新 {@code attempt} 的产出回执
     * （命中 {@code idx_task_outputs_exec_task_attempt}）。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @param taskIds 步骤标识集合；为空时直接返回空映射
     * @return 以 {@code taskId} 为键、最新尝试回执为值的不可变映射
     */
    public Map<String, TaskOutputReceipt> findLatestByTaskIds(
        DSLContext dsl,
        String tenantId,
        String executionId,
        Set<String> taskIds
    ) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(executionId, "executionId");
        if (taskIds == null || taskIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<TaskOutputEntry> entries = dsl.select(TASK_OUTPUTS.fields())
            .distinctOn(TASK_OUTPUTS.TASK_ID)
            .from(TASK_OUTPUTS)
            .where(TASK_OUTPUTS.TENANT_ID.eq(tenantId))
            .and(TASK_OUTPUTS.EXECUTION_ID.eq(executionId))
            .and(TASK_OUTPUTS.TASK_ID.in(taskIds))
            .orderBy(TASK_OUTPUTS.TASK_ID.asc(), TASK_OUTPUTS.ATTEMPT.desc(), TASK_OUTPUTS.CREATED_AT.desc())
            .fetchInto(TaskOutputEntry.class);
        Map<String, TaskOutputReceipt> result = new LinkedHashMap<>(entries.size());
        for (TaskOutputEntry entry : entries) {
            TaskOutputReceipt receipt = entry.to();
            result.put(receipt.taskId(), receipt);
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * 按单条 SQL 批量读取指定执行实例的全部节点尝试回执，供轨迹查询避免 N+1 查询。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 按创建时间与尝试序号升序排列的不可变回执列表
     */
    public List<TaskOutputReceipt> findByExecutionId(String tenantId, String executionId) {
        return dslContextWrapper.transactionResult(
            configuration -> findByExecutionId(DSL.using(configuration), tenantId, executionId)
        );
    }

    /**
     * 复用调用方事务上下文批量读取指定执行实例的全部节点尝试回执（命中 {@code idx_task_outputs_exec}）。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param executionId 执行实例编号；不能为 {@code null} 或空白
     * @return 按创建时间与尝试序号升序排列的不可变回执列表
     */
    public List<TaskOutputReceipt> findByExecutionId(DSLContext dsl, String tenantId, String executionId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(executionId, "executionId");

        List<TaskOutputEntry> entries = dsl.select(TASK_OUTPUTS.fields())
            .from(TASK_OUTPUTS)
            .where(TASK_OUTPUTS.TENANT_ID.eq(tenantId))
            .and(TASK_OUTPUTS.EXECUTION_ID.eq(executionId))
            .orderBy(TASK_OUTPUTS.CREATED_AT.asc(), TASK_OUTPUTS.ATTEMPT.asc())
            .fetchInto(TaskOutputEntry.class);
        List<TaskOutputReceipt> result = new ArrayList<>(entries.size());
        for (TaskOutputEntry entry : entries) {
            result.add(entry.to());
        }
        return List.copyOf(result);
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
