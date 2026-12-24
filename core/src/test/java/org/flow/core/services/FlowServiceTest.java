package org.flow.core.services;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import org.flow.core.models.flows.FlowSource;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.GenericFlow;
import org.flow.core.models.validations.ValidateConstraintViolation;
import org.flow.core.plugins.PluginClassAndMetadata;
import org.flow.core.plugins.PluginRegistry;
import org.flow.core.plugins.RegisteredPlugin;
import org.flow.core.runtime.events.CronSyncEvent;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.persistence.TriggerRepository;
import org.flow.core.runtime.ports.FlowTransportPort;
import org.flow.core.validations.FlowValidationService;
import org.flow.plugin.api.Plugin;
import org.flow.plugin.core.log.Log;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.paas.session.Session;
import org.paas.session.SessionUser;

import jakarta.validation.ConstraintViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link FlowService} 与 {@link FlowCatalogService}/{@link PluginService} 公开门面单元测试：
 * 覆盖可信会话与伪造租户剥离、同企业唯一冲突、防篡改 ID、乐观锁快败、草稿/正式版与 {@code CRON_SYNC} 同步边界。
 */
class FlowServiceTest {
    private static final long FIXED_NOW = 1_735_000_000_000L;
    private static final String VALID_SCHEDULE_YAML = """
        id: order_sync
        tenantId: forged-tenant
        namespace: legacy.ignored
        tasks:
          - id: log_step
            type: org.flow.plugin.core.log.Log
            message: "hello"
        triggers:
          - id: daily_cron
            type: org.flow.plugin.core.trigger.Schedule
            cron: "0 9 * * *"
        """;

    private FlowValidationService validationService;
    private FlowDefinitionRepository flowDefinitionRepository;
    private TriggerRepository triggerRepository;
    private FlowTransportPort transportPort;
    private FlowParsingService parsingService;
    private FlowService flowService;
    private HostSession session;

    /** 测试用宿主用户。 */
    static class HostUser extends SessionUser {
    }

    /** 测试用宿主会话（企业仅由 Session 持有）。 */
    static class HostSession extends Session<HostUser> {
        /**
         * 返回会话企业标识。
         *
         * @return 企业标识
         */
        @Override
        public String getCompanyId() {
            return companyId;
        }
    }

    /**
     * 初始化纯内存测试替身与可控时钟。
     */
    @BeforeEach
    void setUp() {
        validationService = FlowValidationService.standalone();
        flowDefinitionRepository = mock(FlowDefinitionRepository.class);
        triggerRepository = mock(TriggerRepository.class);
        transportPort = mock(FlowTransportPort.class);
        parsingService = new FlowParsingService();
        when(flowDefinitionRepository.findAllPublishedFlowsWithoutSource("tenant-a")).thenReturn(List.of());

        flowService = new FlowService(
            validationService,
            flowDefinitionRepository,
            triggerRepository,
            transportPort,
            parsingService,
            null,
            FlowClock.fixed(FIXED_NOW),
            null
        );
        session = createSession("tenant-a", "actor-1");
    }

    /**
     * 构造测试用可信会话。
     *
     * @param companyId 企业标识
     * @param actorId 操作者标识
     * @return 宿主会话实例
     */
    private static HostSession createSession(String companyId, String actorId) {
        HostSession hostSession = new HostSession();
        HostUser user = new HostUser();
        user.setId(actorId);
        user.setCompanyId("ignored-user-company");
        hostSession.setUser(user);
        hostSession.setCompanyId(companyId);
        return hostSession;
    }

    /**
     * 验证空会话、空白企业与空白操作者均被同步拒绝，绝不触碰仓储与传输端口（DEF-10 / SEC-03）。
     */
    @Test
    void rejectsInvalidSessionBeforeTouchingRepositories() {
        HostSession blankCompany = createSession(" ", "actor-1");
        HostSession blankActor = createSession("tenant-a", " ");

        assertThatThrownBy(() -> flowService.create(null, VALID_SCHEDULE_YAML))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> flowService.create(blankCompany, VALID_SCHEDULE_YAML))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> flowService.create(blankActor, VALID_SCHEDULE_YAML))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> flowService.update(blankActor, "order_sync", 1, VALID_SCHEDULE_YAML))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> flowService.delete(blankActor, "order_sync"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> flowService.findById(blankActor, "order_sync"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> flowService.findAll(blankActor))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> flowService.validate(blankActor, List.of()))
            .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(flowDefinitionRepository, triggerRepository, transportPort);
    }

    /**
     * 验证正式版创建会强制剥离伪造租户、同事务写入 triggers 配置并同步发布 CRON_SYNC（DEF-01 / DEF-09）。
     *
     * @throws Exception 解析或校验异常
     */
    @Test
    @SuppressWarnings("unchecked")
    void createPublishedStripsForgedTenantUpsertsTriggersAndPublishesCronSync() throws Exception {
        when(flowDefinitionRepository.create(any(FlowWithSource.class))).thenAnswer(invocation -> {
            FlowWithSource input = invocation.getArgument(0);
            return input.toBuilder().revision(1).build();
        });

        FlowWithSource created = flowService.create(session, VALID_SCHEDULE_YAML);

        assertThat(created.getTenantId()).isEqualTo("tenant-a");
        assertThat(created.getId()).isEqualTo("order_sync");
        assertThat(created.getRevision()).isEqualTo(1);
        assertThat(created.isDraft()).isFalse();

        ArgumentCaptor<List<TriggerRecord>> triggerCaptor = ArgumentCaptor.forClass(List.class);
        verify(triggerRepository).upsertConfigs(eq("tenant-a"), eq("order_sync"), triggerCaptor.capture());
        assertThat(triggerCaptor.getValue()).hasSize(1);
        TriggerRecord config = triggerCaptor.getValue().getFirst();
        assertThat(config.temporalScheduleId()).isEqualTo("flow-cron:tenant-a:order_sync:daily_cron");
        assertThat(config.disabled()).isFalse();
        assertThat(config.statePayload()).containsEntry("cron", "0 9 * * *");

        ArgumentCaptor<CronSyncEvent> syncCaptor = ArgumentCaptor.forClass(CronSyncEvent.class);
        verify(transportPort).publishCronSync(syncCaptor.capture());
        assertThat(syncCaptor.getValue().tenantId()).isEqualTo("tenant-a");
        assertThat(syncCaptor.getValue().flowId()).isEqualTo("order_sync");
        assertThat(syncCaptor.getValue().revision()).isEqualTo(1);
        assertThat(syncCaptor.getValue().disabled()).isFalse();
        assertThat(syncCaptor.getValue().deleted()).isFalse();
    }

    /**
     * 验证草稿创建不触发 triggers 覆盖且绝不发送 CRON_SYNC（DEF-06）。
     *
     * @throws Exception 解析异常
     */
    @Test
    void createDraftSkipsTriggerUpsertAndCronSync() throws Exception {
        String draftYaml = """
            id: draft_flow
            tasks: []
            """;
        GenericFlow draftFlow = GenericFlow.fromYaml("forged-tenant", draftYaml)
            .toBuilder()
            .draft(true)
            .build();
        when(flowDefinitionRepository.create(any(FlowWithSource.class))).thenAnswer(invocation -> {
            FlowWithSource input = invocation.getArgument(0);
            return input.toBuilder().revision(1).build();
        });

        FlowWithSource saved = flowService.create(session, draftFlow);

        assertThat(saved.getTenantId()).isEqualTo("tenant-a");
        assertThat(saved.isDraft()).isTrue();
        verify(triggerRepository, never()).upsertConfigs(any(), any(), any());
        verify(transportPort, never()).publishCronSync(any());
    }

    /**
     * 验证同企业同名流程冲突直接抛出 FlowConflictException 且不发送 CRON_SYNC（DEF-02）。
     */
    @Test
    void createPropagatesDuplicateFlowConflict() {
        when(flowDefinitionRepository.create(any(FlowWithSource.class)))
            .thenThrow(FlowConflictException.duplicateFlow("tenant-a", "order_sync"));

        assertThatThrownBy(() -> flowService.create(session, VALID_SCHEDULE_YAML))
            .isInstanceOf(FlowConflictException.class);
        verify(transportPort, never()).publishCronSync(any());
    }

    /**
     * 验证更新时若 YAML 中 id 与 targetFlowId 不一致立即抛出 ConstraintViolationException（DEF-05）。
     */
    @Test
    void updateRejectsTamperedFlowId() {
        assertThatThrownBy(() -> flowService.update(session, "different_id", 1, VALID_SCHEDULE_YAML))
            .isInstanceOf(ConstraintViolationException.class);

        verify(flowDefinitionRepository, never()).update(any(FlowWithSource.class), eq(1));
        verifyNoInteractions(triggerRepository, transportPort);
    }

    /**
     * 验证更新时乐观锁版本冲突快败抛出 FlowConflictException 不重试（DEF-04）。
     */
    @Test
    void updatePropagatesRevisionConflictWithoutRetry() {
        when(flowDefinitionRepository.update(any(FlowWithSource.class), eq(1)))
            .thenThrow(FlowConflictException.revisionConflict("tenant-a", "order_sync", 1));

        assertThatThrownBy(() -> flowService.update(session, "order_sync", 1, VALID_SCHEDULE_YAML))
            .isInstanceOf(FlowConflictException.class);

        verify(flowDefinitionRepository).update(any(FlowWithSource.class), eq(1));
        verify(transportPort, never()).publishCronSync(any());
    }

    /**
     * 验证更新禁用状态时同事务禁用触发器并同步发布 disabled=true 的 CRON_SYNC。
     *
     * @throws Exception 解析异常
     */
    @Test
    @SuppressWarnings("unchecked")
    void updateDisabledFlowSyncsDisabledTriggersAndCronSync() throws Exception {
        String disabledYaml = """
            id: order_sync
            disabled: true
            tasks:
              - id: log_step
                type: org.flow.plugin.core.log.Log
                message: "hello"
            triggers:
              - id: daily_cron
                type: org.flow.plugin.core.trigger.Schedule
                cron: "0 9 * * *"
            """;
        when(flowDefinitionRepository.update(any(FlowWithSource.class), eq(1))).thenAnswer(invocation -> {
            FlowWithSource input = invocation.getArgument(0);
            return input.toBuilder().revision(2).build();
        });

        FlowWithSource updated = flowService.update(session, "order_sync", 1, disabledYaml);

        assertThat(updated.getRevision()).isEqualTo(2);
        assertThat(updated.isDisabled()).isTrue();
        ArgumentCaptor<List<TriggerRecord>> triggerCaptor = ArgumentCaptor.forClass(List.class);
        verify(triggerRepository).upsertConfigs(eq("tenant-a"), eq("order_sync"), triggerCaptor.capture());
        assertThat(triggerCaptor.getValue().getFirst().disabled()).isTrue();

        ArgumentCaptor<CronSyncEvent> syncCaptor = ArgumentCaptor.forClass(CronSyncEvent.class);
        verify(transportPort).publishCronSync(syncCaptor.capture());
        assertThat(syncCaptor.getValue().disabled()).isTrue();
        assertThat(syncCaptor.getValue().deleted()).isFalse();
    }

    /**
     * 验证删除不存在流程抛 NoSuchElementException，存在时软删流程、禁用触发器并发布 deleted=true 的 CRON_SYNC。
     */
    @Test
    void deleteSoftDeletesFlowDisablesTriggersAndPublishesCronSync() throws Exception {
        when(flowDefinitionRepository.delete("tenant-a", "missing")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> flowService.delete(session, "missing"))
            .isInstanceOf(NoSuchElementException.class);

        FlowWithSource published = parsingService.parse("tenant-a", VALID_SCHEDULE_YAML, true)
            .toBuilder()
            .revision(3)
            .build();
        FlowWithSource deletedSnapshot = published.toBuilder()
            .revision(4)
            .deleted(true)
            .disabled(true)
            .build();
        when(flowDefinitionRepository.findLatestPublished("tenant-a", "order_sync"))
            .thenReturn(Optional.of(published));
        when(flowDefinitionRepository.delete("tenant-a", "order_sync")).thenReturn(Optional.of(deletedSnapshot));

        FlowWithSource deleted = flowService.delete(session, "order_sync");

        assertThat(deleted.isDeleted()).isTrue();
        assertThat(deleted.getRevision()).isEqualTo(4);
        verify(triggerRepository).upsertConfigs(eq("tenant-a"), eq("order_sync"), any());
        ArgumentCaptor<CronSyncEvent> syncCaptor = ArgumentCaptor.forClass(CronSyncEvent.class);
        verify(transportPort).publishCronSync(syncCaptor.capture());
        assertThat(syncCaptor.getValue().revision()).isEqualTo(4);
        assertThat(syncCaptor.getValue().deleted()).isTrue();
        assertThat(syncCaptor.getValue().disabled()).isTrue();
    }

    /**
     * 验证跨草稿删除时仅依据正式版禁用 triggers（不被最新草稿覆盖），仅含草稿的流程删除不触碰 triggers 且不发 CRON_SYNC（#33 P1-18）。
     *
     * @throws Exception 解析异常
     */
    @Test
    @SuppressWarnings("unchecked")
    void deleteAcrossDraftUsesPublishedTriggersAndDraftOnlyDeleteSkipsTriggers() throws Exception {
        // 情形 1：v1 为含定时触发器的正式版，v2 为无触发器的草稿；删除快照基于 v2 但必须按 v1 禁用定时触发器
        FlowWithSource publishedV1 = parsingService.parse("tenant-a", VALID_SCHEDULE_YAML, true)
            .toBuilder()
            .revision(1)
            .draft(false)
            .build();
        FlowWithSource deletedFromDraftHead = FlowWithSource.builder()
            .tenantId("tenant-a")
            .id("order_sync")
            .revision(3)
            .draft(false)
            .disabled(true)
            .deleted(true)
            .triggers(List.of())
            .tasks(List.of())
            .build();
        when(flowDefinitionRepository.findLatestPublished("tenant-a", "order_sync"))
            .thenReturn(Optional.of(publishedV1));
        when(flowDefinitionRepository.delete("tenant-a", "order_sync"))
            .thenReturn(Optional.of(deletedFromDraftHead));

        flowService.delete(session, "order_sync");

        ArgumentCaptor<List<TriggerRecord>> triggerCaptor = ArgumentCaptor.forClass(List.class);
        verify(triggerRepository).upsertConfigs(eq("tenant-a"), eq("order_sync"), triggerCaptor.capture());
        assertThat(triggerCaptor.getValue()).hasSize(1);
        assertThat(triggerCaptor.getValue().getFirst().triggerId()).isEqualTo("daily_cron");
        assertThat(triggerCaptor.getValue().getFirst().disabled()).isTrue();

        // 情形 2：仅存在草稿（无正式版）时删除绝不误覆盖 triggers 表，也不发送 CRON_SYNC
        FlowWithSource draftDeleted = FlowWithSource.builder()
            .tenantId("tenant-a")
            .id("draft_only")
            .revision(2)
            .draft(false)
            .disabled(true)
            .deleted(true)
            .tasks(List.of())
            .build();
        when(flowDefinitionRepository.findLatestPublished("tenant-a", "draft_only")).thenReturn(Optional.empty());
        when(flowDefinitionRepository.delete("tenant-a", "draft_only")).thenReturn(Optional.of(draftDeleted));

        flowService.delete(session, "draft_only");

        verify(triggerRepository, never()).upsertConfigs(eq("tenant-a"), eq("draft_only"), any());
        verify(transportPort, never()).publishCronSync(
            org.mockito.ArgumentMatchers.argThat(event -> "draft_only".equals(event.flowId()))
        );
    }

    /**
     * 验证默认查询跳过草稿（DEF-06），显式指定版本号可查历史或草稿，且静态 validate 正常输出违规诊断。
     */
    @Test
    void queryDefaultsSkipDraftsAndValidateReportsIssues() {
        FlowWithSource published = FlowWithSource.builder()
            .tenantId("tenant-a")
            .id("order_sync")
            .revision(2)
            .draft(false)
            .tasks(List.of())
            .build();
        FlowWithSource draftRev3 = published.toBuilder().revision(3).draft(true).build();

        when(flowDefinitionRepository.findLatestPublished("tenant-a", "order_sync"))
            .thenReturn(Optional.of(published));
        when(flowDefinitionRepository.findByRevision("tenant-a", "order_sync", 3))
            .thenReturn(Optional.of(draftRev3));
        when(flowDefinitionRepository.findAll("tenant-a", false)).thenReturn(List.of(published));

        assertThat(flowService.findById(session, "order_sync")).contains(published);
        assertThat(flowService.findById(session, "order_sync", null)).contains(published);
        assertThat(flowService.findById(session, "order_sync", 3)).contains(draftRev3);
        assertThat(flowService.findAll(session)).containsExactly(published);

        String invalidYaml = """
            id: bad_flow
            tasks: []
            """;
        List<ValidateConstraintViolation> violations = flowService.validate(
            session,
            List.of(
                new FlowSource("ok.yml", VALID_SCHEDULE_YAML),
                new FlowSource("bad.yml", invalidYaml)
            )
        );
        assertThat(violations).hasSize(2);
        assertThat(violations.get(0).getConstraints()).isNull();
        assertThat(violations.get(1).getConstraints()).isNotBlank();
    }

    /**
     * 验证 FlowCatalogService 与兼容门面 PluginService 委托查询及参数校验语义一致。
     */
    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void catalogAndPluginServiceDelegateCleanly() {
        PluginRegistry registry = mock(PluginRegistry.class);
        RegisteredPlugin bundle = mock(RegisteredPlugin.class);
        when(registry.plugins()).thenReturn(List.of(bundle));
        when(bundle.allClassGrouped()).thenReturn(Map.of("tasks", (List) List.of(Log.class)));
        PluginClassAndMetadata<Plugin> meta = mock(PluginClassAndMetadata.class);
        when(meta.type()).thenReturn((Class) Log.class);
        when(registry.findMetadataByIdentifier(Log.class.getName())).thenReturn(Optional.of(meta));
        when(registry.getAllVersionsForType(Log.class.getName())).thenReturn(List.of("1.0.0"));

        FlowCatalogService catalogService = new FlowCatalogService(registry, null);
        PluginService pluginService = new PluginService(catalogService);

        assertThat(pluginService.plugins()).containsExactly(bundle);
        assertThat(pluginService.plugin(Log.class.getName())).contains(meta);
        assertThat(pluginService.versions(Log.class.getName())).containsExactly("1.0.0");
        assertThat(catalogService.listTypes("tasks", null, null)).containsExactly(meta);
        assertThat(catalogService.propertiesSchema(Log.class.getName())).isPresent();
        assertThatThrownBy(() -> pluginService.plugin(" ")).isInstanceOf(IllegalArgumentException.class);
    }
}
