package org.flow.gen.flow;

import io.micronaut.json.JsonMapper;

import org.flow.gen.flow.pojos.FlowsObject;
import org.flow.gen.flow.pojos.TaskOutputsObject;
import org.flow.gen.flow.pojos.TriggersObject;
import org.flow.gen.flow.records.ExecutionsRecord;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.SQLDialect;
import org.jooq.Table;
import org.jooq.TableRecord;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.paas.json.JsonFactory;
import org.paas.json.JsonObject;
import org.x9.jooq.common.JooqPojo;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeneratedObjectsTest {

    /**
     * 校验默认 schema 仅包含 4 张核心运行时表，不包含已退役表。
     */
    @Test
    void exposesAllRuntimeTablesWithoutRetiredProductTables() {
        Set<String> expected = Set.of("flows", "executions", "task_outputs", "triggers");
        assertEquals(expected, runtimeTables().map(Table::getName).collect(Collectors.toSet()));
    }

    /**
     * 校验每张生成表的 Table、Record 与 JooqPojo 均满足内部持久化双向转换契约。
     *
     * @param table 待验证的运行表；由方法源提供，不能为 {@code null}
     * @throws Exception 反射实例化生成对象失败时抛出
     */
    @ParameterizedTest(name = "{index}: {0}")
    @MethodSource("runtimeTables")
    void generatedTablesRecordsAndPojosShareTheInternalContract(Table<?> table) throws Exception {
        Class<?> recordType = table.getRecordType();
        String pojoName = "org.flow.gen.flow.pojos."
            + recordType.getSimpleName().replaceFirst("Record$", "Object");
        JooqPojo pojo = assertInstanceOf(JooqPojo.class, Class.forName(pojoName).getConstructor().newInstance());
        TableRecord<?> record = assertInstanceOf(TableRecord.class, pojo.toRecord());

        assertTrue(table.getClass().getSimpleName().endsWith("Table"));
        assertSame(table, pojo.table());
        assertEquals(recordType, record.getClass());
        assertSame(table, record.getTable());
        assertNotNull(table.getPrimaryKey());
        assertArrayEquals(table.getPrimaryKey().getFields().stream().map(Field::getName).toArray(String[]::new),
            pojo.primaryKeyNames());
        assertEquals(pojo.primaryKeyNames().length, pojo.primaryKeyValues().length);
        assertEquals(Arrays.stream(table.fields()).map(Field::getName).toList(),
            pojo.toMap().keySet().stream().toList());

        JooqPojo roundTrip = assertInstanceOf(JooqPojo.class, recordType.getMethod("asObject").invoke(record));
        assertEquals(pojo.getClass(), roundTrip.getClass());
        assertEquals(pojo.toMap(), roundTrip.toMap());
    }

    /**
     * 校验流程表的 JSONB、毫秒时间戳和物理列名在 Record 与 POJO 往返转换中保持一致。
     */
    @Test
    void flowJsonbAndDatabaseColumnNamesSurviveRecordAndPojoConversions() {
        FlowsObject flow = new FlowsObject();
        flow.key = "tenant_flow_3";
        flow.id = "flow";
        flow.revision = 3;
        flow.sourceCode = "id: flow\n";
        flow.tenantId = "tenant";
        flow.updatedAt = 1760531696123L;
        flow.value = JSONB.valueOf("{\"id\":\"flow\",\"nested\":{\"enabled\":true},\"items\":[1,2]}");

        org.flow.gen.flow.records.FlowsRecord record = flow.toRecord();
        FlowsObject restored = record.asObject();
        assertEquals(flow.key, record.getKey());
        assertEquals(flow.value, record.getValue());
        assertEquals(flow.value, restored.value);
        assertEquals(flow.updatedAt, restored.updatedAt);
        assertEquals(flow.toMap(), restored.toMap());
        assertArrayEquals(new Object[]{flow.key}, flow.primaryKeyValues());
        assertNull(flow.getIdIfExists(), "The database primary key is key; domain id is not its substitute.");
        assertEquals(flow.value, flow.toMap().get(Tables.FLOWS.VALUE.getName()));
        assertEquals(flow.sourceCode, flow.toMap().get(Tables.FLOWS.SOURCE_CODE.getName()));
        assertEquals(JSONB.class, Tables.FLOWS.VALUE.getType());
        assertEquals(Long.class, Tables.FLOWS.UPDATED_AT.getType());
    }

    /**
     * 校验 JooqPojo 继承的附加属性读写与 PaaS JsonFactory 兼容。
     */
    @Test
    void inheritedPojoExtrasUseCompatibleMicronautAndPaasJsonMethods() {
        JsonMapper previousMapper = JsonFactory.instance;
        try {
            JsonMapper mapper = JsonMapper.createDefault();
            new JsonFactory(mapper).init();
            assertSame(mapper, JsonFactory.instance);

            FlowsObject flow = new FlowsObject();
            flow.key = "flow-key";
            JsonObject metadata = JsonObject.Create("origin", "generated-contract-test");

            assertSame(flow, flow.put("label", "", "fallback"));
            flow.put("attempt", 3);
            flow.put("enabled", true);
            flow.put("metadata", metadata);

            assertEquals("fallback", flow.get().getString("label"));
            assertEquals(3, flow.get().getInt("attempt"));
            assertTrue(flow.get().getBoolean("enabled"));
            assertEquals("generated-contract-test", flow.get().getObject("metadata").getString("origin"));
            assertFalse(flow.toMap().containsKey("label"), "Extra JSON properties are not database columns.");
            assertEquals("flow-key", flow.toRecord().getKey());
        } finally {
            JsonFactory.instance = previousMapper;
        }
    }

    /**
     * 校验节点输出表的 JSONB 载荷、尝试序号与毫秒时间戳在生成对象往返转换中保持一致。
     */
    @Test
    void taskOutputPayloadsUseJsonbAndEpochMillis() {
        TaskOutputsObject task = new TaskOutputsObject();
        task.key = "tenant_tr1_1";
        task.tenantId = "tenant";
        task.executionId = "exec-1";
        task.taskId = "step-1";
        task.taskRunId = "tr1";
        task.attempt = 1;
        task.outcomeState = "SUCCESS";
        task.value = JSONB.valueOf("{\"result\":\"ok\"}");
        task.createdAt = 1760531696999L;

        assertEquals(JSONB.class, Tables.TASK_OUTPUTS.VALUE.getType());
        assertEquals(Integer.class, Tables.TASK_OUTPUTS.ATTEMPT.getType());
        assertEquals(Long.class, Tables.TASK_OUTPUTS.CREATED_AT.getType());
        assertEquals(task.value, task.toRecord().getValue());
        assertEquals(task.value, task.toRecord().asObject().value);
        assertEquals(task.createdAt, task.toRecord().asObject().createdAt);
        assertEquals(task.value, task.toMap().get(Tables.TASK_OUTPUTS.VALUE.getName()));
    }

    /**
     * 校验触发器表的配置与窗口时间字段均为毫秒级 {@link Long} 类型。
     */
    @Test
    void triggersUseEpochMillisAndJsonbPayload() {
        TriggersObject trigger = new TriggersObject();
        trigger.key = "tenant_flow_trg_CONFIG__";
        trigger.tenantId = "tenant";
        trigger.flowId = "flow";
        trigger.triggerId = "trg";
        trigger.recordType = "CONFIG";
        trigger.windowKey = "_";
        trigger.disabled = false;
        trigger.lastTriggeredAt = 1760531600000L;
        trigger.windowExpireAt = 1760535200000L;
        trigger.value = JSONB.valueOf("{\"cron\":\"0 * * * *\"}");
        trigger.updatedAt = 1760531696000L;

        assertEquals(Long.class, Tables.TRIGGERS.LAST_TRIGGERED_AT.getType());
        assertEquals(Long.class, Tables.TRIGGERS.WINDOW_EXPIRE_AT.getType());
        assertEquals(Long.class, Tables.TRIGGERS.UPDATED_AT.getType());
        assertEquals(JSONB.class, Tables.TRIGGERS.VALUE.getType());
        assertEquals(trigger.toMap(), trigger.toRecord().asObject().toMap());
    }

    /**
     * 校验执行表状态列使用普通字符串类型，时间列统一使用 UTC 毫秒 {@link Long}，且具备行内 CAS 辅助 JSONB 列。
     */
    @Test
    void executionStateAndTimestampsUsePlainDatabaseTypes() {
        ExecutionsRecord execution = new ExecutionsRecord();
        execution.setStateCurrent("SUCCESS");
        Long started = 1760531696123L;
        execution.setStartDate(started);
        execution.setUpdatedAt(started);
        execution.setPendingActions(JSONB.valueOf("{}"));
        execution.setRecentEventIds(JSONB.valueOf("[]"));

        assertEquals(String.class, Tables.EXECUTIONS.STATE_CURRENT.getType());
        assertEquals(Long.class, Tables.EXECUTIONS.START_DATE.getType());
        assertEquals(Long.class, Tables.EXECUTIONS.END_DATE.getType());
        assertEquals(Long.class, Tables.EXECUTIONS.UPDATED_AT.getType());
        assertEquals(JSONB.class, Tables.EXECUTIONS.PENDING_ACTIONS.getType());
        assertEquals(JSONB.class, Tables.EXECUTIONS.RECENT_EVENT_IDS.getType());
        assertEquals(JSONB.class, Tables.EXECUTIONS.OUTPUTS.getType());
        assertEquals("SUCCESS", execution.asObject().stateCurrent);
        assertEquals(started, execution.asObject().startDate);
    }

    /**
     * 校验默认生成的 SQL 不硬编码 schema 前缀，交由连接的 search_path 解析。
     */
    @Test
    void generatedQueriesLeaveSchemaResolutionToTheConnection() {
        assertEquals("", DefaultSchema.DEFAULT_SCHEMA.getName());
        runtimeTables().forEach(table -> assertEquals("", table.getSchema().getName()));

        String sql = DSL.using(SQLDialect.POSTGRES).select(Tables.FLOWS.KEY).from(Tables.FLOWS).getSQL();
        assertTrue(sql.contains("\"flows\""));
        assertFalse(sql.contains("\"public\"."));
        assertFalse(sql.contains("\"flow\"."));
    }

    /**
     * 校验每张生成表在限定重命名后保留 schema、Record 类型和全部字段类型。
     *
     * @param table 待验证的运行表；由方法源提供，不能为 {@code null}
     */
    @ParameterizedTest(name = "qualified rename: {0}")
    @MethodSource("runtimeTables")
    void qualifiedRenamePreservesGeneratedTableMetadata(Table<?> table) {
        Table<?> renamed = ((org.jooq.impl.TableImpl<?>) table).rename(DSL.name("flow tenant", "stored " + table.getName()));

        assertEquals(table.getClass(), renamed.getClass());
        assertEquals(table.getRecordType(), renamed.getRecordType());
        assertEquals(DSL.name("flow tenant"), renamed.getSchema().getQualifiedName());
        assertEquals(DSL.name("flow tenant", "stored " + table.getName()), renamed.getQualifiedName());
        assertEquals(Arrays.stream(table.fields()).map(Field::getDataType).toList(),
            Arrays.stream(renamed.fields()).map(Field::getDataType).toList());
        assertEquals("", table.getSchema().getName());
        assertEquals("", ((org.jooq.impl.TableImpl<?>) renamed).rename(DSL.name("unqualified")).getSchema().getName());
    }

    /**
     * 校验包含空格的 schema 和物理表名在表引用及生成字段引用中均被正确限定和引用。
     */
    @Test
    void qualifiedPhysicalNamesRenderWithGeneratedFields() {
        org.flow.gen.flow.tables.FlowsTable flows = Tables.FLOWS.rename(DSL.name("flow tenant", "flow history"));
        String sql = DSL.using(SQLDialect.POSTGRES)
            .select(flows.KEY)
            .from(flows)
            .where(flows.KEY.eq("flow-key"))
            .getSQL();

        assertSame(flows, flows.KEY.getTable());
        assertEquals("select \"flow tenant\".\"flow history\".\"key\" "
            + "from \"flow tenant\".\"flow history\" "
            + "where \"flow tenant\".\"flow history\".\"key\" = ?", sql);
    }

    /**
     * 校验限定物理表添加别名后，FROM 保留 schema，而生成字段只通过别名引用。
     */
    @Test
    void aliasesKeepPhysicalSchemaWithoutQualifyingAliasFields() {
        org.flow.gen.flow.tables.FlowsTable flows = Tables.FLOWS.rename(DSL.name("flow tenant", "flow history")).as("current flow");
        String sql = DSL.using(SQLDialect.POSTGRES)
            .select(flows.KEY)
            .from(flows)
            .where(flows.KEY.eq("flow-key"))
            .getSQL();

        assertNull(flows.getSchema());
        assertSame(flows, flows.KEY.getTable());
        assertEquals("select \"current flow\".\"key\" "
            + "from \"flow tenant\".\"flow history\" as \"current flow\" "
            + "where \"current flow\".\"key\" = ?", sql);
    }

    /**
     * 返回默认 schema 下的全部生成表流。
     *
     * @return 生成表流
     */
    private static Stream<Table<?>> runtimeTables() {
        return DefaultSchema.DEFAULT_SCHEMA.getTables().stream();
    }
}
