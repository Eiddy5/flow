package org.flow.core.jdbc.postgres;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.InsertOnDuplicateSetMoreStep;
import org.jooq.Record;
import org.jooq.RecordMapper;
import org.jooq.Result;
import org.jooq.SelectConditionStep;
import org.jooq.Table;
import org.jooq.impl.DSL;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.flows.FlowInterface;
import org.flow.core.models.flows.State;
import org.flow.core.models.triggers.multipleflows.MultipleConditionWindow;
import org.flow.core.repositories.ArrayListTotal;
import org.flow.core.runners.ExecutionDelay;
import org.flow.core.scheduler.model.TriggerState;
import org.flow.core.server.ServerInstance;
import org.flow.core.server.ServiceInstance;
import org.flow.gen.flow.tables.ExecutionsTable;
import org.flow.gen.flow.tables.ExecutordelayedTable;
import org.flow.gen.flow.tables.FlowsTable;
import org.flow.gen.flow.tables.MultipleconditionsTable;
import org.flow.gen.flow.tables.ServiceInstanceTable;
import org.flow.gen.flow.tables.TriggersTable;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JdbcJsonbUtils;
import org.flow.jdbc.JdbcTableConfig;
import org.flow.jdbc.JooqDSLContextWrapper;

import io.micronaut.context.annotation.EachBean;
import io.micronaut.context.annotation.Parameter;
import io.micronaut.data.model.Pageable;
import jakarta.annotation.Nullable;
import jakarta.inject.Inject;
import lombok.SneakyThrows;

@FlowDatasourceEnabled
@EachBean(JdbcTableConfig.class)
public class PostgresRepository<T> extends org.flow.core.jdbc.AbstractJdbcRepository<T> {
    private static Pattern NON_ALPHANUMERIC = Pattern.compile("[^a-zA-Z0-9]+");

    @Inject
    public PostgresRepository(@Parameter JdbcTableConfig jdbcTableConfig,
        JooqDSLContextWrapper dslContextWrapper) {
        super(jdbcTableConfig, dslContextWrapper);
    }

    /**
     * 使用 PostgreSQL 内置 {@code to_tsquery} 构造前缀全文匹配条件，不依赖自定义数据库函数。
     *
     * @param fields 参与匹配的目标 {@code tsvector} 字段列表，只允许包含一个字段
     * @param query 原始查询文本；为 {@code null} 或 {@code "*"} 时返回无条件
     * @return 全文检索条件；查询文本无可分词字符时匹配空 {@code tsquery}
     * @throws IllegalArgumentException 当 {@code fields} 包含多于一个字段时抛出
     */
    @Override
    public Condition fullTextCondition(List<? extends Field<?>> fields, String query) {
        if (query == null || query.equals("*")) {
            return DSL.noCondition();
        }

        if (fields.size() > 1) {
            throw new IllegalArgumentException("Invalid fullTextCondition" + fields);
        }

        return DSL.condition("{0} @@ to_tsquery('simple', {1})", fields.getFirst(), DSL.val(fullTextQuery(query)));
    }

    /**
     * 构造写入 PostgreSQL 的字段映射，除 JSONB 主载荷外同步填充实体对应的普通时间、时长和全文索引列。
     *
     * @param entity 待持久化的领域实体；不能为 {@code null}
     * @return 字段到写入值或 SQL 表达式的可变映射，调用方可按需追加表专属列（如 {@code source_code}）
     */
    @SneakyThrows
    @Override
    public Map<Field<?>, Object> persistFields(T entity) {
        String json = MAPPER.writeValueAsString(entity);
        Map<Field<?>, Object> fields = HashMap.newHashMap(6);
        fields.put(valueField(), JdbcJsonbUtils.valueOf(json));
        populateDerivedFields(entity, fields);
        return fields;
    }

    /**
     * 按实体与目标生成表填充普通索引列，避免数据库依赖自定义解析或分词函数。
     *
     * @param entity 待持久化实体；不能为 {@code null}
     * @param fields 待补充的目标字段映射；不能为 {@code null}
     */
    private void populateDerivedFields(T entity, Map<Field<?>, Object> fields) {
        Table<?> currentTable = table;
        if (currentTable instanceof FlowsTable flows && entity instanceof FlowInterface flow) {
            fields.put(flows.FULLTEXT, fullTextVector(flow.getId()));
        } else if (currentTable instanceof ExecutionsTable executions && entity instanceof Execution execution) {
            State state = execution.getState();
            Instant startDate = state != null ? state.getStartDate() : null;
            Instant endDate = state != null ? state.getEndDate().orElse(null) : null;
            Long stateDuration = state != null ? state.getDuration().map(Duration::toMillis).orElse(null) : null;
            fields.put(executions.START_DATE, toOffsetDateTime(startDate));
            fields.put(executions.END_DATE, toOffsetDateTime(endDate));
            fields.put(executions.STATE_DURATION, stateDuration);
            fields.put(executions.FULLTEXT, fullTextVector(execution.getFlowId(), execution.getId()));
        } else if (currentTable instanceof TriggersTable triggers && entity instanceof TriggerState trigger) {
            fields.put(triggers.FULLTEXT, fullTextVector(trigger.getFlowId(), trigger.getTriggerId(), trigger.getExecutionId()));
            fields.put(triggers.NEXT_EVALUATION_DATE, toOffsetDateTime(trigger.getNextEvaluationDate()));
            fields.put(triggers.LAST_TRIGGERED_DATE, toOffsetDateTime(trigger.getLastTriggeredDate()));
        } else if (currentTable instanceof MultipleconditionsTable multipleconditions && entity instanceof MultipleConditionWindow window) {
            fields.put(multipleconditions.START_DATE, window.getStart() == null ? null : window.getStart().toOffsetDateTime());
            fields.put(multipleconditions.END_DATE, window.getEnd() == null ? null : window.getEnd().toOffsetDateTime());
        } else if (currentTable instanceof ExecutordelayedTable delayed && entity instanceof ExecutionDelay delay) {
            fields.put(delayed.DATE, toOffsetDateTime(delay.getDate()));
        } else if (currentTable instanceof ServiceInstanceTable serviceInstance && entity instanceof ServiceInstance instance) {
            ServerInstance server = instance.server();
            fields.put(serviceInstance.CREATED_AT, toOffsetDateTime(instance.createdAt()));
            fields.put(serviceInstance.UPDATED_AT, toOffsetDateTime(instance.updatedAt()));
            fields.put(serviceInstance.FULLTEXT, fullTextVector(
                instance.uid(),
                instance.type() == null ? null : instance.type().name(),
                server == null ? null : server.hostname(),
                server == null ? null : server.version()
            ));
        }
    }

    /**
     * 将 {@link Instant} 转换为 UTC {@link OffsetDateTime} 供 PostgreSQL {@code TIMESTAMPTZ} 列写入。
     *
     * @param instant 时间点；允许为 {@code null}
     * @return UTC 偏移时间；输入为 {@code null} 时返回 {@code null}
     */
    private static OffsetDateTime toOffsetDateTime(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    /**
     * 将若干待索引文本按非字母数字分词并构造内置 {@code to_tsvector('simple', ...)} 表达式。
     *
     * @param parts 待纳入全文索引的原始文本片段；元素允许为 {@code null}
     * @return 供 jOOQ 写入 {@code tsvector} 列的 SQL 表达式
     */
    static Field<Object> fullTextVector(String... parts) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String part : parts) {
            if (part == null || part.isEmpty()) {
                continue;
            }
            for (String token : NON_ALPHANUMERIC.split(part)) {
                if (!token.isEmpty()) {
                    tokens.add(token);
                }
            }
        }
        return DSL.field("to_tsvector('simple', {0})", Object.class, String.join(" ", tokens));
    }

    /**
     * 将查询词按非字母数字拆分并转换为 PostgreSQL 前缀与逻辑组合的 {@code tsquery} 字符串。
     *
     * @param query 原始查询文本；不能为 {@code null}
     * @return 形如 {@code "a:* & b:*"} 的查询表达式；无有效词元时返回空字符串
     */
    static String fullTextQuery(String query) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String token : NON_ALPHANUMERIC.split(query)) {
            if (!token.isEmpty()) {
                tokens.add(token);
            }
        }
        if (tokens.isEmpty()) {
            return "";
        }
        return String.join(":* & ", tokens) + ":*";
    }

    @SneakyThrows
    @Override
    public void persist(T entity, DSLContext context, @Nullable Map<Field<?>, Object> fields) {
        Map<Field<?>, Object> finalFields = fields == null ? this.persistFields(entity) : fields;

        context
            .insertInto(table)
            .set(keyField(), key(entity))
            .set(finalFields)
            .onConflict(keyField())
            .doUpdate()
            .set(excluded(finalFields))
            .execute();
    }

    @Override
    protected InsertOnDuplicateSetMoreStep<Record> buildInsertRequest(T entity, Map<Field<?>, Object> fields,
        DSLContext dslContext) {

        return dslContext
            .insertInto(table)
            .set(keyField(), key(entity))
            .set(fields)
            .onConflict(keyField())
            .doUpdate()
            .set(excluded(fields));
    }

    @SuppressWarnings("unchecked")
    @Override
    public <R extends Record, E> ArrayListTotal<E> fetchPage(DSLContext context, SelectConditionStep<R> select, Pageable pageable, RecordMapper<R, E> mapper) {
        Result<Record> results = this.limit(
            context.select(DSL.asterisk(), DSL.count().over().as("total_count"))
                .from(
                    this
                        .sort(select, pageable)
                        .asTable("page")
                )
                .where(DSL.noCondition()),
            pageable
        )
            .fetch();

        Integer totalCount = !results.isEmpty() ? results.getFirst().get("total_count", Integer.class) : 0;

        List<E> map = results
            .map((Record record) -> mapper.map((R) record));

        return new ArrayListTotal<>(map, totalCount);
    }

    @Override
    public <R extends Record> T map(R record) {
        if (deserializer != null) {
            return deserializer.apply(record);
        } else {
            return this.deserialize(record.get(valueField()).data());
        }
    }
}
