package org.flow.core.scenarios;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import org.flow.core.exceptions.FlowProcessingException;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.FlowSource;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.GenericFlow;
import org.flow.core.models.flows.State;
import org.flow.core.models.validations.ValidateConstraintViolation;
import org.flow.core.runtime.events.CronSyncEvent;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.scenarios.RealPostgresFlowScenarioHarness.HostSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.paas.common.util.StringUtil;

import jakarta.validation.ConstraintViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 PostgreSQL 17 持久化场景测试（域 A 定义生命周期与域 I 多企业隔离权限边界）：
 * 完整覆盖 {@code DEF-01} ~ {@code DEF-10}、{@code SEC-01} ~ {@code SEC-03}。
 */
class FlowDefinitionAndSecurityScenarioTest {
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
     * 每个用例开始前清空内存传输记录与待处理队列，保证观测数据零串扰。
     */
    @BeforeEach
    void resetTransport() {
        harness.clearPendingQueues();
        harness.transport().clear();
        harness.timer().clear();
    }

    /**
     * 覆盖 {@code DEF-01}、{@code DEF-02}：
     * 验证合法新建生成版本 1 正式定义、写入触发器并发布 {@code CRON_SYNC}；
     * 验证同企业重名新建同步抛 {@code DUPLICATE_FLOW} 冲突且不覆盖原版；
     * 验证不同企业允许创建同名流程且彼此完全独立。
     *
     * @throws Exception 当 YAML 解析或流程操作异常时抛出
     */
    @Test
    void def01_def02_createPublishedFlowAndRejectSameTenantDuplicate() throws Exception {
        String tenantA = "t_def01_a_" + StringUtil.newId();
        String tenantB = "t_def01_b_" + StringUtil.newId();
        HostSession sessionA = RealPostgresFlowScenarioHarness.session(tenantA, "actor-a");
        HostSession sessionB = RealPostgresFlowScenarioHarness.session(tenantB, "actor-b");
        String flowId = "order_pipeline";

        String yamlV1 = """
            id: order_pipeline
            tasks:
              - id: step_ok
                type: org.flow.plugin.core.debug.Return
                format: "v1-ok"
            triggers:
              - id: morning_cron
                type: org.flow.plugin.core.trigger.Schedule
                cron: "0 9 * * *"
            """;

        FlowWithSource createdA = harness.flowService().create(sessionA, yamlV1);
        assertThat(createdA.getTenantId()).isEqualTo(tenantA);
        assertThat(createdA.getId()).isEqualTo(flowId);
        assertThat(createdA.getRevision()).isEqualTo(1);
        assertThat(createdA.isDraft()).isFalse();
        assertThat(createdA.isDisabled()).isFalse();
        assertThat(createdA.isDeleted()).isFalse();

        // 真实 PG 回读校验定义、列表、triggers 配置与 CRON_SYNC 事件
        assertThat(harness.flowService().findById(sessionA, flowId))
            .isPresent()
            .get()
            .extracting(FlowWithSource::getRevision, FlowWithSource::getTenantId)
            .containsExactly(1, tenantA);
        assertThat(harness.flowService().findAll(sessionA))
            .extracting(FlowWithSource::getId)
            .containsExactly(flowId);

        List<TriggerRecord> triggersA = harness.triggerRepository().findAllConfigsByFlow(tenantA, flowId);
        assertThat(triggersA).hasSize(1);
        assertThat(triggersA.getFirst().triggerId()).isEqualTo("morning_cron");
        assertThat(triggersA.getFirst().disabled()).isFalse();
        assertThat(harness.transport().cronSyncEvents())
            .anyMatch(evt -> tenantA.equals(evt.tenantId())
                && flowId.equals(evt.flowId())
                && evt.revision() == 1
                && !evt.disabled()
                && !evt.deleted());

        // DEF-02: 同企业重名新建拒绝且不新增版本或额外 CRON_SYNC
        int cronSyncBeforeDup = harness.transport().cronSyncEvents().size();
        assertThatThrownBy(() -> harness.flowService().create(sessionA, yamlV1))
            .isInstanceOf(FlowConflictException.class)
            .extracting(ex -> ((FlowConflictException) ex).conflictType())
            .isEqualTo(FlowConflictException.ConflictType.DUPLICATE_FLOW);
        assertThat(harness.flowRepository().findByRevision(tenantA, flowId, 2, true)).isEmpty();
        assertThat(harness.transport().cronSyncEvents()).hasSize(cronSyncBeforeDup);

        // 跨企业同名新建允许且完全隔离
        FlowWithSource createdB = harness.flowService().create(sessionB, yamlV1);
        assertThat(createdB.getTenantId()).isEqualTo(tenantB);
        assertThat(createdB.getRevision()).isEqualTo(1);
    }

    /**
     * 覆盖 {@code DEF-03}：
     * 验证空步骤列表、非法流程标识格式、同流程重名步骤、DAG 成环、DAG 引用不存在前置步骤与非法 Cron 表达式，
     * 在创建入口均被零污染校验管线同步拦截且数据库零持久化残留，且 {@code validate()} 准确返回诊断。
     */
    @Test
    void def03_rejectInvalidFlowDefinitionsIncludingEmptyDuplicateDagCycleAndMissingDep() {
        String tenantId = "t_def03_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-1");

        String emptyTasksYaml = """
            id: invalid_empty
            tasks: []
            """;
        String badFlowIdYaml = """
            id: "invalid flow id!"
            tasks:
              - id: t1
                type: org.flow.plugin.core.debug.Return
                format: "ok"
            """;
        String duplicateTaskIdYaml = """
            id: invalid_dup_task
            tasks:
              - id: same_step
                type: org.flow.plugin.core.debug.Return
                format: "a"
              - id: same_step
                type: org.flow.plugin.core.debug.Return
                format: "b"
            """;
        String dagCycleYaml = """
            id: invalid_dag_cycle
            tasks:
              - id: dag_root
                type: org.flow.plugin.core.flow.Dag
                tasks:
                  - task:
                      id: node_a
                      type: org.flow.plugin.core.debug.Return
                      format: "a"
                    dependsOn:
                      - node_b
                  - task:
                      id: node_b
                      type: org.flow.plugin.core.debug.Return
                      format: "b"
                    dependsOn:
                      - node_a
            """;
        String dagMissingDepYaml = """
            id: invalid_dag_missing_dep
            tasks:
              - id: dag_root
                type: org.flow.plugin.core.flow.Dag
                tasks:
                  - task:
                      id: node_a
                      type: org.flow.plugin.core.debug.Return
                      format: "a"
                    dependsOn:
                      - ghost_upstream
            """;
        String badCronYaml = """
            id: invalid_cron
            tasks:
              - id: t1
                type: org.flow.plugin.core.debug.Return
                format: "ok"
            triggers:
              - id: bad_sched
                type: org.flow.plugin.core.trigger.Schedule
                cron: "not-a-valid-cron"
            """;

        assertThatThrownBy(() -> harness.flowService().create(session, emptyTasksYaml))
            .isInstanceOf(ConstraintViolationException.class);
        assertThatThrownBy(() -> harness.flowService().create(session, badFlowIdYaml))
            .isInstanceOf(ConstraintViolationException.class);
        assertThatThrownBy(() -> harness.flowService().create(session, duplicateTaskIdYaml))
            .isInstanceOf(ConstraintViolationException.class);
        assertThatThrownBy(() -> harness.flowService().create(session, dagCycleYaml))
            .isInstanceOf(ConstraintViolationException.class);
        assertThatThrownBy(() -> harness.flowService().create(session, dagMissingDepYaml))
            .isInstanceOf(ConstraintViolationException.class);
        assertThatThrownBy(() -> harness.flowService().create(session, badCronYaml))
            .isInstanceOf(ConstraintViolationException.class);

        // 验证数据库零落盘残留
        assertThat(harness.flowService().findAll(session)).isEmpty();
        assertThat(harness.transport().cronSyncEvents()).isEmpty();

        // 验证静态 validate 批量返回每条诊断且不入库
        List<ValidateConstraintViolation> report = harness.flowService().validate(
            session,
            List.of(
                new FlowSource("empty.yml", emptyTasksYaml),
                new FlowSource("dup.yml", duplicateTaskIdYaml),
                new FlowSource("cycle.yml", dagCycleYaml),
                new FlowSource("missing.yml", dagMissingDepYaml),
                new FlowSource("cron.yml", badCronYaml)
            )
        );
        assertThat(report).hasSize(5);
        assertThat(report).allSatisfy(item -> assertThat(item.getConstraints()).isNotBlank());
        assertThat(harness.flowService().findAll(session)).isEmpty();
    }

    /**
     * 覆盖 {@code DEF-04}、{@code DEF-05}：
     * 验证更新生成严格递增版本并完整保留全部历史版本；
     * 验证乐观锁基线版本过期时同步快败抛 {@code REVISION_CONFLICT} 不重试且零脏写；
     * 验证显式 {@code targetFlowId} 与 YAML 内 {@code id} 不一致时同步拒绝防篡改。
     *
     * @throws Exception 当解析或更新异常时抛出
     */
    @Test
    void def04_def05_updateIncrementsRevisionEnforcesOptimisticLockAndBlocksTargetIdTampering() throws Exception {
        String tenantId = "t_def04_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-1");

        String v1Yaml = """
            id: billing_flow
            tasks:
              - id: step1
                type: org.flow.plugin.core.debug.Return
                format: "version-1"
            """;
        String v2Yaml = """
            id: billing_flow
            tasks:
              - id: step1
                type: org.flow.plugin.core.debug.Return
                format: "version-2"
            """;
        String otherFlowYaml = """
            id: inventory_flow
            tasks:
              - id: step1
                type: org.flow.plugin.core.debug.Return
                format: "inventory-v1"
            """;

        FlowWithSource v1 = harness.flowService().create(session, v1Yaml);
        harness.flowService().create(session, otherFlowYaml);
        assertThat(v1.getRevision()).isEqualTo(1);

        FlowWithSource v2 = harness.flowService().update(session, "billing_flow", 1, v2Yaml);
        assertThat(v2.getRevision()).isEqualTo(2);

        // 历史版本 1 与最新正式版 2 均可精确查回
        assertThat(harness.flowService().findById(session, "billing_flow"))
            .isPresent().get().extracting(FlowWithSource::getRevision).isEqualTo(2);
        assertThat(harness.flowService().findById(session, "billing_flow", 1))
            .isPresent().get().extracting(FlowWithSource::getSource).asString().contains("version-1");
        assertThat(harness.flowService().findById(session, "billing_flow", 2))
            .isPresent().get().extracting(FlowWithSource::getSource).asString().contains("version-2");

        // DEF-04: 乐观锁过期（expectedRevision=1 而当前最新为 2）同步快败不重试
        assertThatThrownBy(() -> harness.flowService().update(session, "billing_flow", 1, v2Yaml))
            .isInstanceOf(FlowConflictException.class)
            .extracting(ex -> ((FlowConflictException) ex).conflictType())
            .isEqualTo(FlowConflictException.ConflictType.REVISION_CONFLICT);
        assertThat(harness.flowRepository().findByRevision(tenantId, "billing_flow", 3, true)).isEmpty();

        // DEF-05: targetFlowId=billing_flow 但 YAML 内 id=inventory_flow 必须拦截，双方流程版本零变更
        assertThatThrownBy(() -> harness.flowService().update(session, "billing_flow", 2, otherFlowYaml))
            .isInstanceOf(ConstraintViolationException.class);
        assertThat(harness.flowService().findById(session, "billing_flow"))
            .isPresent().get().extracting(FlowWithSource::getRevision).isEqualTo(2);
        assertThat(harness.flowService().findById(session, "inventory_flow"))
            .isPresent().get().extracting(FlowWithSource::getRevision).isEqualTo(1);
    }

    /**
     * 覆盖 {@code DEF-06}：
     * 验证草稿版本（含未完善空步骤草稿）可递增保存，默认最新查询、列表、无版本启动及定时触发
     * 均自动跳过草稿而命中最新正式版，且草稿不覆盖 {@code triggers} 表、不发布 {@code CRON_SYNC}。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void def06_draftVersionDoesNotInterfereWithLatestPublishedQueriesStartsOrCronTriggers() throws Exception {
        String tenantId = "t_def06_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-1");
        String flowId = "draft_isolated_flow";

        String publishedV1Yaml = """
            id: draft_isolated_flow
            tasks:
              - id: produce
                type: org.flow.plugin.core.debug.Return
                format: "from-published-v1"
            outputs:
              - id: result
                type: STRING
                value: "{{ outputs.produce.value }}"
            triggers:
              - id: hourly_cron
                type: org.flow.plugin.core.trigger.Schedule
                cron: "0 * * * *"
            """;
        FlowWithSource v1 = harness.flowService().create(session, publishedV1Yaml);
        assertThat(v1.getRevision()).isEqualTo(1);
        int cronSyncAfterV1 = harness.transport().cronSyncEvents().size();

        // 保存未完善的草稿 v2（无触发器且 tasks 为空）
        String unfinishedDraftV2Yaml = """
            id: draft_isolated_flow
            tasks: []
            """;
        GenericFlow draftV2Req = GenericFlow.fromYaml(tenantId, unfinishedDraftV2Yaml)
            .toBuilder()
            .draft(true)
            .build();
        FlowWithSource draftV2 = harness.flowService().update(session, flowId, 1, draftV2Req);
        assertThat(draftV2.getRevision()).isEqualTo(2);
        assertThat(draftV2.isDraft()).isTrue();

        // 保存草稿绝不发送 CRON_SYNC 且不破坏 v1 的 triggers 配置
        assertThat(harness.transport().cronSyncEvents()).hasSize(cronSyncAfterV1);
        List<TriggerRecord> triggersAfterDraft = harness.triggerRepository().findAllConfigsByFlow(tenantId, flowId);
        assertThat(triggersAfterDraft).hasSize(1);
        assertThat(triggersAfterDraft.getFirst().disabled()).isFalse();

        // 默认查询与列表均跳过草稿命中 v1；显式指定版本 2 可查回草稿
        assertThat(harness.flowService().findById(session, flowId))
            .isPresent().get().extracting(FlowWithSource::getRevision, FlowWithSource::isDraft).containsExactly(1, false);
        assertThat(harness.flowService().findAll(session))
            .extracting(FlowWithSource::getRevision).containsExactly(1);
        assertThat(harness.flowService().findById(session, flowId, 2))
            .isPresent().get().extracting(FlowWithSource::getRevision, FlowWithSource::isDraft).containsExactly(2, true);

        // 无版本号启动与定时触发均自动绑定正式版 v1 并成功收敛
        Execution manualExec = harness.executionService().create(session, flowId, null, Map.of());
        harness.drainAll();
        assertThat(manualExec.getFlowRevision()).isEqualTo(1);
        assertThat(harness.executionService().getOutputs(session, manualExec.getId()))
            .containsEntry("result", "from-published-v1");
        harness.assertGlobalInvariants(tenantId, manualExec.getId());

        String cronExecId = harness.fireCron(tenantId, flowId, "hourly_cron", Map.of());
        Execution cronExec = harness.executionService().findById(session, cronExecId).orElseThrow();
        assertThat(cronExec.getFlowRevision()).isEqualTo(1);
        assertThat(cronExec.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(harness.executionService().getOutputs(session, cronExecId))
            .containsEntry("result", "from-published-v1");
        harness.assertGlobalInvariants(tenantId, cronExecId);
    }

    /**
     * 覆盖 {@code DEF-07}：
     * 验证禁用流程联动禁用 {@code triggers} 表并发布 {@code CRON_SYNC(disabled=true)}，拒绝新启动与定时触发，
     * 同时不影响已在途暂停实例继续恢复并收敛至 {@code SUCCESS}；恢复启用后再允许新启动并同步 {@code CRON_SYNC(disabled=false)}。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void def07_disableAndReEnableSyncsCronAndAllowsInFlightExecutionToFinish() throws Exception {
        String tenantId = "t_def07_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-1");
        String flowId = "toggle_flow";

        String enabledYaml = """
            id: toggle_flow
            disabled: false
            tasks:
              - id: wait_step
                type: org.flow.plugin.core.flow.Pause
              - id: after_pause
                type: org.flow.plugin.core.debug.Return
                format: "finished"
            outputs:
              - id: status
                type: STRING
                value: "{{ outputs.after_pause.value }}"
            triggers:
              - id: sched_1
                type: org.flow.plugin.core.trigger.Schedule
                cron: "*/15 * * * *"
            """;
        String disabledYaml = enabledYaml.replace("disabled: false", "disabled: true");

        harness.flowService().create(session, enabledYaml);

        // 先启动一个在途实例，推进至 PAUSED
        Execution inFlight = harness.executionService().create(session, flowId, null, Map.of());
        harness.drainAll();
        Execution paused = harness.executionService().findById(session, inFlight.getId()).orElseThrow();
        assertThat(paused.getState().getCurrent()).isEqualTo(State.Type.PAUSED);

        // 禁用流程 -> triggers 置禁用 + CRON_SYNC(disabled=true)
        harness.transport().clear();
        FlowWithSource disabledFlow = harness.flowService().update(session, flowId, 1, disabledYaml);
        assertThat(disabledFlow.getRevision()).isEqualTo(2);
        assertThat(disabledFlow.isDisabled()).isTrue();
        assertThat(harness.triggerRepository().findConfig(tenantId, flowId, "sched_1"))
            .isPresent().get().extracting(TriggerRecord::disabled).isEqualTo(true);
        assertThat(harness.transport().cronSyncEvents())
            .anyMatch(evt -> flowId.equals(evt.flowId()) && evt.revision() == 2 && evt.disabled() && !evt.deleted());

        // 禁用期间拒绝手动启动与定时触发
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, null, Map.of()))
            .isInstanceOf(IllegalStateException.class);
        String blockedCronId = harness.fireCron(tenantId, flowId, "sched_1", Map.of());
        assertThat(harness.executionService().findById(session, blockedCronId)).isEmpty();

        // 在途实例不受禁用影响，恢复后平稳收敛 SUCCESS
        String pauseTaskRunId = findPausedTaskRunId(paused, "wait_step");
        harness.executionService().resume(session, inFlight.getId(), pauseTaskRunId, Map.of());
        harness.drainAll();
        Execution finished = harness.executionService().findById(session, inFlight.getId()).orElseThrow();
        assertThat(finished.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        assertThat(harness.executionService().getOutputs(session, inFlight.getId()))
            .containsEntry("status", "finished");
        harness.assertGlobalInvariants(tenantId, inFlight.getId());

        // 恢复启用 -> triggers 恢复启用 + CRON_SYNC(disabled=false) + 允许重新启动
        harness.transport().clear();
        FlowWithSource reEnabled = harness.flowService().update(session, flowId, 2, enabledYaml);
        assertThat(reEnabled.getRevision()).isEqualTo(3);
        assertThat(reEnabled.isDisabled()).isFalse();
        assertThat(harness.triggerRepository().findConfig(tenantId, flowId, "sched_1"))
            .isPresent().get().extracting(TriggerRecord::disabled).isEqualTo(false);
        assertThat(harness.transport().cronSyncEvents())
            .anyMatch(evt -> flowId.equals(evt.flowId()) && evt.revision() == 3 && !evt.disabled() && !evt.deleted());

        Execution afterReEnable = harness.executionService().create(session, flowId, null, Map.of());
        harness.drainAll();
        assertThat(harness.executionService().findById(session, afterReEnable.getId()))
            .isPresent().get().extracting(e -> e.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
        harness.executionService().kill(session, afterReEnable.getId());
        harness.drainAll();
        harness.assertGlobalInvariants(tenantId, afterReEnable.getId());
    }

    /**
     * 覆盖 {@code DEF-08}：
     * 验证删除流程时版本号递增且跨草稿依据正式版精准禁用 {@code triggers} 并发布 {@code CRON_SYNC(deleted=true)}，
     * 删除仅含草稿的流程不触碰 {@code triggers} 且不发 {@code CRON_SYNC}；
     * 验证删除后不可查询、拒绝新启动与自动触发，但在途实例仍可完整收敛至 {@code SUCCESS}。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void def08_deleteIncrementsRevisionAcrossDraftDisablesPublishedTriggersAndPreservesInFlight() throws Exception {
        String tenantId = "t_def08_" + StringUtil.newId();
        HostSession session = RealPostgresFlowScenarioHarness.session(tenantId, "actor-1");
        String flowId = "delete_across_draft";

        String v1Yaml = """
            id: delete_across_draft
            tasks:
              - id: pause_gate
                type: org.flow.plugin.core.flow.Pause
              - id: finish_step
                type: org.flow.plugin.core.debug.Return
                format: "survived-delete"
            triggers:
              - id: daily_job
                type: org.flow.plugin.core.trigger.Schedule
                cron: "0 8 * * *"
            """;
        harness.flowService().create(session, v1Yaml);

        // 启动在途实例停在 PAUSED
        Execution inFlight = harness.executionService().create(session, flowId, null, Map.of());
        harness.drainAll();
        Execution paused = harness.executionService().findById(session, inFlight.getId()).orElseThrow();
        assertThat(paused.getState().getCurrent()).isEqualTo(State.Type.PAUSED);

        // 在 v1 之上保存无触发器的草稿 v2
        String draftV2Yaml = """
            id: delete_across_draft
            tasks: []
            """;
        GenericFlow draftV2 = GenericFlow.fromYaml(tenantId, draftV2Yaml).toBuilder().draft(true).build();
        FlowWithSource savedDraft = harness.flowService().update(session, flowId, 1, draftV2);
        assertThat(savedDraft.getRevision()).isEqualTo(2);

        // 删除流程：版本递增到 3，按正式版 v1 禁用 daily_job 触发器并发送 CRON_SYNC(deleted=true)
        harness.transport().clear();
        FlowWithSource deleted = harness.flowService().delete(session, flowId);
        assertThat(deleted.isDeleted()).isTrue();
        assertThat(deleted.getRevision()).isEqualTo(3);

        List<TriggerRecord> disabledConfigs = harness.triggerRepository().findAllConfigsByFlow(tenantId, flowId);
        assertThat(disabledConfigs).hasSize(1);
        assertThat(disabledConfigs.getFirst().triggerId()).isEqualTo("daily_job");
        assertThat(disabledConfigs.getFirst().disabled()).isTrue();
        assertThat(harness.transport().cronSyncEvents())
            .anyMatch(evt -> flowId.equals(evt.flowId()) && evt.revision() == 3 && evt.deleted() && evt.disabled());

        // 删除后列表与默认查询不可见，新启动与定时触发一律拒绝
        assertThat(harness.flowService().findById(session, flowId)).isEmpty();
        assertThat(harness.flowService().findAll(session)).isEmpty();
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, null, Map.of()))
            .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> harness.executionService().create(session, flowId, 1, Map.of()))
            .isInstanceOf(NoSuchElementException.class);
        String blockedCronId = harness.fireCron(tenantId, flowId, "daily_job", Map.of());
        assertThat(harness.executionService().findById(session, blockedCronId)).isEmpty();

        // 已在途实例不受删除影响，仍可恢复并收敛 SUCCESS
        String pauseRunId = findPausedTaskRunId(paused, "pause_gate");
        harness.executionService().resume(session, inFlight.getId(), pauseRunId, Map.of());
        harness.drainAll();
        Execution finished = harness.executionService().findById(session, inFlight.getId()).orElseThrow();
        assertThat(finished.getState().getCurrent()).isEqualTo(State.Type.SUCCESS);
        harness.assertGlobalInvariants(tenantId, inFlight.getId());

        // 验证仅含草稿的流程删除不触碰 triggers 表且不发 CRON_SYNC
        harness.transport().clear();
        String draftOnlyId = "draft_only_flow";
        GenericFlow draftOnly = GenericFlow.fromYaml(tenantId, "id: draft_only_flow\ntasks: []\n")
            .toBuilder()
            .draft(true)
            .build();
        harness.flowService().create(session, draftOnly);
        FlowWithSource deletedDraftOnly = harness.flowService().delete(session, draftOnlyId);
        assertThat(deletedDraftOnly.isDeleted()).isTrue();
        assertThat(deletedDraftOnly.getRevision()).isEqualTo(2);
        assertThat(harness.triggerRepository().findAllConfigsByFlow(tenantId, draftOnlyId)).isEmpty();
        assertThat(harness.transport().cronSyncEvents()).isEmpty();
    }

    /**
     * 覆盖 {@code DEF-09}、{@code DEF-10}、{@code SEC-03}：
     * 验证 YAML 内夹带伪造 {@code tenantId} 时强制剥离并落入会话所属企业；
     * 验证空会话、空白企业标识、空白操作者标识在 {@link org.flow.core.services.FlowService} 与
     * {@link org.flow.core.services.ExecutionService} 全部公开入口均被同步拒绝且零副作用。
     *
     * @throws Exception 当解析或创建异常时抛出
     */
    @Test
    void def09_def10_sec03_stripsForgedTenantAndRejectsInvalidSessionsAcrossAllPublicEntries() throws Exception {
        String realTenant = "t_real_" + StringUtil.newId();
        String forgedTenant = "t_forged_" + StringUtil.newId();
        HostSession realSession = RealPostgresFlowScenarioHarness.session(realTenant, "actor-real");
        HostSession forgedSession = RealPostgresFlowScenarioHarness.session(forgedTenant, "actor-forged");

        String forgedYaml = """
            id: forged_guard_flow
            tenantId: %s
            tasks:
              - id: step1
                type: org.flow.plugin.core.debug.Return
                format: "safe"
            """.formatted(forgedTenant);

        FlowWithSource created = harness.flowService().create(realSession, forgedYaml);
        assertThat(created.getTenantId()).isEqualTo(realTenant);
        assertThat(harness.flowService().findById(realSession, "forged_guard_flow")).isPresent();
        assertThat(harness.flowService().findById(forgedSession, "forged_guard_flow")).isEmpty();
        assertThat(harness.flowRepository().findAll(forgedTenant, true)).isEmpty();

        // SEC-03: 空会话、空白 tenantId、空白 actorId 全入口同步拦截
        HostSession blankTenant = RealPostgresFlowScenarioHarness.rawSession("   ", "actor-1");
        HostSession nullTenant = RealPostgresFlowScenarioHarness.rawSession(null, "actor-1");
        HostSession blankActor = RealPostgresFlowScenarioHarness.rawSession(realTenant, " ");
        HostSession nullActor = RealPostgresFlowScenarioHarness.rawSession(realTenant, null);
        List<HostSession> invalidSessions = List.of(blankTenant, nullTenant, blankActor, nullActor);

        assertThatThrownBy(() -> harness.flowService().create(null, forgedYaml))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> harness.executionService().create(null, "forged_guard_flow", null, Map.of()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> harness.executionService().pause(null, "any-exec"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> harness.executionService().resume(null, "any-exec", Map.of()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> harness.executionService().kill(null, "any-exec"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> harness.executionService().restart(null, "any-exec", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> harness.executionService().replay(null, "any-exec", null, null))
            .isInstanceOf(IllegalArgumentException.class);

        for (HostSession bad : invalidSessions) {
            assertThatThrownBy(() -> harness.flowService().create(bad, forgedYaml))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.flowService().update(bad, "forged_guard_flow", 1, forgedYaml))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.flowService().delete(bad, "forged_guard_flow"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.flowService().findById(bad, "forged_guard_flow"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.flowService().findAll(bad))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.flowService().validate(bad, List.of()))
                .isInstanceOf(IllegalArgumentException.class);

            assertThatThrownBy(() -> harness.executionService().create(bad, "forged_guard_flow", null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.executionService().findById(bad, "any-exec"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.executionService().findByFlowId(bad, "forged_guard_flow", 0, 10))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.executionService().getOutputs(bad, "any-exec"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.executionService().findNodeTraces(bad, "any-exec"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.executionService().pause(bad, "any-exec"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.executionService().resume(bad, "any-exec", null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.executionService().kill(bad, "any-exec"))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.executionService().restart(bad, "any-exec", null))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> harness.executionService().replay(bad, "any-exec", null, null))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    /**
     * 覆盖 {@code DEF-10}、{@code SEC-01}、{@code SEC-02}：
     * 验证企业 A 与企业 B 使用相同流程标识与相同自定义执行编号时完全隔离、零串扰；
     * 验证跨企业读写与全套控制操作（查/改/删定义，查实例/输出/轨迹/暂停/恢复/终止/重启/重放）一律同步拒绝，
     * 且目标企业定义、执行状态、轨迹与输出零变更。
     *
     * @throws Exception 当解析或流程操作异常时抛出
     */
    @Test
    void sec01_sec02_def10_crossTenantReadWriteAndControlCompletelyIsolated() throws Exception {
        String tenantA = "t_sec_a_" + StringUtil.newId();
        String tenantB = "t_sec_b_" + StringUtil.newId();
        HostSession sessionA = RealPostgresFlowScenarioHarness.session(tenantA, "actor-a");
        HostSession sessionB = RealPostgresFlowScenarioHarness.session(tenantB, "actor-b");

        String sharedFlowId = "shared_business_flow";
        String sharedCustomExecId = "biz-order-2026-001";

        String yamlA = """
            id: shared_business_flow
            inputs:
              - id: secretTag
                type: STRING
            tasks:
              - id: produce
                type: org.flow.plugin.core.debug.Return
                format: "A:{{ inputs.secretTag }}"
              - id: approval_pause
                type: org.flow.plugin.core.flow.Pause
              - id: finalize
                type: org.flow.plugin.core.debug.Return
                format: "DONE-A:{{ outputs.produce.value }}"
            outputs:
              - id: finalValue
                type: STRING
                value: "{{ outputs.finalize.value }}"
            """;
        String yamlB = yamlA.replace("A:{{ inputs.secretTag }}", "B:{{ inputs.secretTag }}")
            .replace("DONE-A:", "DONE-B:");

        harness.flowService().create(sessionA, yamlA);
        harness.flowService().create(sessionB, yamlB);

        // 双方使用完全相同的自定义 executionId 启动各自实例并停在 Pause
        Execution execA = harness.executionService().create(
            sessionA, sharedFlowId, null, sharedCustomExecId, Map.of("secretTag", "alpha")
        );
        Execution execB = harness.executionService().create(
            sessionB, sharedFlowId, null, sharedCustomExecId, Map.of("secretTag", "beta")
        );
        harness.drainAll();

        Execution pausedA = harness.executionService().findById(sessionA, sharedCustomExecId).orElseThrow();
        Execution pausedB = harness.executionService().findById(sessionB, sharedCustomExecId).orElseThrow();
        assertThat(pausedA.getState().getCurrent()).isEqualTo(State.Type.PAUSED);
        assertThat(pausedB.getState().getCurrent()).isEqualTo(State.Type.PAUSED);

        // 再建一条仅属于企业 A 的独有流程与独有执行实例，用于验证企业 B 越权读写控制全部拒绝
        String privateFlowId = "tenant_a_only_flow";
        String privateYaml = yamlA.replace("shared_business_flow", privateFlowId);
        harness.flowService().create(sessionA, privateYaml);
        Execution privateExecA = harness.executionService().create(
            sessionA, privateFlowId, null, "priv-exec-a", Map.of("secretTag", "top-secret")
        );
        harness.drainAll();
        Execution privatePausedA = harness.executionService().findById(sessionA, privateExecA.getId()).orElseThrow();
        String privatePauseRunId = findPausedTaskRunId(privatePausedA, "approval_pause");

        // DEF-10: 企业 B 越权查询/更新/删除企业 A 流程定义一律拒绝
        assertThat(harness.flowService().findById(sessionB, privateFlowId)).isEmpty();
        assertThat(harness.flowService().findById(sessionB, privateFlowId, 1)).isEmpty();
        assertThat(harness.flowService().findAll(sessionB))
            .extracting(FlowWithSource::getId)
            .doesNotContain(privateFlowId);
        assertThatThrownBy(() -> harness.flowService().update(sessionB, privateFlowId, 1, privateYaml))
            .isInstanceOf(FlowConflictException.class);
        assertThatThrownBy(() -> harness.flowService().delete(sessionB, privateFlowId))
            .isInstanceOf(NoSuchElementException.class);

        // SEC-02: 企业 B 持企业 A 实例编号与暂停步骤编号发起任意读/控制一律拒绝
        assertThat(harness.executionService().findById(sessionB, privateExecA.getId())).isEmpty();
        assertThat(harness.executionService().findByFlowId(sessionB, privateFlowId, 0, 10)).isEmpty();
        assertThatThrownBy(() -> harness.executionService().getOutputs(sessionB, privateExecA.getId()))
            .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> harness.executionService().findNodeTraces(sessionB, privateExecA.getId()))
            .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> harness.executionService().pause(sessionB, privateExecA.getId()))
            .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> harness.executionService().resume(sessionB, privateExecA.getId(), privatePauseRunId, Map.of()))
            .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> harness.executionService().kill(sessionB, privateExecA.getId()))
            .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> harness.executionService().restart(sessionB, privateExecA.getId(), null))
            .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> harness.executionService().replay(sessionB, privateExecA.getId(), privatePauseRunId, null))
            .isInstanceOf(NoSuchElementException.class);

        // 核验企业 A 私有定义与实例毫发无损，随后正常恢复收敛
        assertThat(harness.flowService().findById(sessionA, privateFlowId))
            .isPresent().get().extracting(FlowWithSource::getRevision).isEqualTo(1);
        Execution stillPausedA = harness.executionService().findById(sessionA, privateExecA.getId()).orElseThrow();
        assertThat(stillPausedA.getState().getCurrent()).isEqualTo(State.Type.PAUSED);

        // 分别恢复企业 A 与企业 B 的同名实例及私有实例，核验各自 outputs 零串扰
        harness.executionService().resume(sessionA, execA.getId(), findPausedTaskRunId(pausedA, "approval_pause"), Map.of());
        harness.executionService().resume(sessionB, execB.getId(), findPausedTaskRunId(pausedB, "approval_pause"), Map.of());
        harness.executionService().resume(sessionA, privateExecA.getId(), privatePauseRunId, Map.of());
        harness.drainAll();

        assertThat(harness.executionService().getOutputs(sessionA, sharedCustomExecId))
            .containsEntry("finalValue", "DONE-A:A:alpha");
        assertThat(harness.executionService().getOutputs(sessionB, sharedCustomExecId))
            .containsEntry("finalValue", "DONE-B:B:beta");
        assertThat(harness.executionService().getOutputs(sessionA, privateExecA.getId()))
            .containsEntry("finalValue", "DONE-A:A:top-secret");

        harness.assertGlobalInvariants(tenantA, sharedCustomExecId);
        harness.assertGlobalInvariants(tenantB, sharedCustomExecId);
        harness.assertGlobalInvariants(tenantA, privateExecA.getId());
    }

    /**
     * 在执行快照中查找指定步骤标识且处于 {@code PAUSED} 状态的 {@link TaskRun} 编号。
     *
     * @param execution 执行快照
     * @param taskId 暂停步骤标识
     * @return 匹配的 {@code taskRunId}
     */
    private static String findPausedTaskRunId(Execution execution, String taskId) {
        Optional<TaskRun> found = execution.getTaskRunList().stream()
            .filter(run -> taskId.equals(run.getTaskId()) && run.getState().getCurrent() == State.Type.PAUSED)
            .findFirst();
        assertThat(found).as("Expected paused taskRun for taskId=%s", taskId).isPresent();
        return found.get().getId();
    }
}
