package org.flow.core.jdbc.postgres;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jooq.Field;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.flows.Flow;
import org.flow.core.models.flows.State;
import org.flow.core.models.triggers.multipleflows.MultipleConditionWindow;
import org.flow.core.runners.ExecutionDelay;
import org.flow.core.scheduler.model.TriggerState;
import org.flow.core.server.ServerInstance;
import org.flow.core.server.Service;
import org.flow.core.server.ServiceInstance;
import org.flow.core.server.ServiceType;
import org.flow.gen.flow.Tables;
import org.flow.jdbc.JdbcTableConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresRepositoryTest {

    /**
     * 校验全文查询词拆分为去重前缀与表达式，空符号查询返回空字符串。
     */
    @Test
    void buildsNormalizedFullTextQueryWithoutCustomDbFunction() {
        assertThat(PostgresRepository.fullTextQuery("my-flow_v1.prod flow")).isEqualTo("my:* & flow:* & v1:* & prod:*");
        assertThat(PostgresRepository.fullTextQuery("---___")).isEmpty();

        var repository = new PostgresRepository<Flow>(new JdbcTableConfig("flows", Flow.class, Tables.FLOWS), null);
        String sql = DSL.using(SQLDialect.POSTGRES)
            .renderInlined(repository.fullTextCondition(List.of(Tables.FLOWS.FULLTEXT), "my_flow"));
        assertThat(sql).isEqualTo("(\"flows\".\"fulltext\" @@ to_tsquery('simple', 'my:* & flow:*'))");
        assertThat(repository.fullTextCondition(List.of(Tables.FLOWS.FULLTEXT), "*")).isEqualTo(DSL.noCondition());
        assertThatThrownBy(() -> repository.fullTextCondition(List.of(Tables.FLOWS.FULLTEXT, Tables.FLOWS.ID), "x"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * 校验 6 类包含时间、时长或全文索引列的实体在持久化映射中直接填充普通列。
     */
    @Test
    void populatesDerivedColumnsForRuntimeEntities() {
        Instant startedAt = Instant.parse("2026-10-01T10:00:00Z");
        Instant endedAt = Instant.parse("2026-10-01T10:00:02.500Z");

        var flowRepo = new PostgresRepository<Flow>(new JdbcTableConfig("flows", Flow.class, Tables.FLOWS), null);
        Flow flow = Flow.builder().tenantId("t1").id("order_sync-1").revision(1).tasks(List.of()).build();
        Map<Field<?>, Object> flowFields = flowRepo.persistFields(flow);
        assertThat(render(flowFields.get(Tables.FLOWS.FULLTEXT))).isEqualTo("to_tsvector('simple', 'order sync 1')");

        var executionRepo = new PostgresRepository<Execution>(new JdbcTableConfig("executions", Execution.class, Tables.EXECUTIONS), null);
        State executionState = new State(State.Type.SUCCESS, List.of(
            new State.History(State.Type.CREATED, startedAt),
            new State.History(State.Type.SUCCESS, endedAt)
        ));
        Execution execution = Execution.builder().id("exec-1").tenantId("t1").flowId("order_sync").state(executionState).build();
        Map<Field<?>, Object> execFields = executionRepo.persistFields(execution);
        assertThat(execFields.get(Tables.EXECUTIONS.START_DATE)).isEqualTo(startedAt.atOffset(ZoneOffset.UTC));
        assertThat(execFields.get(Tables.EXECUTIONS.END_DATE)).isEqualTo(endedAt.atOffset(ZoneOffset.UTC));
        assertThat(execFields.get(Tables.EXECUTIONS.STATE_DURATION)).isEqualTo(2500L);
        assertThat(render(execFields.get(Tables.EXECUTIONS.FULLTEXT))).isEqualTo("to_tsvector('simple', 'order sync exec 1')");

        var triggerRepo = new PostgresRepository<TriggerState>(new JdbcTableConfig("triggers", TriggerState.class, Tables.TRIGGERS), null);
        TriggerState trigger = TriggerState.builder()
            .tenantId("t1")
            .flowId("f-1")
            .triggerId("cron_1")
            .executionId("e-2")
            .nextEvaluationDate(startedAt)
            .lastTriggeredDate(endedAt)
            .build();
        Map<Field<?>, Object> triggerFields = triggerRepo.persistFields(trigger);
        assertThat(triggerFields.get(Tables.TRIGGERS.NEXT_EVALUATION_DATE)).isEqualTo(startedAt.atOffset(ZoneOffset.UTC));
        assertThat(triggerFields.get(Tables.TRIGGERS.LAST_TRIGGERED_DATE)).isEqualTo(endedAt.atOffset(ZoneOffset.UTC));
        assertThat(render(triggerFields.get(Tables.TRIGGERS.FULLTEXT))).isEqualTo("to_tsvector('simple', 'f 1 cron e 2')");

        var mcRepo = new PostgresRepository<MultipleConditionWindow>(
            new JdbcTableConfig("multipleconditions", MultipleConditionWindow.class, Tables.MULTIPLECONDITIONS), null);
        MultipleConditionWindow window = MultipleConditionWindow.builder()
            .tenantId("t1")
            .flowId("f-1")
            .conditionId("c-1")
            .start(ZonedDateTime.ofInstant(startedAt, ZoneOffset.UTC))
            .end(ZonedDateTime.ofInstant(endedAt, ZoneOffset.UTC))
            .build();
        Map<Field<?>, Object> mcFields = mcRepo.persistFields(window);
        assertThat(mcFields.get(Tables.MULTIPLECONDITIONS.START_DATE)).isEqualTo(OffsetDateTime.ofInstant(startedAt, ZoneOffset.UTC));
        assertThat(mcFields.get(Tables.MULTIPLECONDITIONS.END_DATE)).isEqualTo(OffsetDateTime.ofInstant(endedAt, ZoneOffset.UTC));

        var delayRepo = new PostgresRepository<ExecutionDelay>(
            new JdbcTableConfig("executordelayed", ExecutionDelay.class, Tables.EXECUTORDELAYED), null);
        ExecutionDelay delay = ExecutionDelay.builder()
            .executionId("exec-1")
            .taskRunId("tr-1")
            .date(startedAt)
            .state(State.Type.RUNNING)
            .delayType(ExecutionDelay.DelayType.RESUME_FLOW)
            .build();
        Map<Field<?>, Object> delayFields = delayRepo.persistFields(delay);
        assertThat(delayFields.get(Tables.EXECUTORDELAYED.DATE)).isEqualTo(startedAt.atOffset(ZoneOffset.UTC));

        var serviceRepo = new PostgresRepository<ServiceInstance>(
            new JdbcTableConfig("serviceinstance", ServiceInstance.class, Tables.SERVICE_INSTANCE), null);
        ServiceInstance instance = new ServiceInstance(
            "svc-1",
            ServiceType.WORKER,
            Service.ServiceState.RUNNING,
            new ServerInstance("srv-1", "2.0.9", "node-01", Map.of(), Set.of()),
            startedAt,
            endedAt,
            List.of(),
            null,
            Map.of(),
            Set.of()
        );
        Map<Field<?>, Object> serviceFields = serviceRepo.persistFields(instance);
        assertThat(serviceFields.get(Tables.SERVICE_INSTANCE.CREATED_AT)).isEqualTo(startedAt.atOffset(ZoneOffset.UTC));
        assertThat(serviceFields.get(Tables.SERVICE_INSTANCE.UPDATED_AT)).isEqualTo(endedAt.atOffset(ZoneOffset.UTC));
        assertThat(render(serviceFields.get(Tables.SERVICE_INSTANCE.FULLTEXT)))
            .isEqualTo("to_tsvector('simple', 'svc 1 WORKER node 01 2 0 9')");
    }

    /**
     * 将字段值中的 jOOQ 表达式渲染为内联 SQL 文本以便断言。
     *
     * @param value 字段映射中的值，预期为 jOOQ {@link Field}
     * @return 内联渲染后的 PostgreSQL 表达式文本
     */
    private static String render(Object value) {
        return DSL.using(SQLDialect.POSTGRES).renderInlined((Field<?>) value);
    }
}
