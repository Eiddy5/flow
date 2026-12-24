package org.flow.core.services;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.fasterxml.jackson.core.JsonProcessingException;

import org.flow.core.exceptions.FlowProcessingException;
import org.flow.core.models.flows.Flow;
import org.flow.core.models.flows.FlowId;
import org.flow.core.models.flows.FlowSource;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.GenericFlow;
import org.flow.core.models.property.Property;
import org.flow.core.models.property.PropertyContext;
import org.flow.core.models.tasks.ExecutableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.models.triggers.AbstractTrigger;
import org.flow.core.models.validations.ManualConstraintViolation;
import org.flow.core.models.validations.ValidateConstraintViolation;
import org.flow.core.plugins.PluginRegistry;
import org.flow.core.runtime.events.CronSyncEvent;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.model.TriggerRecord;
import org.flow.core.runtime.persistence.FlowDefinitionRepository;
import org.flow.core.runtime.persistence.TriggerRepository;
import org.flow.core.runtime.ports.FlowTransportPort;
import org.flow.core.serializers.JacksonMapper;
import org.flow.core.utils.ListUtils;
import org.flow.core.utils.PebbleUtil;
import org.flow.core.validations.FlowValidationService;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.flow.plugin.api.Plugin;
import org.flow.plugin.core.trigger.Schedule;
import org.flow.plugin.core.trigger.ScheduleOnDates;
import org.flow.plugin.core.trigger.Webhook;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.paas.common.util.StringUtil;
import org.paas.session.Session;
import org.paas.session.SessionUser;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;

/**
 * 流程定义公开应用门面：直接接收可信宿主 {@link Session}，强制校验租户与操作者并剥离伪造租户，
 * 编排纯 Java 统一校验（{@link FlowValidationService}）、同事务写 {@code flows} 与 {@code triggers}、
 * 乐观锁快败更新与正式版同步 {@code CRON_SYNC} 投递。
 */
@Singleton
@FlowDatasourceEnabled
@Slf4j
public class FlowService {
    private static final String CRON_SCHEDULE_PREFIX = "flow-cron:";
    private static final String DATE_SCHEDULE_PREFIX = "flow-date:";

    private FlowValidationService flowValidationService;
    private FlowDefinitionRepository flowDefinitionRepository;
    private TriggerRepository triggerRepository;
    private FlowTransportPort flowTransportPort;
    private FlowParsingService flowParsingService;
    private JooqDSLContextWrapper dslContextWrapper;
    private FlowClock clock;
    private PluginRegistry pluginRegistry;

    /**
     * 使用校验服务、流程与触发器仓储、同步传输端口、解析服务、事务包装器与可控时钟构造流程服务门面。
     *
     * @param flowValidationService 零污染统一流程校验服务；不能为 {@code null}
     * @param flowDefinitionRepository {@code flows} 表仓储；不能为 {@code null}
     * @param triggerRepository {@code triggers} 表仓储；不能为 {@code null}
     * @param flowTransportPort 同步消息传输端口（用于发布 {@code CRON_SYNC}）；允许为 {@code null}
     * @param flowParsingService YAML 流程解析服务；不能为 {@code null}
     * @param dslContextWrapper jOOQ 事务包装器（用于同事务写 {@code flows} 与 {@code triggers}）；允许为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     * @param pluginRegistry 可选插件注册表（用于 {@link #validate} 别名迁移提示）；允许为 {@code null}
     * @throws NullPointerException 当核心依赖为 {@code null} 时抛出
     */
    @Inject
    public FlowService(
        FlowValidationService flowValidationService,
        FlowDefinitionRepository flowDefinitionRepository,
        TriggerRepository triggerRepository,
        @Nullable FlowTransportPort flowTransportPort,
        FlowParsingService flowParsingService,
        @Nullable JooqDSLContextWrapper dslContextWrapper,
        FlowClock clock,
        @Nullable PluginRegistry pluginRegistry
    ) {
        this.flowValidationService = Objects.requireNonNull(flowValidationService, "flowValidationService must not be null");
        this.flowDefinitionRepository = Objects.requireNonNull(flowDefinitionRepository, "flowDefinitionRepository must not be null");
        this.triggerRepository = Objects.requireNonNull(triggerRepository, "triggerRepository must not be null");
        this.flowTransportPort = flowTransportPort;
        this.flowParsingService = Objects.requireNonNull(flowParsingService, "flowParsingService must not be null");
        this.dslContextWrapper = dslContextWrapper;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.pluginRegistry = pluginRegistry;
    }

    /**
     * 基于原始 YAML 源码在当前会话企业下创建流程定义（默认正式版），强制剥离 YAML 内伪造租户，
     * 同事务写 {@code flows} 与 {@code triggers}，提交后同步投递 {@code CRON_SYNC}。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话（要求 {@code companyId} 与 {@code user.id} 均非空）
     * @param sourceYaml 流程定义 YAML 源码；不能为 {@code null} 或空白
     * @return 创建成功并分配版本号的流程定义
     * @throws IllegalArgumentException 当会话无效或源码为空白时抛出
     * @throws FlowConflictException 当同企业内已存在同名流程时抛出
     * @throws ConstraintViolationException 当流程结构或字段校验失败时抛出
     * @throws FlowProcessingException 当 YAML 语法解析失败时抛出
     */
    public <S extends Session<U>, U extends SessionUser> FlowWithSource create(S session, String sourceYaml)
        throws FlowProcessingException {
        String tenantId = requireSessionTenant(session);
        requireNonBlankSource(sourceYaml);
        GenericFlow flow = GenericFlow.fromYaml(tenantId, sourceYaml);
        return create(session, flow);
    }

    /**
     * 在当前会话企业下创建流程定义（支持草稿 {@code draft = true} 与正式版），强制以会话企业覆盖伪造租户；
     * 正式版执行严格解析、零污染全量校验与跨流程无条件环路检查，同事务写 {@code flows} 与 {@code triggers}
     * 并同步投递 {@code CRON_SYNC}；草稿允许宽松保存且不写线上触发器、不发送 {@code CRON_SYNC}。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话（要求 {@code companyId} 与 {@code user.id} 均非空）
     * @param flow 待创建的流程对象（保留 {@code draft} 标志，租户强绑会话企业）；不能为 {@code null}
     * @return 创建成功并分配版本号的流程定义
     * @throws IllegalArgumentException 当会话无效、流程对象为空或源码为空白时抛出
     * @throws FlowConflictException 当同企业内已存在同名流程时抛出
     * @throws ConstraintViolationException 当正式版校验或跨流程环路检查失败时抛出
     * @throws FlowProcessingException 当正式版 YAML 解析失败时抛出
     */
    public <S extends Session<U>, U extends SessionUser> FlowWithSource create(S session, GenericFlow flow)
        throws FlowProcessingException {
        String tenantId = requireSessionTenant(session);
        if (flow == null) {
            throw new IllegalArgumentException("flow must not be null");
        }
        String source = requireNonBlankSource(flow.getSource());
        boolean draft = flow.isDraft();

        FlowWithSource candidate = parseAndValidateForSave(tenantId, source, draft, null, flow);
        long now = clock.nowMillis();

        FlowWithSource created = runInTransaction(dsl -> {
            FlowWithSource saved = dsl != null
                ? flowDefinitionRepository.create(dsl, candidate)
                : flowDefinitionRepository.create(candidate);
            if (!saved.isDraft()) {
                List<TriggerRecord> configs = buildTriggerConfigs(saved, now);
                if (dsl != null) {
                    triggerRepository.upsertConfigs(dsl, tenantId, saved.getId(), configs);
                } else {
                    triggerRepository.upsertConfigs(tenantId, saved.getId(), configs);
                }
            }
            return saved;
        });

        if (!created.isDraft()) {
            publishCronSync(created, false);
        }
        return created;
    }

    /**
     * 按目标流程标识与预期版本号执行乐观锁更新：强制校验 {@code targetFlowId == parsed.id} 防篡改，
     * 校验通过后在同事务更新 {@code flows}（乐观锁冲突快败抛 {@link FlowConflictException} 不重试）与 {@code triggers}，
     * 正式版同步投递 {@code CRON_SYNC}（含禁用/恢复状态同步）。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param targetFlowId 目标流程标识；不能为 {@code null} 或空白
     * @param expectedRevision 乐观锁预期基线版本号；必须大于等于 1
     * @param sourceYaml 更新后的 YAML 源码；不能为 {@code null} 或空白
     * @return 更新后的新版本流程定义（版本号递增为 {@code expectedRevision + 1}）
     * @throws IllegalArgumentException 当会话无效、目标标识为空白、版本号小于 1 或源码为空白时抛出
     * @throws ConstraintViolationException 当 YAML 内 {@code id} 与 {@code targetFlowId} 不一致或校验失败时抛出
     * @throws FlowConflictException 当乐观锁版本过期或发生并发编辑冲突时抛出
     * @throws FlowProcessingException 当 YAML 语法解析失败时抛出
     */
    public <S extends Session<U>, U extends SessionUser> FlowWithSource update(
        S session,
        String targetFlowId,
        int expectedRevision,
        String sourceYaml
    ) throws FlowProcessingException {
        String tenantId = requireSessionTenant(session);
        String normalizedTargetFlowId = requireText(targetFlowId, "targetFlowId");
        requireNonBlankSource(sourceYaml);
        GenericFlow flow = GenericFlow.fromYaml(tenantId, sourceYaml);
        return update(session, normalizedTargetFlowId, expectedRevision, flow);
    }

    /**
     * 按目标流程标识与预期版本号更新 {@link GenericFlow} 定义（支持草稿与正式版），强制防篡改与乐观锁快败。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param targetFlowId 目标流程标识；不能为 {@code null} 或空白
     * @param expectedRevision 乐观锁预期基线版本号；必须大于等于 1
     * @param flow 待保存流程对象（保留 {@code draft} 标志，租户强绑会话企业）；不能为 {@code null}
     * @return 更新后的新版本流程定义
     * @throws IllegalArgumentException 当会话无效、参数为空白或版本号非法时抛出
     * @throws ConstraintViolationException 当 {@code id} 被篡改或校验失败时抛出
     * @throws FlowConflictException 当乐观锁版本冲突时抛出
     * @throws FlowProcessingException 当正式版 YAML 解析失败时抛出
     */
    public <S extends Session<U>, U extends SessionUser> FlowWithSource update(
        S session,
        String targetFlowId,
        int expectedRevision,
        GenericFlow flow
    ) throws FlowProcessingException {
        String tenantId = requireSessionTenant(session);
        String normalizedTargetFlowId = requireText(targetFlowId, "targetFlowId");
        if (expectedRevision < 1) {
            throw new IllegalArgumentException("expectedRevision must be >= 1");
        }
        if (flow == null) {
            throw new IllegalArgumentException("flow must not be null");
        }
        String source = requireNonBlankSource(flow.getSource());
        boolean draft = flow.isDraft();

        FlowWithSource candidate = parseAndValidateForSave(tenantId, source, draft, normalizedTargetFlowId, flow);
        long now = clock.nowMillis();

        FlowWithSource updated = runInTransaction(dsl -> {
            FlowWithSource saved = dsl != null
                ? flowDefinitionRepository.update(dsl, candidate, expectedRevision)
                : flowDefinitionRepository.update(candidate, expectedRevision);
            if (!saved.isDraft()) {
                List<TriggerRecord> configs = buildTriggerConfigs(saved, now);
                if (dsl != null) {
                    triggerRepository.upsertConfigs(dsl, tenantId, saved.getId(), configs);
                } else {
                    triggerRepository.upsertConfigs(tenantId, saved.getId(), configs);
                }
            }
            return saved;
        });

        if (!updated.isDraft()) {
            publishCronSync(updated, false);
        }
        return updated;
    }

    /**
     * 兼容重载：基于 YAML 源码自动加载同企业最新未删除版本号并执行更新；流程不存在时抛 {@link NoSuchElementException}。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param sourceYaml 更新后的 YAML 源码；不能为 {@code null} 或空白
     * @return 更新后的新版本流程定义
     * @throws NoSuchElementException 当当前企业内不存在目标流程时抛出
     * @throws FlowConflictException 当并发更新导致基线版本过期时抛出
     * @throws FlowProcessingException 当 YAML 解析失败时抛出
     */
    public <S extends Session<U>, U extends SessionUser> FlowWithSource update(S session, String sourceYaml)
        throws FlowProcessingException {
        String tenantId = requireSessionTenant(session);
        requireNonBlankSource(sourceYaml);
        GenericFlow flow = GenericFlow.fromYaml(tenantId, sourceYaml);
        return update(session, flow);
    }

    /**
     * 兼容重载：基于 {@link GenericFlow} 自动加载同企业最新未删除版本号并执行更新；流程不存在时抛 {@link NoSuchElementException}。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param flow 待更新的流程对象；不能为 {@code null}
     * @return 更新后的新版本流程定义
     * @throws NoSuchElementException 当当前企业内不存在目标流程时抛出
     * @throws FlowConflictException 当并发更新导致基线版本过期时抛出
     * @throws FlowProcessingException 当 YAML 解析失败时抛出
     */
    public <S extends Session<U>, U extends SessionUser> FlowWithSource update(S session, GenericFlow flow)
        throws FlowProcessingException {
        String tenantId = requireSessionTenant(session);
        if (flow == null) {
            throw new IllegalArgumentException("flow must not be null");
        }
        requireNonBlankSource(flow.getSource());
        String flowId = requireText(flow.getId(), "flow.id");
        FlowWithSource latest = flowDefinitionRepository.findLatest(tenantId, flowId)
            .orElseThrow(() -> new NoSuchElementException("流程不存在: " + flowId));
        int currentRevision = latest.getRevision() == null ? 1 : latest.getRevision();
        return update(session, flowId, currentRevision, flow);
    }

    /**
     * 软删除当前会话企业下的指定流程（全部未删版本置 {@code deleted = true} 防旧版复活），
     * 同事务禁用该流程下的全部触发器配置，事务提交后同步投递 {@code CRON_SYNC(deleted = true)}。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param flowId 待删除流程标识；不能为 {@code null} 或空白
     * @return 标记为已删除的最新版本流程快照
     * @throws IllegalArgumentException 当会话无效或 {@code flowId} 为空白时抛出
     * @throws NoSuchElementException 当当前企业下不存在目标流程或已删除时抛出
     */
    public <S extends Session<U>, U extends SessionUser> FlowWithSource delete(S session, String flowId) {
        String tenantId = requireSessionTenant(session);
        String normalizedFlowId = requireText(flowId, "flowId");
        long now = clock.nowMillis();

        DeleteResult deleteResult = runInTransaction(dsl -> {
            Optional<FlowWithSource> publishedBeforeDelete = dsl != null
                ? flowDefinitionRepository.findLatestPublished(dsl, tenantId, normalizedFlowId)
                : flowDefinitionRepository.findLatestPublished(tenantId, normalizedFlowId);
            Optional<FlowWithSource> deletedOpt = dsl != null
                ? flowDefinitionRepository.delete(dsl, tenantId, normalizedFlowId)
                : flowDefinitionRepository.delete(tenantId, normalizedFlowId);
            FlowWithSource snapshot = deletedOpt
                .orElseThrow(() -> new NoSuchElementException("流程不存在: " + normalizedFlowId));
            // 仅依据删除前的最新正式版禁用 triggers，避免仅含草稿或最新为草稿时误覆盖线上触发器配置（#33 P1-18）
            if (publishedBeforeDelete.isPresent()) {
                List<TriggerRecord> disabledTriggers = buildDisabledTriggerConfigs(publishedBeforeDelete.get(), now);
                if (dsl != null) {
                    triggerRepository.upsertConfigs(dsl, tenantId, normalizedFlowId, disabledTriggers);
                } else {
                    triggerRepository.upsertConfigs(tenantId, normalizedFlowId, disabledTriggers);
                }
            }
            return DeleteResult.from(snapshot, publishedBeforeDelete.isPresent());
        });

        if (deleteResult.hadPublished()) {
            publishCronSync(deleteResult.snapshot(), true);
        }
        return deleteResult.snapshot();
    }

    /**
     * 查询当前会话企业下目标流程的最新非草稿正式版本（默认跳过草稿）。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 最新正式版流程定义；不存在、跨企业或仅有草稿时返回 {@link Optional#empty()}
     * @throws IllegalArgumentException 当会话无效或 {@code flowId} 为空白时抛出
     */
    public <S extends Session<U>, U extends SessionUser> Optional<FlowWithSource> findById(S session, String flowId) {
        String tenantId = requireSessionTenant(session);
        String normalizedFlowId = requireText(flowId, "flowId");
        return flowDefinitionRepository.findLatestPublished(tenantId, normalizedFlowId);
    }

    /**
     * 按企业、流程标识与可选版本号查询流程定义：{@code revision == null} 时默认跳过草稿查最新正式版，
     * 指定 {@code revision} 时支持查询历史正式版及草稿版本。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param revision 指定版本号；为 {@code null} 时查最新正式版，非空时必须大于等于 1
     * @return 匹配的流程定义；不存在或跨企业时返回 {@link Optional#empty()}
     * @throws IllegalArgumentException 当会话无效、{@code flowId} 为空白或版本号小于 1时抛出
     */
    public <S extends Session<U>, U extends SessionUser> Optional<FlowWithSource> findById(
        S session,
        String flowId,
        @Nullable Integer revision
    ) {
        String tenantId = requireSessionTenant(session);
        String normalizedFlowId = requireText(flowId, "flowId");
        if (revision == null) {
            return flowDefinitionRepository.findLatestPublished(tenantId, normalizedFlowId);
        }
        return flowDefinitionRepository.findByRevision(tenantId, normalizedFlowId, revision);
    }

    /**
     * 查询当前会话企业下全部未删除流程的最新正式版本列表（默认跳过草稿）。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @return 按流程标识升序排列的最新正式版列表；无记录时返回空列表
     * @throws IllegalArgumentException 当会话无效时抛出
     */
    public <S extends Session<U>, U extends SessionUser> List<FlowWithSource> findAll(S session) {
        String tenantId = requireSessionTenant(session);
        return flowDefinitionRepository.findAll(tenantId, false);
    }

    /**
     * 在当前会话企业下批量静态校验流程 YAML 源码（不写入数据库、不发布事件），返回每份源码的校验诊断。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 可信宿主会话
     * @param flowSources 待校验源码列表；不能为 {@code null}
     * @return 按输入顺序排列的校验诊断结果列表；输入为空时返回空列表
     * @throws IllegalArgumentException 当会话无效或 {@code flowSources} 为 {@code null} 时抛出
     */
    public <S extends Session<U>, U extends SessionUser> List<ValidateConstraintViolation> validate(
        S session,
        List<FlowSource> flowSources
    ) {
        String tenantId = requireSessionTenant(session);
        if (flowSources == null) {
            throw new IllegalArgumentException("flowSources must not be null");
        }
        List<ValidateConstraintViolation> results = new ArrayList<>(flowSources.size());
        int index = 0;
        for (FlowSource flowSource : flowSources) {
            ValidateConstraintViolation.ValidateConstraintViolationBuilder<?, ?> builder = ValidateConstraintViolation.builder();
            builder.index(index++);
            builder.filename(flowSource.filename());
            try {
                String source = flowSource.content();
                FlowWithSource parsed = flowParsingService.parse(tenantId, source, true);
                builder.flow(parsed.getId());
                if (parsed.getRevision() != null) {
                    int latestRevision = flowDefinitionRepository.findLatest(tenantId, parsed.getId())
                        .map(FlowWithSource::getRevision)
                        .orElse(0);
                    builder.outdated(!parsed.getRevision().equals(latestRevision + 1));
                }
                builder.infos(relocations(source).stream()
                    .map(relocation -> relocation.from() + " is replaced by " + relocation.to())
                    .toList());

                flowValidationService.validateFlow(parsed, null, tenantId);
                throwOnCyclicDependency(parsed, tenantId);
            } catch (ConstraintViolationException e) {
                builder.constraints(formatValidationError(e.getMessage()));
            } catch (FlowProcessingException e) {
                if (e.getCause() instanceof ConstraintViolationException cve) {
                    builder.constraints(formatValidationError(cve.getMessage()));
                } else {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    builder.constraints("Unable to validate the flow: " + cause.getMessage());
                }
            } catch (RuntimeException e) {
                log.error("Unable to validate flow source {}", flowSource.filename(), e);
                builder.constraints("Unable to validate the flow: " + e.getMessage());
            }
            results.add(builder.build());
        }
        return List.copyOf(results);
    }

    /**
     * 扫描源码中已迁移到新规范类名的插件别名提示列表。
     *
     * @param flowSource YAML 源码文本；为空时返回空列表
     * @return 插件别名迁移提示列表
     */
    public List<Relocation> relocations(String flowSource) {
        if (pluginRegistry == null || flowSource == null || flowSource.isBlank()) {
            return Collections.emptyList();
        }
        try {
            Map<String, Class<?>> aliases = new HashMap<>();
            pluginRegistry.plugins().forEach(plugin ->
                plugin.getAliases().values().forEach(entry -> aliases.putIfAbsent(entry.getKey(), entry.getValue()))
            );
            Map<String, Object> parsedMap = JacksonMapper.ofYaml().readValue(flowSource, JacksonMapper.MAP_TYPE_REFERENCE);
            return collectRelocations(aliases, parsedMap);
        } catch (JsonProcessingException e) {
            return Collections.emptyList();
        }
    }

    /**
     * 扫描流程中使用了弃用插件类型或弃用别名的步骤诊断列表。
     *
     * @param flow 待扫描流程定义；不能为 {@code null}
     * @return 弃用步骤诊断不可变列表
     */
    public List<TaskDeprecation> findDeprecatedTasks(Flow flow) {
        if (pluginRegistry == null || flow == null) {
            return Collections.emptyList();
        }
        List<TaskDeprecation> results = new ArrayList<>();
        for (Task task : flow.allTasksWithChilds()) {
            String taskType = task.getType();
            pluginRegistry.findMetadataByIdentifier(taskType).ifPresent(metadata -> {
                if (metadata.alias() != null) {
                    boolean replacementDeprecated = Plugin.isDeprecated(metadata.type());
                    results.add(TaskDeprecation.from(
                        task.getId(),
                        taskType,
                        replacementDeprecated ? null : metadata.type().getName()
                    ));
                } else if (Plugin.isDeprecated(metadata.type())) {
                    results.add(TaskDeprecation.from(task.getId(), taskType, null));
                }
            });
        }
        return List.copyOf(results);
    }

    /**
     * 校验前解析并规范化待保存的流程定义，剥离伪造租户并在正式版上执行完整零污染校验与环路检测。
     *
     * @param tenantId 可信会话企业标识
     * @param source 流程 YAML 源码
     * @param draft 是否为草稿版本
     * @param expectedTargetFlowId 更新时的目标流程标识（新建时为 {@code null}）
     * @param rawFlow 原始 {@link GenericFlow}（供草稿兜底使用）
     * @return 租户已强绑且通过校验的 {@link FlowWithSource}
     * @throws FlowProcessingException 正式版 YAML 解析失败时抛出
     */
    private FlowWithSource parseAndValidateForSave(
        String tenantId,
        String source,
        boolean draft,
        @Nullable String expectedTargetFlowId,
        GenericFlow rawFlow
    ) throws FlowProcessingException {
        if (!draft) {
            FlowWithSource parsed = flowParsingService.parse(tenantId, source, true)
                .toBuilder()
                .tenantId(tenantId)
                .draft(false)
                .deleted(false)
                .source(source)
                .build();
            flowValidationService.validateFlow(parsed, expectedTargetFlowId, tenantId);
            throwOnCyclicDependency(parsed, tenantId);
            return parsed;
        }

        // 草稿允许保存未完备或语法瑕疵内容，但仍强制绑定可信租户并阻止更新篡改 flowId
        try {
            FlowWithSource lenient = flowParsingService.parse(tenantId, source, false)
                .toBuilder()
                .tenantId(tenantId)
                .draft(true)
                .deleted(false)
                .source(source)
                .build();
            verifyTargetFlowIdMatch(lenient, expectedTargetFlowId);
            return lenient;
        } catch (FlowProcessingException | RuntimeException parseFailure) {
            String draftFlowId = rawFlow.getId();
            if (draftFlowId == null || draftFlowId.isBlank()) {
                throw new IllegalArgumentException("Draft flow must declare a non-blank id", parseFailure);
            }
            FlowWithSource fallback = FlowWithSource.builder()
                .tenantId(tenantId)
                .id(draftFlowId)
                .disabled(rawFlow.isDisabled())
                .draft(true)
                .deleted(false)
                .tasks(List.of())
                .source(source)
                .build();
            verifyTargetFlowIdMatch(fallback, expectedTargetFlowId);
            return fallback;
        }
    }

    /**
     * 校验草稿更新时目标流程标识未被源码篡改（{@code DEF-05}）。
     *
     * @param flow 待保存流程
     * @param expectedTargetFlowId 目标流程标识；新建时为 {@code null}
     * @throws ConstraintViolationException 当 {@code id} 与 {@code expectedTargetFlowId} 不一致时抛出
     */
    private static void verifyTargetFlowIdMatch(FlowWithSource flow, @Nullable String expectedTargetFlowId) {
        if (expectedTargetFlowId == null) {
            return;
        }
        if (!expectedTargetFlowId.equals(flow.getId())) {
            throw new ConstraintViolationException(
                Collections.singleton(
                    ManualConstraintViolation.of(
                        "Flow id '" + flow.getId() + "' does not match targetFlowId '" + expectedTargetFlowId + "'",
                        flow,
                        FlowWithSource.class,
                        "id",
                        flow.getId()
                    )
                )
            );
        }
    }

    /**
     * 检测本次保存是否会与同企业其他正式流程构成无条件跨流程递归环路。
     *
     * @param flow 待保存的正式流程
     * @param tenantId 企业标识
     * @throws ConstraintViolationException 检测到跨流程无条件环路时抛出
     */
    private void throwOnCyclicDependency(FlowWithSource flow, String tenantId) {
        String root = FlowId.uidWithoutRevision(tenantId, flow.getId());
        Map<String, List<String>> edges = new HashMap<>();
        Map<String, String> displayNames = new HashMap<>();

        List<FlowWithSource> existingFlows = flowDefinitionRepository.findAllPublishedFlowsWithoutSource(tenantId);
        for (FlowWithSource candidate : ListUtils.emptyOnNull(existingFlows)) {
            if (candidate == null || candidate.isDraft() || candidate.isDeleted()) {
                continue;
            }
            String candidateUid = FlowId.uidWithoutRevision(tenantId, candidate.getId());
            if (candidateUid.equals(root)) {
                continue;
            }
            addUnconditionalEdges(candidate, tenantId, edges, displayNames);
        }
        addUnconditionalEdges(flow, tenantId, edges, displayNames);

        if (ListUtils.isEmpty(edges.get(root))) {
            return;
        }

        List<String> path = new ArrayList<>();
        path.add(root);
        Set<String> visiting = new HashSet<>();
        visiting.add(root);
        if (findPathToRoot(root, root, edges, path, visiting, new HashSet<>())) {
            StringBuilder cycle = new StringBuilder();
            for (int i = 0; i < path.size(); i++) {
                if (i > 0) {
                    cycle.append(" -> ");
                }
                cycle.append(displayNames.getOrDefault(path.get(i), path.get(i)));
            }
            throw new ConstraintViolationException(
                Collections.singleton(
                    ManualConstraintViolation.of(
                        "Cyclic flow dependency detected: " + cycle + ". Saving this flow would create an execution loop.",
                        flow,
                        FlowWithSource.class,
                        "flow",
                        cycle.toString()
                    )
                )
            );
        }
    }

    /**
     * 收集单个流程向同企业其他流程贡献的无条件子流程与上游触发有向边。
     *
     * @param flow 流程定义
     * @param tenantId 企业标识
     * @param edges 有向邻接表
     * @param displayNames 节点展示名映射
     */
    private static void addUnconditionalEdges(
        Flow flow,
        String tenantId,
        Map<String, List<String>> edges,
        Map<String, String> displayNames
    ) {
        String from = FlowId.uidWithoutRevision(tenantId, flow.getId());
        displayNames.put(from, flow.getId());

        for (Task task : ListUtils.emptyOnNull(flow.allTasksWithChilds())) {
            if (!(task instanceof ExecutableTask<?> executableTask)) {
                continue;
            }
            if (Boolean.TRUE.equals(task.getDisabled()) || (task.getRunIf() != null && !"true".equals(task.getRunIf()))) {
                continue;
            }
            ExecutableTask.SubflowId subflowId = executableTask.subflowId();
            if (subflowId == null || subflowId.flowId() == null || PebbleUtil.containsOpeningBlockDelimiter(subflowId.flowId())) {
                continue;
            }
            String to = FlowId.uidWithoutRevision(tenantId, subflowId.flowId());
            edges.computeIfAbsent(from, ignored -> new ArrayList<>()).add(to);
            displayNames.putIfAbsent(to, subflowId.flowId());
        }

        for (AbstractTrigger trigger : ListUtils.emptyOnNull(flow.getTriggers())) {
            if (!(trigger instanceof org.flow.plugin.core.trigger.Flow flowTrigger)) {
                continue;
            }
            if (flowTrigger.isDisabled() || (flowTrigger.getWhen() != null && !"true".equals(flowTrigger.getWhen()))) {
                continue;
            }
            for (org.flow.plugin.core.trigger.Flow.Dependency dep : ListUtils.emptyOnNull(flowTrigger.getDependsOn())) {
                if (dep.getFlowId() == null) {
                    continue;
                }
                if (dep.getWhen() != null && !Property.ofValue("true").equals(dep.getWhen())) {
                    continue;
                }
                String depFrom = FlowId.uidWithoutRevision(tenantId, dep.getFlowId());
                edges.computeIfAbsent(depFrom, ignored -> new ArrayList<>()).add(from);
                displayNames.putIfAbsent(depFrom, dep.getFlowId());
            }
        }
    }

    /**
     * 深度优先搜索从当前节点回到根节点的有向路径。
     *
     * @param current 当前节点
     * @param root 根节点
     * @param edges 邻接表
     * @param path 当前路径
     * @param visiting 正在访问集合
     * @param deadEnds 已确认无回路死胡同集合
     * @return 找到回到 {@code root} 的路径返回 {@code true}，否则返回 {@code false}
     */
    private static boolean findPathToRoot(
        String current,
        String root,
        Map<String, List<String>> edges,
        List<String> path,
        Set<String> visiting,
        Set<String> deadEnds
    ) {
        for (String next : ListUtils.emptyOnNull(edges.get(current))) {
            if (next.equals(root)) {
                path.add(next);
                return true;
            }
            if (visiting.contains(next) || deadEnds.contains(next)) {
                continue;
            }
            visiting.add(next);
            path.add(next);
            if (findPathToRoot(next, root, edges, path, visiting, deadEnds)) {
                return true;
            }
            path.remove(path.size() - 1);
            visiting.remove(next);
            deadEnds.add(next);
        }
        return false;
    }

    /**
     * 将正式版流程的触发器定义转换为 {@code triggers} 表的 {@code CONFIG} 记录列表。
     *
     * @param flow 已持久化的正式版流程定义
     * @param now 当前 UTC 毫秒时间戳
     * @return 配置型 {@link TriggerRecord} 列表
     */
    private static List<TriggerRecord> buildTriggerConfigs(FlowWithSource flow, long now) {
        List<AbstractTrigger> triggers = ListUtils.emptyOnNull(flow.getTriggers());
        if (triggers.isEmpty()) {
            return List.of();
        }
        String tenantId = flow.getTenantId();
        String flowId = flow.getId();
        List<TriggerRecord> records = new ArrayList<>(triggers.size());
        for (AbstractTrigger trigger : triggers) {
            if (trigger == null || trigger.getId() == null || trigger.getId().isBlank()) {
                continue;
            }
            boolean effectiveDisabled = flow.isDeleted() || flow.isDisabled() || trigger.isDisabled();
            String temporalScheduleId = resolveTemporalScheduleId(tenantId, flowId, trigger);
            Map<String, Object> payload = buildTriggerConfigPayload(trigger);
            records.add(TriggerRecord.config(
                tenantId,
                flowId,
                trigger.getId(),
                temporalScheduleId,
                effectiveDisabled,
                null,
                payload,
                now
            ));
        }
        return List.copyOf(records);
    }

    /**
     * 将被删除流程的触发器全部构造为禁用态配置记录，确保定时调度侧幂等回查后及时撤销外部 Schedule。
     *
     * @param deletedSnapshot 已标记删除的流程快照
     * @param now 当前 UTC 毫秒时间戳
     * @return 全部处于 {@code disabled = true} 的触发器配置列表
     */
    private static List<TriggerRecord> buildDisabledTriggerConfigs(FlowWithSource deletedSnapshot, long now) {
        FlowWithSource disabledView = deletedSnapshot.toBuilder()
            .deleted(true)
            .disabled(true)
            .build();
        return buildTriggerConfigs(disabledView, now);
    }

    /**
     * 为定时触发器计算稳定的 Temporal 调度标识；非定时触发器返回 {@code null}。
     *
     * @param tenantId 企业标识
     * @param flowId 流程标识
     * @param trigger 触发器定义
     * @return Temporal 调度标识，或 {@code null}
     */
    private static String resolveTemporalScheduleId(String tenantId, String flowId, AbstractTrigger trigger) {
        if (trigger instanceof Schedule) {
            return CRON_SCHEDULE_PREFIX + tenantId + ":" + flowId + ":" + trigger.getId();
        }
        if (trigger instanceof ScheduleOnDates) {
            return DATE_SCHEDULE_PREFIX + tenantId + ":" + flowId + ":" + trigger.getId();
        }
        return null;
    }

    /**
     * 提取触发器关键配置快照写入 {@code triggers.value}，供 {@code runtime} 与推进处理器读取。
     *
     * @param trigger 触发器定义
     * @return 不可变配置载荷映射
     */
    private static Map<String, Object> buildTriggerConfigPayload(AbstractTrigger trigger) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", trigger.getType());
        payload.put("triggerId", trigger.getId());
        if (trigger instanceof Schedule schedule) {
            payload.put("cron", schedule.getCron());
            if (schedule.getTimezone() != null) {
                payload.put("timezone", schedule.getTimezone());
            }
            payload.put("withSeconds", Boolean.TRUE.equals(schedule.getWithSeconds()));
            if (schedule.getInputs() != null && !schedule.getInputs().isEmpty()) {
                payload.put("inputs", new LinkedHashMap<>(schedule.getInputs()));
            }
        } else if (trigger instanceof ScheduleOnDates scheduleOnDates) {
            if (scheduleOnDates.getTimezone() != null) {
                payload.put("timezone", scheduleOnDates.getTimezone());
            }
            if (scheduleOnDates.getInputs() != null && !scheduleOnDates.getInputs().isEmpty()) {
                payload.put("inputs", new LinkedHashMap<>(scheduleOnDates.getInputs()));
            }
            List<Long> epochMillisList = extractStaticDateMillis(scheduleOnDates.getDates());
            payload.put("dates", epochMillisList);
        } else if (trigger instanceof Webhook webhook) {
            payload.put("wait", Boolean.TRUE.equals(webhook.getWait()));
            payload.put("returnOutputs", Boolean.TRUE.equals(webhook.getReturnOutputs()));
            if (webhook.getResponseContentType() != null) {
                payload.put("responseContentType", webhook.getResponseContentType());
            }
        } else if (trigger instanceof org.flow.plugin.core.trigger.Flow flowTrigger) {
            if (flowTrigger.getWhen() != null) {
                payload.put("when", flowTrigger.getWhen());
            }
            if (flowTrigger.getStates() != null) {
                payload.put("states", flowTrigger.getStates().stream().map(Enum::name).toList());
            }
        }
        return Collections.unmodifiableMap(payload);
    }

    /**
     * 从 {@link ScheduleOnDates#getDates()} 静态属性中提取 UTC 毫秒时间戳列表（动态表达式留空）。
     *
     * @param datesProperty 日期列表属性
     * @return 升序去重的 UTC 毫秒时间戳列表
     */
    private static List<Long> extractStaticDateMillis(@Nullable Property<List<ZonedDateTime>> datesProperty) {
        if (datesProperty == null) {
            return List.of();
        }
        try {
            PropertyContext staticOnlyContext = new PropertyContext() {
                @Override
                public String render(String inline, Map<String, Object> variables) {
                    return inline;
                }

                @Override
                public Map<String, Object> render(Map<String, Object> inline, Map<String, Object> variables) {
                    return inline;
                }
            };
            List<ZonedDateTime> staticValues = Property.asList(datesProperty, staticOnlyContext, ZonedDateTime.class);
            if (staticValues == null || staticValues.isEmpty()) {
                return List.of();
            }
            List<Long> millis = new ArrayList<>(staticValues.size());
            for (ZonedDateTime zdt : staticValues) {
                if (zdt != null) {
                    millis.add(zdt.toInstant().toEpochMilli());
                }
            }
            Collections.sort(millis);
            return List.copyOf(millis);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    /**
     * 在流程定义变更事务提交后同步发布 {@link CronSyncEvent} 通知外部定时调度器同步。
     *
     * @param flow 变更后的流程定义
     * @param deleted 是否为删除变更
     */
    private void publishCronSync(FlowWithSource flow, boolean deleted) {
        if (flowTransportPort == null) {
            return;
        }
        int revision = flow.getRevision() == null ? 1 : flow.getRevision();
        CronSyncEvent event = CronSyncEvent.from(
            StringUtil.newId(),
            flow.getTenantId(),
            flow.getId(),
            revision,
            deleted || flow.isDisabled(),
            deleted,
            clock.nowMillis()
        );
        flowTransportPort.publishCronSync(event);
    }

    /**
     * 在 jOOQ 事务包装器存在时开启本地事务执行，不存在（纯内存单测）时以 {@code null} 上下文直接执行回调。
     *
     * @param <T> 回调返回值类型
     * @param action 事务回调
     * @return 回调返回值
     */
    private <T> T runInTransaction(TransactionWork<T> action) {
        if (dslContextWrapper != null) {
            return dslContextWrapper.transactionResult(configuration -> action.execute(DSL.using(configuration)));
        }
        return action.execute(null);
    }

    /**
     * 严格校验宿主可信会话及 {@code companyId} 与 {@code user.id} 非空（{@code DEF-10}/{@code SEC-03}）。
     *
     * @param <S> 宿主会话类型
     * @param <U> 会话用户类型
     * @param session 宿主会话
     * @return 规范化后的企业标识
     * @throws IllegalArgumentException 当会话、企业或操作者标识为空时抛出
     */
    private static <S extends Session<U>, U extends SessionUser> String requireSessionTenant(S session) {
        if (session == null) {
            throw new IllegalArgumentException("session must not be null");
        }
        String tenantId = session.getCompanyId();
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("Session.companyId must not be blank");
        }
        U user = session.getUser();
        if (user == null || user.getId() == null || user.getId().isBlank()) {
            throw new IllegalArgumentException("Session.user.id must not be blank");
        }
        return tenantId.trim();
    }

    /**
     * 校验流程 YAML 源码非空非空白。
     *
     * @param source YAML 源码
     * @return 原始源码文本
     * @throws IllegalArgumentException 当源码为空白时抛出
     */
    private static String requireNonBlankSource(String source) {
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("Flow source YAML must not be blank");
        }
        return source;
    }

    /**
     * 校验必填标识字符串非空非空白并返回去空白后的值。
     *
     * @param value 待校验值
     * @param fieldName 参数名
     * @return 去除首尾空白后的字符串
     * @throws IllegalArgumentException 当值为空或空白时抛出
     */
    private static String requireText(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value.trim();
    }

    /**
     * 格式化校验错误文本，保持与历史前端提示格式一致。
     *
     * @param message 原始异常消息
     * @return 格式化后的错误文本
     */
    private static String formatValidationError(String message) {
        if (message == null || message.isBlank()) {
            return "Validation error";
        }
        if (message.startsWith("Illegal flow source:")) {
            return message;
        }
        String normalized = message.startsWith(":") ? message.substring(1) : message;
        return "Validation error: " + normalized;
    }

    /**
     * 递归遍历 YAML 映射收集插件别名迁移提示。
     *
     * @param aliases 别名到规范类映射
     * @param map 当前 YAML 节点映射
     * @return 迁移提示列表
     */
    @SuppressWarnings("unchecked")
    private static List<Relocation> collectRelocations(Map<String, Class<?>> aliases, Map<String, Object> map) {
        List<Relocation> relocations = new ArrayList<>();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            Object value = entry.getValue();
            if ("type".equals(entry.getKey()) && value instanceof String type && aliases.containsKey(type)) {
                relocations.add(Relocation.from(type, aliases.get(type).getName()));
            } else if (value instanceof Map<?, ?> nestedMap) {
                relocations.addAll(collectRelocations(aliases, (Map<String, Object>) nestedMap));
            } else if (value instanceof List<?> nestedList) {
                for (Object item : nestedList) {
                    if (item instanceof Map<?, ?> itemMap) {
                        relocations.addAll(collectRelocations(aliases, (Map<String, Object>) itemMap));
                    }
                }
            }
        }
        return relocations;
    }

    /**
     * 事务工作函数式接口。
     *
     * @param <T> 返回值类型
     */
    @FunctionalInterface
    private interface TransactionWork<T> {
        /**
         * 执行单次事务内操作。
         *
         * @param dsl jOOQ 上下文；纯内存单测场景允许为 {@code null}
         * @return 操作结果
         */
        T execute(@Nullable DSLContext dsl);
    }

    /**
     * 软删除事务返回结果包装，记录删除前是否存在已发布正式版本。
     *
     * @param snapshot 软删除后的最新流程快照
     * @param hadPublished 删除前是否存在正式版本
     */
    private record DeleteResult(FlowWithSource snapshot, boolean hadPublished) {
        /**
         * 创建软删除结果实例。
         *
         * @param snapshot 软删除快照
         * @param hadPublished 删除前是否存在正式版
         * @return 不可变 {@link DeleteResult} 实例
         */
        static DeleteResult from(FlowWithSource snapshot, boolean hadPublished) {
            return new DeleteResult(snapshot, hadPublished);
        }
    }

    /**
     * 插件别名迁移提示投影。
     *
     * @param from 旧别名标识
     * @param to 推荐的新规范类名
     */
    public record Relocation(String from, String to) {
        /**
         * 创建插件别名迁移提示实例。
         *
         * @param from 旧别名标识
         * @param to 推荐新规范类名
         * @return 不可变的 {@link Relocation} 实例
         */
        public static Relocation from(String from, String to) {
            return new Relocation(from, to);
        }
    }

    /**
     * 流程中已弃用步骤的诊断投影。
     *
     * @param taskId 步骤标识
     * @param taskType 当前使用的插件类型或别名
     * @param replacement 推荐替代的规范类名；无替代时为 {@code null}
     */
    public record TaskDeprecation(String taskId, String taskType, @Nullable String replacement) {
        /**
         * 创建弃用步骤诊断实例。
         *
         * @param taskId 步骤标识
         * @param taskType 当前插件类型或别名
         * @param replacement 推荐替代类名；允许为 {@code null}
         * @return 不可变的 {@link TaskDeprecation} 实例
         */
        public static TaskDeprecation from(String taskId, String taskType, @Nullable String replacement) {
            return new TaskDeprecation(taskId, taskType, replacement);
        }
    }
}
