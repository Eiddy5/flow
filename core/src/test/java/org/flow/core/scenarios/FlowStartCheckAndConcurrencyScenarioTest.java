package org.flow.core.scenarios;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.GenericFlow;
import org.flow.core.models.flows.State;
import org.flow.core.runtime.model.ExecutionEnvelope;
import org.flow.core.runtime.model.ExecutionSummary;
import org.flow.core.runtime.model.FlowCheckBlockedException;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.scenarios.RealPostgresFlowScenarioHarness.HostSession;
import org.flow.core.scenarios.RealPostgresFlowScenarioHarness.ScenarioProbeTask;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.paas.common.util.StringUtil;

import jakarta.validation.ConstraintViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 PostgreSQL 17 持久化场景测试（域 B 运行启动/输入校验/前检/数据流转 与 域 E 流程级并发实例限流）：
 * 完整覆盖 {@code RUN-01} ~ {@code RUN-16}、{@code CON-01} ~ {@code CON-07}。
 */
class FlowStartCheckAndConcurrencyScenarioTest {
    private static RealPostgresFlowScenarioHarness harness;

    /**
     * 启动独立随机 PostgreSQL 17 schema 与真实 Micronaut 生产上下文。
     */
    @BeforeAll
    static void startHarness() {
        harness = RealPostgresFlowScenarioHarness.start();
    }

    /**
     * 关闭生产上下文并彻底删除本次测试创建的独立 schema。
     */
    @AfterAll
    static void stopHarness() {
        if (harness != null) {
            harness.close();
        }
    }

    /**
     * 每个用例前清空内存队列与传输历史，确保互不干扰。
     */
    @BeforeEach
    void resetQueues() {
        harness.clearPendingQueues();
        harness.transport().clear();
        harness.timer().clear();
    }

    /**
     * 覆盖 {@code RUN-01}、{@code RUN-02}、{@code RUN-03}、{@code RUN-05}：
     * 验证不指定版本自动绑定最新正式版、显式指定历史正式版按历史定义运行、显式指定合法草稿校验通过后运行、
     * 显式指定非法草稿同步拒绝零落库，以及不存在/禁用/已删/跨企业流程启动拦截。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void run01_run02_run03_run05_versionResolutionDraftValidationAndDisabledDeletedGuards() throws Exception {
        String tenantId = "t_run01_" + StringUtil.newId();
        String otherTenant = "t_run01_other_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-1");
        HostSession otherSession = RealPostgresFlowScenarioHarness.session(otherTenant, "actor-2");
        String flowId = "versioned_flow";

        String v1Yaml = """
            id: versioned_flow
            tasks:
              - id: step_out
                type: org.flow.plugin.core.debug.Return
                format: "from-v1"
            outputs:
              - id: tag
                type: STRING
                value: "{{ outputs.step_out.value }}"
            """;
        String v2Yaml = v1Yaml.replace("from-v1", "from-v2");
        String validDraftV3Yaml = v1Yaml.replace("from-v1", "from-draft-v3");
        String invalidDraftV4Yaml = """
            id: versioned_flow
            tasks: []
            """;

        harness.flowService().create(session, v1Yaml);
        harness.flowService().update(session, flowId, 1, v2Yaml);
        harness.flowService().update(
            session, flowId, 2, GenericFlow.fromYaml(tenantId, validDraftV3Yaml).toBuilder().draft(true).build()
        );
        harness.flowService().update(
            session, flowId, 3, GenericFlow.fromYaml(tenantId, invalidDraftV4Yaml).toBuilder().draft(true).build()
        );

        // RUN-01: 不指定版本 -> 跳过 v3/v4 草稿绑定最新正式版 v2
        Execution latestExec = harness.executionService().create(session, flowId, null, Map.of());
        harness.drainAll();
        assertThat(latestExec.getFlowRevision()).isEqualTo(2);
        assertThat(harness.executionService().findById(session, latestExec.getId()))
            .isPresent().get().extracting(e -> e.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(harness.executionService().getOutputs(session, latestExec.getId()))
            .containsEntry("tag", "from-v2");
        harness.assertGlobalInvariants(tenantId, latestExec.getId());

        // RUN-02: 显式指定历史正式版 v1 -> 严格按 v1 执行
        Execution histExec = harness.executionService().create(session, flowId, 1, Map.of());
        harness.drainAll();
        assertThat(histExec.getFlowRevision()).isEqualTo(1);
        assertThat(harness.executionService().getOutputs(session, histExec.getId()))
            .containsEntry("tag", "from-v1");
        harness.assertGlobalInvariants(tenantId, histExec.getId());

        // RUN-03: 显式指定合法草稿 v3 -> 通过校验并执行至 SUCCESS
        Execution draftExec = harness.executionService().create(session, flowId, 3, Map.of());
        harness.drainAll();
        assertThat(draftExec.getFlowRevision()).isEqualTo(3);
        assertThat(harness.executionService().getOutputs(session, draftExec.getId()))
            .containsEntry("tag", "from-draft-v3");
        harness.assertGlobalInvariants(tenantId, draftExec.getId());

        // RUN-03: 显式指定非法草稿 v4 -> 同步抛校验异常且不生成任何运行实例
        int countBeforeInvalidDraft = harness.executionService().findByFlowId(session, flowId, 0, 50).size();
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, 4, Map.of()))
            .isInstanceOf(ConstraintViolationException.class);
        assertThat(harness.executionService().findByFlowId(session, flowId, 0, 50)).hasSize(countBeforeInvalidDraft);

        // RUN-05: 不存在流程、他企业流程、已禁用流程、已删除流程均同步拒绝且不产生运行实例
        assertThatThrownBy(() -> harness.executionService().create(session, "no_such_flow", null, Map.of()))
            .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> harness.executionService().create(otherSession, flowId, null, Map.of()))
            .isInstanceOf(NoSuchElementException.class);

        String disabledFlowYaml = """
            id: disabled_guard_flow
            disabled: true
            tasks:
              - id: t1
                type: org.flow.plugin.core.debug.Return
                format: "x"
            """;
        harness.flowService().create(session, disabledFlowYaml);
        assertThatThrownBy(() -> harness.executionService().create(session, "disabled_guard_flow", null, Map.of()))
            .isInstanceOf(IllegalStateException.class);
        assertThat(harness.executionService().findByFlowId(session, "disabled_guard_flow", 0, 10)).isEmpty();

        harness.flowService().delete(session, flowId);
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, null, Map.of()))
            .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, 2, Map.of()))
            .isInstanceOf(NoSuchElementException.class);
    }

    /**
     * 覆盖 {@code RUN-06}、{@code RUN-07}：
     * 验证 16 类内置非文件输入（STRING/INT/FLOAT/BOOL/SELECT/MULTISELECT/ARRAY/DATE/TIME/DATETIME/
     * DURATION/URI/EMAIL/JSON/YAML/FORM/SECRET）的合法解析、默认值补齐与下游读取，
     * 并验证缺失必填项、类型不匹配、越出枚举与格式违规均被同步拦截且数据库零残留实例。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void run06_run07_sixteenNonFileInputsResolutionDefaultsAndValidationGuards() throws Exception {
        String tenantId = "t_run06_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-1");
        String flowId = "all_16_inputs_flow";

        String yaml = """
            id: all_16_inputs_flow
            inputs:
              - id: in_str
                type: STRING
                required: true
              - id: in_default_str
                type: STRING
                defaults: "def-val"
              - id: in_int
                type: INT
                required: true
              - id: in_float
                type: FLOAT
                required: true
              - id: in_bool
                type: BOOL
                required: true
              - id: in_select
                type: SELECT
                values: ["A", "B", "C"]
                required: true
              - id: in_multi
                type: MULTISELECT
                values: ["X", "Y", "Z"]
                required: true
              - id: in_array
                type: ARRAY
                itemType: INT
                required: true
              - id: in_date
                type: DATE
                required: true
              - id: in_time
                type: TIME
                required: true
              - id: in_datetime
                type: DATETIME
                required: true
              - id: in_duration
                type: DURATION
                required: true
              - id: in_uri
                type: URI
                required: true
              - id: in_email
                type: EMAIL
                required: true
              - id: in_json
                type: JSON
                required: true
              - id: in_yaml
                type: YAML
                required: true
              - id: in_secret
                type: SECRET
                validator: "^sec-[0-9]{3}$"
                required: true
              - id: in_form
                type: FORM
                inputs:
                  - id: region
                    type: STRING
                    defaults: "cn-east"
                  - id: tier
                    type: INT
                    required: true
            tasks:
              - id: summarize
                type: org.flow.plugin.core.debug.Return
                format: "{{ inputs.in_str }}|{{ inputs.in_default_str }}|{{ inputs.in_int }}|{{ inputs.in_select }}|{{ inputs.in_form.region }}|{{ inputs.in_form.tier }}|{{ inputs.in_json.code }}|{{ inputs.in_yaml.env }}"
            outputs:
              - id: summary
                type: STRING
                value: "{{ outputs.summarize.value }}"
              - id: parsedInt
                type: INT
                value: "{{ inputs.in_int }}"
              - id: parsedBool
                type: BOOL
                value: "{{ inputs.in_bool }}"
            """;

        harness.flowService().create(session, yaml);

        Map<String, Object> validInputs = new LinkedHashMap<>();
        validInputs.put("in_str", "hello");
        // 刻意省略 in_default_str 与 in_form.region 以验证默认值补齐
        validInputs.put("in_int", "42");
        validInputs.put("in_float", "3.14");
        validInputs.put("in_bool", "true");
        validInputs.put("in_select", "B");
        validInputs.put("in_multi", List.of("X", "Z"));
        validInputs.put("in_array", List.of("1", "2", "3"));
        validInputs.put("in_date", "2026-05-01");
        validInputs.put("in_time", "14:30:00");
        validInputs.put("in_datetime", "2026-05-01T14:30:00Z");
        validInputs.put("in_duration", "PT15M");
        validInputs.put("in_uri", "https://example.com/callback");
        validInputs.put("in_email", "ops@example.com");
        validInputs.put("in_json", "{\"code\":\"OK-200\"}");
        validInputs.put("in_yaml", "env: prod\n");
        validInputs.put("in_secret", "sec-123");
        validInputs.put("in_form", Map.of("tier", 9));

        Execution okExec = harness.executionService().create(session, flowId, null, validInputs);
        harness.drainAll();

        Execution done = harness.executionService().findById(session, okExec.getId()).orElseThrow();
        assertThat(done.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        Map<String, Object> outputs = harness.executionService().getOutputs(session, okExec.getId());
        assertThat(outputs).containsEntry("summary", "hello|def-val|42|B|cn-east|9|OK-200|prod");
        assertThat(outputs).containsEntry("parsedInt", 42);
        assertThat(outputs).containsEntry("parsedBool", true);
        harness.assertGlobalInvariants(tenantId, okExec.getId());

        // RUN-07: 分别验证缺失必填、类型不匹配、枚举越界、邮箱格式非法、URI 缺 scheme、密文正则不匹配
        Map<String, Object> missingRequired = new LinkedHashMap<>(validInputs);
        missingRequired.remove("in_str");
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, null, missingRequired))
            .isInstanceOf(ConstraintViolationException.class);

        Map<String, Object> badInt = new LinkedHashMap<>(validInputs);
        badInt.put("in_int", "not-a-number");
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, null, badInt))
            .isInstanceOf(ConstraintViolationException.class);

        Map<String, Object> badSelect = new LinkedHashMap<>(validInputs);
        badSelect.put("in_select", "OUT_OF_RANGE");
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, null, badSelect))
            .isInstanceOf(ConstraintViolationException.class);

        Map<String, Object> badEmail = new LinkedHashMap<>(validInputs);
        badEmail.put("in_email", "invalid-email-no-at");
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, null, badEmail))
            .isInstanceOf(ConstraintViolationException.class);

        Map<String, Object> badUri = new LinkedHashMap<>(validInputs);
        badUri.put("in_uri", "no-scheme-uri");
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, null, badUri))
            .isInstanceOf(ConstraintViolationException.class);

        Map<String, Object> badSecret = new LinkedHashMap<>(validInputs);
        badSecret.put("in_secret", "wrong-format");
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, null, badSecret))
            .isInstanceOf(ConstraintViolationException.class);

        // 确认上述 6 次非法入参均未产生任何多余执行实例
        assertThat(harness.executionService().findByFlowId(session, flowId, 0, 20)).hasSize(1);
    }

    /**
     * 覆盖 {@code RUN-08}、{@code RUN-09}、{@code RUN-10}、{@code RUN-11}：
     * 验证 {@code Check} 启动前检查全部严格布尔真放行、三策略优先级（{@code BLOCK_EXECUTION > FAIL_EXECUTION > CREATE_EXECUTION}）、
     * 非布尔值（如字符串 {@code "true"} 或数字）与表达式求值异常强制降级硬阻断，以及 {@code FAIL_EXECUTION} 直接失败落库零步骤派发。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void run08_run09_run10_run11_preStartCheckPrioritiesAndStrictBooleanEnforcement() throws Exception {
        String tenantId = "t_run08_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-1");

        // 1. 组合策略优先级：同时配置 CREATE_EXECUTION、FAIL_EXECUTION 与 BLOCK_EXECUTION
        String priorityYaml = """
            id: check_priority_flow
            inputs:
              - id: level
                type: INT
                required: true
            checks:
              - when: "{{ inputs.level >= 10 }}"
                message: "warn-create"
                behavior: CREATE_EXECUTION
              - when: "{{ inputs.level >= 5 }}"
                message: "fail-exec"
                behavior: FAIL_EXECUTION
              - when: "{{ inputs.level >= 1 }}"
                message: "hard-block"
                behavior: BLOCK_EXECUTION
            tasks:
              - id: work
                type: org.flow.plugin.core.debug.Return
                format: "ran-{{ inputs.level }}"
            outputs:
              - id: out
                type: STRING
                value: "{{ outputs.work.value }}"
            """;
        harness.flowService().create(session, priorityYaml);

        // RUN-08: level=10 -> 全部检查严格布尔真，正常创建并执行至 SUCCESS
        Execution passedExec = harness.executionService().create(session, "check_priority_flow", null, Map.of("level", 10));
        harness.drainAll();
        assertThat(harness.executionService().findById(session, passedExec.getId()))
            .isPresent().get().extracting(e -> e.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(harness.executionService().getOutputs(session, passedExec.getId())).containsEntry("out", "ran-10");
        harness.assertGlobalInvariants(tenantId, passedExec.getId());

        // RUN-11: level=7 -> 仅 CREATE_EXECUTION 未通过，正常放行执行至 SUCCESS
        Execution createExec = harness.executionService().create(session, "check_priority_flow", null, Map.of("level", 7));
        harness.drainAll();
        assertThat(harness.executionService().findById(session, createExec.getId()))
            .isPresent().get().extracting(e -> e.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(harness.executionService().getOutputs(session, createExec.getId())).containsEntry("out", "ran-7");
        harness.assertGlobalInvariants(tenantId, createExec.getId());

        // RUN-10: level=2 -> FAIL_EXECUTION + CREATE_EXECUTION 未通过，按最高优先级 FAIL_EXECUTION 直接失败落库且零步骤派发
        Execution failedExec = harness.executionService().create(session, "check_priority_flow", null, Map.of("level", 2));
        harness.drainAll();
        Execution failedReloaded = harness.executionService().findById(session, failedExec.getId()).orElseThrow();
        assertThat(failedReloaded.getState().getCurrent()).isEqualTo(State.Type.FAILED);
        assertThat(failedReloaded.getTaskRunList()).isEmpty();
        harness.assertGlobalInvariants(tenantId, failedExec.getId());

        // RUN-09: level=0 -> 全部未通过，命中最高优先级 BLOCK_EXECUTION 硬阻断且零落库
        int beforeBlockCount = harness.executionService().findByFlowId(session, "check_priority_flow", 0, 20).size();
        assertThatThrownBy(() -> harness.executionService().create(session, "check_priority_flow", null, Map.of("level", 0)))
            .isInstanceOf(FlowCheckBlockedException.class);
        assertThat(harness.executionService().findByFlowId(session, "check_priority_flow", 0, 20))
            .hasSize(beforeBlockCount);

        // RUN-09: 非布尔值（字符串 "true"）即使策略为 CREATE_EXECUTION 也必须强制降级硬阻断
        String nonBoolCheckYaml = """
            id: check_non_bool_flow
            checks:
              - when: "true"
                message: "string-not-bool"
                behavior: CREATE_EXECUTION
            tasks:
              - id: t1
                type: org.flow.plugin.core.debug.Return
                format: "never"
            """;
        harness.flowService().create(session, nonBoolCheckYaml);
        assertThatThrownBy(() -> harness.executionService().create(session, "check_non_bool_flow", null, Map.of()))
            .isInstanceOf(FlowCheckBlockedException.class);
        assertThat(harness.executionService().findByFlowId(session, "check_non_bool_flow", 0, 10)).isEmpty();

        // RUN-09: 表达式求值异常即使策略为 CREATE_EXECUTION 也强制降级硬阻断
        String brokenExprCheckYaml = """
            id: check_broken_expr_flow
            checks:
              - when: "{{ 1 / 0 == 1 }}"
                message: "div-zero"
                behavior: CREATE_EXECUTION
            tasks:
              - id: t1
                type: org.flow.plugin.core.debug.Return
                format: "never"
            """;
        harness.flowService().create(session, brokenExprCheckYaml);
        assertThatThrownBy(() -> harness.executionService().create(session, "check_broken_expr_flow", null, Map.of()))
            .isInstanceOf(FlowCheckBlockedException.class);
        assertThat(harness.executionService().findByFlowId(session, "check_broken_expr_flow", 0, 10)).isEmpty();
    }

    /**
     * 覆盖 {@code RUN-12}、{@code RUN-13}、{@code RUN-14}、{@code RUN-15}：
     * 验证变量设置/覆盖/清除、标签写入、{@code runIf=false} 与 {@code disabled=true} 跳过、动态日志输出、
     * 终态流程级 {@code outputs} 落盘回读与输出校验失败收敛 {@code FAILED}，以及真实 PG 窄列排序分页列表。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void run12_run13_run14_run15_variablesLabelsSkipLogOutputsFailureAndNarrowPagination() throws Exception {
        String tenantId = "t_run12_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-1");
        String flowId = "data_flow_pipeline";

        String yaml = """
            id: data_flow_pipeline
            inputs:
              - id: customer
                type: STRING
                required: true
            variables:
              stage: init
            tasks:
              - id: set_vars
                type: org.flow.plugin.core.execution.SetVariables
                variables:
                  stage: updated
                  ephemeral: to-be-cleared
              - id: add_labels
                type: org.flow.plugin.core.execution.Labels
                labels:
                  biz: "cust-{{ inputs.customer }}"
              - id: skip_run_if
                type: org.flow.plugin.core.debug.Return
                runIf: "{{ false }}"
                format: "never-run"
              - id: skip_disabled
                type: org.flow.plugin.core.debug.Return
                disabled: true
                format: "never-run"
              - id: unset_vars
                type: org.flow.plugin.core.execution.UnsetVariables
                variables:
                  - ephemeral
              - id: log_step
                type: org.flow.plugin.core.log.Log
                message: "Processing {{ inputs.customer }} at {{ vars.stage }}"
              - id: final_step
                type: org.flow.plugin.core.debug.Return
                format: "{{ inputs.customer }}:{{ vars.stage }}:{{ vars.ephemeral ??? 'CLEARED' }}"
            outputs:
              - id: result
                type: STRING
                value: "{{ outputs.final_step.value }}"
            """;
        harness.flowService().create(session, yaml);

        // 启动 3 条实例并推进时间，验证互不污染及真实 PG start_date DESC 窄列分页
        List<String> createdIds = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            harness.clock().advanceMillis(1_000L);
            Execution exec = harness.executionService().create(session, flowId, null, Map.of("customer", "c" + i));
            createdIds.add(exec.getId());
        }
        harness.drainAll();

        for (int i = 1; i <= 3; i++) {
            String execId = createdIds.get(i - 1);
            String expectedBizLabel = "cust-c" + i;
            Execution finished = harness.executionService().findById(session, execId).orElseThrow();
            assertThat(finished.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
            assertThat(finished.getLabels())
                .anyMatch(label -> "biz".equals(label.key()) && expectedBizLabel.equals(label.value()));

            // 验证跳过步骤、日志步骤状态
            assertThat(findTaskRun(finished, "skip_run_if").getState().getCurrent()).isEqualTo(State.Type.SKIPPED);
            assertThat(findTaskRun(finished, "skip_disabled").getState().getCurrent()).isEqualTo(State.Type.SKIPPED);
            assertThat(findTaskRun(finished, "log_step").getState().getCurrent()).isEqualTo(State.Type.SUCCESS);

            // 验证变量覆盖与清除准确生效且无跨实例污染
            assertThat(harness.executionService().getOutputs(session, execId))
                .containsEntry("result", "c" + i + ":updated:CLEARED");
            harness.assertGlobalInvariants(tenantId, execId);
        }

        // 真实 PG 窄列分页查询（按 start_date DESC）
        List<ExecutionSummary> page1 = harness.executionService().findByFlowId(session, flowId, 0, 2);
        List<ExecutionSummary> page2 = harness.executionService().findByFlowId(session, flowId, 2, 2);
        assertThat(page1).extracting(ExecutionSummary::id).containsExactly(createdIds.get(2), createdIds.get(1));
        assertThat(page2).extracting(ExecutionSummary::id).containsExactly(createdIds.get(0));
        assertThat(page1).allSatisfy(summary -> assertThat(summary.stateCurrent()).isEqualTo(State.Type.SUCCESS));

        // RUN-15: 流程级 outputs 类型校验失败时实例收敛为 FAILED
        String badOutputYaml = """
            id: bad_output_flow
            tasks:
              - id: step1
                type: org.flow.plugin.core.debug.Return
                format: "not-an-integer"
            outputs:
              - id: count
                type: INT
                value: "{{ outputs.step1.value }}"
            """;
        harness.flowService().create(session, badOutputYaml);
        Execution badOutExec = harness.executionService().create(session, "bad_output_flow", null, Map.of());
        harness.drainAll();
        Execution badOutReloaded = harness.executionService().findById(session, badOutExec.getId()).orElseThrow();
        assertThat(badOutReloaded.getState().getCurrent()).isEqualTo(State.Type.FAILED);
        harness.assertGlobalInvariants(tenantId, badOutExec.getId());
    }

    /**
     * 覆盖 {@code RUN-04}、{@code RUN-16}、{@code SEC-01}：
     * 验证同企业内自定义实例编号唯一性（重复编号在启动入口同步抛 {@code DUPLICATE_EXECUTION_ID} 冲突且不覆写原实例），
     * 并验证跨企业使用完全相同的自定义编号互不冲突。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void run04_run16_customExecutionIdConflictWithinTenantAndIsolationAcrossTenants() throws Exception {
        String tenantA = "t_run16_a_" + StringUtil.newId();
        String tenantB = "t_run16_b_" + StringUtil.newId();
        HostSession sessionA = RealPostgresFlowScenarioHarness.session(tenantA, "actor-a");
        HostSession sessionB = RealPostgresFlowScenarioHarness.session(tenantB, "actor-b");

        String yaml = """
            id: custom_id_flow
            inputs:
              - id: note
                type: STRING
            tasks:
              - id: echo
                type: org.flow.plugin.core.debug.Return
                format: "{{ inputs.note }}"
            outputs:
              - id: echoed
                type: STRING
                value: "{{ outputs.echo.value }}"
            """;
        harness.flowService().create(sessionA, yaml);
        harness.flowService().create(sessionB, yaml);

        String customId = "order-no-8888";
        Execution firstA = harness.executionService().create(
            sessionA, "custom_id_flow", null, customId, Map.of("note", "first-A")
        );
        harness.drainAll();
        assertThat(firstA.getId()).isEqualTo(customId);
        assertThat(harness.executionService().getOutputs(sessionA, customId)).containsEntry("echoed", "first-A");

        // RUN-16: 同企业重复自定义编号同步拒绝且不覆盖原实例输出
        assertThatThrownBy(() -> harness.executionService().create(
            sessionA, "custom_id_flow", null, customId, Map.of("note", "second-A")
        ))
            .isInstanceOf(FlowConflictException.class)
            .extracting(ex -> ((FlowConflictException) ex).conflictType())
            .isEqualTo(FlowConflictException.ConflictType.DUPLICATE_EXECUTION_ID);
        assertThat(harness.executionService().getOutputs(sessionA, customId)).containsEntry("echoed", "first-A");

        // RUN-04 / SEC-01: 企业 B 使用相同 customId 允许成功且互不干扰
        Execution firstB = harness.executionService().create(
            sessionB, "custom_id_flow", null, customId, Map.of("note", "first-B")
        );
        harness.drainAll();
        assertThat(firstB.getId()).isEqualTo(customId);
        assertThat(harness.executionService().getOutputs(sessionB, customId)).containsEntry("echoed", "first-B");
        assertThat(harness.executionService().getOutputs(sessionA, customId)).containsEntry("echoed", "first-A");
        harness.assertGlobalInvariants(tenantA, customId);
        harness.assertGlobalInvariants(tenantB, customId);
    }

    /**
     * 覆盖 {@code CON-01}、{@code CON-02}、{@code CON-05}：
     * 使用真实 6 线程并发启动限流为 {@code limit=2, behavior=QUEUE} 的流程，验证 PostgreSQL {@code pg_advisory_xact_lock}
     * 强互斥占槽绝不超限（严格 2 活跃 + 4 {@code QUEUED} 且 {@code queued_seq} 严格递增）；
     * 验证 {@code PAUSED} 态持续占用并发名额（{@code CON-05}）；
     * 验证对队中 {@code QUEUED} 实例发起 {@code kill()} 立即收敛 {@code KILLED}、零步骤且不阻塞后继（{@code CON-02}）；
     * 验证每次终态释放名额严格按 {@code queued_seq ASC} 顺序出队直至全量收敛（{@code CON-01}）。
     *
     * @throws Exception 当并发线程异常或流程操作异常时抛出
     */
    @Test
    void con01_con02_con05_multiThreadQueueAdmissionPausedQuotaKillQueuedAndOrderlyDequeue() throws Exception {
        String tenantId = "t_con01_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-1");
        String flowId = "queue_limit_2_flow";

        String yaml = """
            id: queue_limit_2_flow
            variables:
              concurrency:
                limit: 2
                behavior: QUEUE
            tasks:
              - id: hold_pause
                type: org.flow.plugin.core.flow.Pause
              - id: complete_step
                type: org.flow.plugin.core.debug.Return
                format: "done"
            """;
        harness.flowService().create(session, yaml);

        int totalStarts = 6;
        CountDownLatch ready = new CountDownLatch(totalStarts);
        CountDownLatch fire = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(totalStarts);
        List<Execution> created = new ArrayList<>();
        try {
            List<Future<Execution>> futures = new ArrayList<>();
            for (int i = 0; i < totalStarts; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    fire.await(5, TimeUnit.SECONDS);
                    return harness.executionService().create(session, flowId, null, Map.of());
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            fire.countDown();
            for (Future<Execution> future : futures) {
                created.add(future.get(15, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        // 驱动全部事件收敛：前 2 个进入 PAUSED，其余 4 个保持 QUEUED
        harness.drainAll();

        List<ExecutionEnvelope> envelopes = new ArrayList<>();
        for (Execution exec : created) {
            envelopes.add(harness.executionRepository().loadEnvelope(tenantId, exec.getId()).orElseThrow());
        }

        List<ExecutionEnvelope> pausedEnvs = envelopes.stream()
            .filter(env -> env.execution().getState().getCurrent() == State.Type.PAUSED)
            .toList();
        List<ExecutionEnvelope> queuedEnvs = envelopes.stream()
            .filter(env -> env.execution().getState().getCurrent() == State.Type.QUEUED)
            .sorted(Comparator.comparingLong(ExecutionEnvelope::queuedSeq))
            .toList();

        // 验证并发占槽绝不超限 + PAUSED 持续占槽（CON-01 / CON-05）
        assertThat(pausedEnvs).hasSize(2);
        assertThat(queuedEnvs).hasSize(4);
        assertThat(harness.executionRepository().countActiveForFlow(tenantId, flowId)).isEqualTo(2);
        assertThat(queuedEnvs)
            .extracting(ExecutionEnvelope::queuedSeq)
            .containsExactly(1L, 2L, 3L, 4L);
        assertThat(queuedEnvs).allSatisfy(env -> assertThat(env.execution().getTaskRunList()).isEmpty());

        // CON-02: 终止排在第 2 位（queuedSeq=2）的排队实例 -> 立即 KILLED、零步骤、不占槽、不阻塞后继
        String q1Id = queuedEnvs.get(0).execution().getId();
        String q2KilledId = queuedEnvs.get(1).execution().getId();
        String q3Id = queuedEnvs.get(2).execution().getId();
        String q4Id = queuedEnvs.get(3).execution().getId();

        Execution killedQueued = harness.executionService().kill(session, q2KilledId);
        harness.drainAll();
        assertThat(killedQueued.getState().getCurrent()).isEqualTo(State.Type.KILLED);
        ExecutionEnvelope killedEnv = harness.executionRepository().loadEnvelope(tenantId, q2KilledId).orElseThrow();
        assertThat(killedEnv.queuedSeq()).isNull();
        assertThat(killedEnv.execution().getTaskRunList()).isEmpty();
        assertThat(harness.executionRepository().countActiveForFlow(tenantId, flowId)).isEqualTo(2);
        harness.assertGlobalInvariants(tenantId, q2KilledId);

        // 释放第一个 PAUSED 实例 -> 仅 q1（queuedSeq=1）按序出队进入 PAUSED，q3/q4 仍排队
        resumeSinglePaused(session, pausedEnvs.get(0).execution().getId(), "hold_pause");
        assertThat(loadState(tenantId, pausedEnvs.get(0).execution().getId())).isEqualTo(State.Type.SUCCESS);
        assertThat(loadState(tenantId, q1Id)).isEqualTo(State.Type.PAUSED);
        assertThat(loadState(tenantId, q3Id)).isEqualTo(State.Type.QUEUED);
        assertThat(loadState(tenantId, q4Id)).isEqualTo(State.Type.QUEUED);
        assertThat(harness.executionRepository().countActiveForFlow(tenantId, flowId)).isEqualTo(2);

        // 释放第二个 PAUSED 实例 -> 自动跳过已 KILLED 的 q2，精准唤醒 q3（queuedSeq=3）
        resumeSinglePaused(session, pausedEnvs.get(1).execution().getId(), "hold_pause");
        assertThat(loadState(tenantId, q3Id)).isEqualTo(State.Type.PAUSED);
        assertThat(loadState(tenantId, q4Id)).isEqualTo(State.Type.QUEUED);
        assertThat(harness.executionRepository().countActiveForFlow(tenantId, flowId)).isEqualTo(2);

        // 释放 q1 -> 唤醒 q4（queuedSeq=4）
        resumeSinglePaused(session, q1Id, "hold_pause");
        assertThat(loadState(tenantId, q4Id)).isEqualTo(State.Type.PAUSED);
        assertThat(harness.executionRepository().countActiveForFlow(tenantId, flowId)).isEqualTo(2);

        // 释放剩余 q3 与 q4 -> 全部收敛且活跃数为 0
        resumeSinglePaused(session, q3Id, "hold_pause");
        resumeSinglePaused(session, q4Id, "hold_pause");
        assertThat(harness.executionRepository().countActiveForFlow(tenantId, flowId)).isEqualTo(0);

        for (Execution exec : created) {
            harness.assertGlobalInvariants(tenantId, exec.getId());
        }
    }

    /**
     * 覆盖 {@code CON-03}、{@code CON-04}、{@code CON-06}、{@code CON-07}：
     * 验证 {@code CANCEL} 与 {@code FAIL} 超限策略直接收敛且零步骤、不影响活跃实例；
     * 验证失败原位重启（{@code restart}）与指定重放（{@code replay}）受流程级并发限流约束；
     * 验证多企业同名限流流程并发配额完全独立互不干扰。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void con03_con04_con06_con07_cancelFailRestartReplayQuotaAndTenantIsolation() throws Exception {
        String tenantA = "t_con03_a_" + StringUtil.newId();
        String tenantB = "t_con03_b_" + StringUtil.newId();
        HostSession sessionA = RealPostgresFlowScenarioHarness.session(tenantA, "actor-a");
        HostSession sessionB = RealPostgresFlowScenarioHarness.session(tenantB, "actor-b");

        // CON-03: CANCEL 超限策略
        String cancelFlowYaml = """
            id: cancel_limit_flow
            variables:
              concurrency:
                limit: 1
                behavior: CANCEL
            tasks:
              - id: p1
                type: org.flow.plugin.core.flow.Pause
              - id: end
                type: org.flow.plugin.core.debug.Return
                format: "ok"
            """;
        harness.flowService().create(sessionA, cancelFlowYaml);
        Execution activeCancel = harness.executionService().create(sessionA, "cancel_limit_flow", null, Map.of());
        harness.drainAll();
        assertThat(loadState(tenantA, activeCancel.getId())).isEqualTo(State.Type.PAUSED);

        Execution overflowCancelled = harness.executionService().create(sessionA, "cancel_limit_flow", null, Map.of());
        harness.drainAll();
        Execution cancelledReloaded = harness.executionService().findById(sessionA, overflowCancelled.getId()).orElseThrow();
        assertThat(cancelledReloaded.getState().getCurrent()).isEqualTo(State.Type.CANCELLED);
        assertThat(cancelledReloaded.getTaskRunList()).isEmpty();
        assertThat(loadState(tenantA, activeCancel.getId())).isEqualTo(State.Type.PAUSED);
        resumeSinglePaused(sessionA, activeCancel.getId(), "p1");
        harness.assertGlobalInvariants(tenantA, activeCancel.getId());
        harness.assertGlobalInvariants(tenantA, overflowCancelled.getId());

        // CON-04 & CON-07: FAIL 超限策略 + 企业 A/B 配额独立
        String failFlowYaml = cancelFlowYaml.replace("cancel_limit_flow", "fail_limit_flow")
            .replace("behavior: CANCEL", "behavior: FAIL");
        harness.flowService().create(sessionA, failFlowYaml);
        harness.flowService().create(sessionB, failFlowYaml);

        Execution activeA = harness.executionService().create(sessionA, "fail_limit_flow", null, Map.of());
        harness.drainAll();
        assertThat(loadState(tenantA, activeA.getId())).isEqualTo(State.Type.PAUSED);

        // 企业 A 超限直接 FAILED 零步骤
        Execution overflowFailA = harness.executionService().create(sessionA, "fail_limit_flow", null, Map.of());
        harness.drainAll();
        Execution failAReloaded = harness.executionService().findById(sessionA, overflowFailA.getId()).orElseThrow();
        assertThat(failAReloaded.getState().getCurrent()).isEqualTo(State.Type.FAILED);
        assertThat(failAReloaded.getTaskRunList()).isEmpty();

        // CON-07: 企业 A 已占满配额，但企业 B 同名流程完全不受影响正常启动并收敛
        Execution activeB = harness.executionService().create(sessionB, "fail_limit_flow", null, Map.of());
        harness.drainAll();
        assertThat(loadState(tenantB, activeB.getId())).isEqualTo(State.Type.PAUSED);
        resumeSinglePaused(sessionB, activeB.getId(), "p1");
        assertThat(loadState(tenantB, activeB.getId())).isEqualTo(State.Type.SUCCESS);
        resumeSinglePaused(sessionA, activeA.getId(), "p1");
        harness.assertGlobalInvariants(tenantA, activeA.getId());
        harness.assertGlobalInvariants(tenantA, overflowFailA.getId());
        harness.assertGlobalInvariants(tenantB, activeB.getId());

        // CON-06: restart 与 replay 同样受流程级并发限流约束（limit=1, behavior=QUEUE）
        String probeKey = "con06_probe_" + StringUtil.newId();
        AtomicInteger callSeq = new AtomicInteger(0);
        ScenarioProbeTask.register(probeKey, (invocation, nodeCtx, runCtx) -> {
            int seq = callSeq.incrementAndGet();
            if (seq == 1) {
                throw new IllegalStateException("first-run-fails");
            }
            return Map.of("ok", true, "seq", seq);
        });
        try {
            String restartReplayYaml = """
                id: con06_limited_flow
                variables:
                  concurrency:
                    limit: 1
                    behavior: QUEUE
                inputs:
                  - id: mode
                    type: STRING
                    defaults: "normal"
                tasks:
                  - id: gate
                    type: org.flow.plugin.core.flow.Pause
                    runIf: "{{ inputs.mode == 'hold' }}"
                  - id: flaky_step
                    type: %s
                    probeKey: "%s"
                """.formatted(ScenarioProbeTask.class.getName(), probeKey);
            harness.flowService().create(sessionA, restartReplayYaml);

            // 1. 先跑出一条失败实例 failedSource（占用后即进入终态释放名额）
            Execution failedSource = harness.executionService().create(
                sessionA, "con06_limited_flow", null, Map.of("mode", "normal")
            );
            harness.drainAll();
            Execution failedSnapshot = harness.executionService().findById(sessionA, failedSource.getId()).orElseThrow();
            assertThat(failedSnapshot.getState().getCurrent()).isEqualTo(State.Type.FAILED);
            String failedTaskRunId = findTaskRun(failedSnapshot, "flaky_step").getId();

            // 2. 启动一条占槽实例 holder 停在 Pause（活跃数 = 1）
            Execution holder = harness.executionService().create(
                sessionA, "con06_limited_flow", null, Map.of("mode", "hold")
            );
            harness.drainAll();
            assertThat(loadState(tenantA, holder.getId())).isEqualTo(State.Type.PAUSED);

            // 3. 在占满配额时先发起 replay（基于 failedSource 重放，不修改源实例）-> 必须受限落为 QUEUED，绝不突破上限 1
            Execution queuedReplay = harness.executionService().replay(sessionA, failedSource.getId(), failedTaskRunId, null);
            harness.drainAll();
            assertThat(queuedReplay.getState().getCurrent()).isEqualTo(State.Type.QUEUED);
            assertThat(harness.executionRepository().countActiveForFlow(tenantA, "con06_limited_flow")).isEqualTo(1);

            // 4. 在占满配额时再对原位仍为 FAILED 的 failedSource 发起 restart -> 同样受限落为 QUEUED
            Execution queuedRestart = harness.executionService().restart(sessionA, failedSource.getId(), null);
            harness.drainAll();
            assertThat(queuedRestart.getState().getCurrent()).isEqualTo(State.Type.QUEUED);
            assertThat(harness.executionRepository().countActiveForFlow(tenantA, "con06_limited_flow")).isEqualTo(1);

            // 5. 释放 holder -> queuedReplay 与 queuedRestart 按序依次出队并全部收敛 SUCCESS
            resumeSinglePaused(sessionA, holder.getId(), "gate");
            assertThat(loadState(tenantA, holder.getId())).isEqualTo(State.Type.SUCCESS);
            assertThat(loadState(tenantA, queuedReplay.getId())).isEqualTo(State.Type.SUCCESS);
            assertThat(loadState(tenantA, failedSource.getId())).isEqualTo(State.Type.SUCCESS);
            assertThat(harness.executionRepository().countActiveForFlow(tenantA, "con06_limited_flow")).isEqualTo(0);

            harness.assertGlobalInvariants(tenantA, holder.getId());
            harness.assertGlobalInvariants(tenantA, failedSource.getId());
            harness.assertGlobalInvariants(tenantA, queuedReplay.getId());
        } finally {
            ScenarioProbeTask.unregister(probeKey);
        }
    }

    /**
     * 恢复指定实例中处于暂停状态的单个暂停节点并驱动事件队列收敛。
     *
     * @param session 操作者会话
     * @param executionId 执行实例编号
     * @param pauseTaskId 暂停步骤标识
     */
    private void resumeSinglePaused(HostSession session, String executionId, String pauseTaskId) {
        Execution paused = harness.executionService().findById(session, executionId).orElseThrow();
        String pauseTaskRunId = paused.getTaskRunList().stream()
            .filter(run -> pauseTaskId.equals(run.getTaskId()) && run.getState().getCurrent() == State.Type.PAUSED)
            .findFirst()
            .orElseThrow(() -> new AssertionError("No PAUSED taskRun for " + pauseTaskId + " in " + executionId))
            .getId();
        harness.executionService().resume(session, executionId, pauseTaskRunId, Map.of());
        harness.drainAll();
    }

    /**
     * 从真实数据库读取指定执行实例的当前状态枚举。
     *
     * @param tenantId 企业标识
     * @param executionId 执行实例编号
     * @return 当前状态
     */
    private State.Type loadState(String tenantId, String executionId) {
        return harness.executionRepository().loadEnvelope(tenantId, executionId)
            .orElseThrow()
            .execution()
            .getState()
            .getCurrent();
    }

    /**
     * 在执行快照中查找指定步骤标识对应的 {@link TaskRun}。
     *
     * @param execution 执行快照
     * @param taskId 步骤标识
     * @return 匹配的 {@link TaskRun}
     */
    private static TaskRun findTaskRun(Execution execution, String taskId) {
        return execution.getTaskRunList().stream()
            .filter(run -> taskId.equals(run.getTaskId()))
            .findFirst()
            .orElseThrow(() -> new AssertionError("Missing taskRun for taskId=" + taskId));
    }
}
