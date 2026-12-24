package org.flow.core.runtime.persistence;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.runtime.model.FlowClock;
import org.flow.core.runtime.model.FlowConflictException;
import org.flow.core.runtime.persistence.entries.FlowEntry;
import org.flow.jdbc.FlowDatasourceEnabled;
import org.flow.jdbc.JooqDSLContextWrapper;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import static org.flow.gen.flow.Tables.FLOWS;

/**
 * {@code flows} 表仓储实现，提供同企业唯一性建流、基于业务版本号的乐观锁更新、
 * 默认跳过草稿的正式版查询、跨草稿历史正式版回查、窄列查询与递增版本号软删除能力。
 */
@Singleton
@FlowDatasourceEnabled
public class FlowDefinitionRepository {
    private static final String PG_UNIQUE_VIOLATION_SQL_STATE = "23505";

    private JooqDSLContextWrapper dslContextWrapper;
    private FlowClock clock;

    /**
     * 使用 Flow 数据源事务包装器与可控时钟构造流程定义仓储。
     *
     * @param dslContextWrapper PostgreSQL jOOQ 事务包装器；不能为 {@code null}
     * @param clock 可控 UTC 毫秒时钟；不能为 {@code null}
     * @throws NullPointerException 当任意参数为 {@code null} 时抛出
     */
    @Inject
    public FlowDefinitionRepository(JooqDSLContextWrapper dslContextWrapper, FlowClock clock) {
        this.dslContextWrapper = Objects.requireNonNull(dslContextWrapper, "dslContextWrapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * 拼接 {@code flows.key} 复合主键（{@code tenantId_flowId_revision}）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param revision 版本号；必须大于等于 1
     * @return 拼接后的主键字符串
     */
    public static String buildKey(String tenantId, String flowId, int revision) {
        return tenantId + "_" + flowId + "_" + revision;
    }

    /**
     * 在独立事务内新建流程定义；同企业已存在未删除的同名流程时抛出 {@link FlowConflictException}。
     *
     * @param flow 待创建的流程定义；不能为 {@code null}，且 {@code tenantId} 与 {@code id} 不能为空白
     * @return 持久化后的流程定义（含分配后的版本号与更新时间）
     * @throws FlowConflictException 当同企业已存在同名流程时抛出
     */
    public FlowWithSource create(FlowWithSource flow) {
        return dslContextWrapper.transactionResult(configuration -> create(DSL.using(configuration), flow));
    }

    /**
     * 复用调用方事务上下文新建流程定义；同企业已存在未删除的同名流程时抛出 {@link FlowConflictException}。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param flow 待创建的流程定义；不能为 {@code null}，且 {@code tenantId} 与 {@code id} 不能为空白
     * @return 持久化后的流程定义（含分配后的版本号与更新时间）
     * @throws FlowConflictException 当同企业已存在同名流程或并发唯一键冲突时抛出
     */
    public FlowWithSource create(DSLContext dsl, FlowWithSource flow) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        Objects.requireNonNull(flow, "flow must not be null");
        String tenantId = requireText(flow.getTenantId(), "flow.tenantId");
        String flowId = requireText(flow.getId(), "flow.id");

        boolean exists = dsl.fetchExists(
            dsl.selectOne()
                .from(FLOWS)
                .where(FLOWS.TENANT_ID.eq(tenantId))
                .and(FLOWS.ID.eq(flowId))
                .and(FLOWS.DELETED.isFalse())
        );
        if (exists) {
            throw FlowConflictException.duplicateFlow(tenantId, flowId);
        }

        Integer maxRevision = dsl.select(DSL.max(FLOWS.REVISION))
            .from(FLOWS)
            .where(FLOWS.TENANT_ID.eq(tenantId))
            .and(FLOWS.ID.eq(flowId))
            .fetchOne(0, Integer.class);
        int nextRevision = maxRevision == null ? 1 : maxRevision + 1;

        long now = clock.nowMillis();
        FlowWithSource toInsert = flow.toBuilder()
            .tenantId(tenantId)
            .id(flowId)
            .revision(nextRevision)
            .deleted(false)
            .updated(Instant.ofEpochMilli(now))
            .build();
        FlowEntry entry = FlowEntry.from(toInsert, now);
        try {
            dsl.insertInto(FLOWS)
                .set(entry.buildInsertMap())
                .execute();
        } catch (DataAccessException e) {
            if (isUniqueViolation(e)) {
                throw FlowConflictException.duplicateFlow(tenantId, flowId);
            }
            throw e;
        }
        return toInsert;
    }

    /**
     * 在独立事务内按业务版本号执行乐观锁更新并生成递增版本；版本不匹配或已删除时抛 {@link FlowConflictException}。
     *
     * @param flow 更新后的流程定义；不能为 {@code null}
     * @param expectedRevision 调用方持有的基线版本号；必须大于等于 1
     * @return 持久化后的新版本流程定义（版本号为 {@code expectedRevision + 1}）
     * @throws FlowConflictException 当基线版本不存在、已删除或已被并发更新时抛出
     */
    public FlowWithSource update(FlowWithSource flow, int expectedRevision) {
        return dslContextWrapper.transactionResult(
            configuration -> update(DSL.using(configuration), flow, expectedRevision)
        );
    }

    /**
     * 复用调用方事务上下文执行基于 {@code WHERE key = ? AND revision = ?} 的乐观锁更新，
     * 锁定并校验基线版本后写入递增版本行；并发编辑冲突或基线过期时立即快败抛 {@link FlowConflictException}。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param flow 更新后的流程定义；不能为 {@code null}
     * @param expectedRevision 调用方持有的基线版本号；必须大于等于 1
     * @return 持久化后的新版本流程定义（版本号为 {@code expectedRevision + 1}）
     * @throws FlowConflictException 当基线版本不存在、已删除或存在更新版本时抛出
     */
    public FlowWithSource update(DSLContext dsl, FlowWithSource flow, int expectedRevision) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        Objects.requireNonNull(flow, "flow must not be null");
        String tenantId = requireText(flow.getTenantId(), "flow.tenantId");
        String flowId = requireText(flow.getId(), "flow.id");
        if (expectedRevision < 1) {
            throw new IllegalArgumentException("expectedRevision must be >= 1");
        }

        String expectedKey = buildKey(tenantId, flowId, expectedRevision);
        int matched = dsl.update(FLOWS)
            .set(FLOWS.REVISION, FLOWS.REVISION)
            .where(FLOWS.KEY.eq(expectedKey))
            .and(FLOWS.TENANT_ID.eq(tenantId))
            .and(FLOWS.REVISION.eq(expectedRevision))
            .and(FLOWS.DELETED.isFalse())
            .execute();
        if (matched != 1) {
            throw FlowConflictException.revisionConflict(tenantId, flowId, expectedRevision);
        }

        Integer latestRevision = dsl.select(DSL.max(FLOWS.REVISION))
            .from(FLOWS)
            .where(FLOWS.TENANT_ID.eq(tenantId))
            .and(FLOWS.ID.eq(flowId))
            .and(FLOWS.DELETED.isFalse())
            .fetchOne(0, Integer.class);
        if (latestRevision == null || latestRevision != expectedRevision) {
            throw FlowConflictException.revisionConflict(tenantId, flowId, expectedRevision);
        }

        int nextRevision = expectedRevision + 1;
        long now = clock.nowMillis();
        FlowWithSource toInsert = flow.toBuilder()
            .tenantId(tenantId)
            .id(flowId)
            .revision(nextRevision)
            .deleted(false)
            .updated(Instant.ofEpochMilli(now))
            .build();
        FlowEntry entry = FlowEntry.from(toInsert, now);
        try {
            dsl.insertInto(FLOWS)
                .set(entry.buildInsertMap())
                .execute();
        } catch (DataAccessException e) {
            if (isUniqueViolation(e)) {
                throw FlowConflictException.revisionConflict(tenantId, flowId, expectedRevision);
            }
            throw e;
        }
        return toInsert;
    }

    /**
     * 查询指定企业下目标流程的最新非删除、非草稿正式版本。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 最新正式版流程定义；无可用正式版时返回 {@link Optional#empty()}
     */
    public Optional<FlowWithSource> findLatestPublished(String tenantId, String flowId) {
        return dslContextWrapper.transactionResult(
            configuration -> findLatestPublished(DSL.using(configuration), tenantId, flowId)
        );
    }

    /**
     * 复用调用方事务上下文查询目标流程的最新非删除、非草稿正式版本（命中 {@code idx_flows_latest_published}）。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 最新正式版流程定义；不存在时返回 {@link Optional#empty()}
     */
    public Optional<FlowWithSource> findLatestPublished(DSLContext dsl, String tenantId, String flowId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");

        FlowEntry entry = dsl.select(FLOWS.fields())
            .from(FLOWS)
            .where(FLOWS.TENANT_ID.eq(tenantId))
            .and(FLOWS.ID.eq(flowId))
            .and(FLOWS.DELETED.isFalse())
            .and(FLOWS.DRAFT.isFalse())
            .orderBy(FLOWS.REVISION.desc())
            .limit(1)
            .fetchOneInto(FlowEntry.class);
        return entry == null ? Optional.empty() : Optional.of(entry.to());
    }

    /**
     * 查询指定版本号之前的最近一个非草稿正式版本（跳过中间草稿且包含已随整流程删除的历史正式版），
     * 供定时与指定日期同步消费者跨草稿精准计算 diff 清理项。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param beforeRevision 上界版本号（不含本版本）；小于等于 1 时直接返回 {@link Optional#empty()}
     * @return 早于 {@code beforeRevision} 的最近正式版流程定义；不存在时返回 {@link Optional#empty()}
     */
    public Optional<FlowWithSource> findPreviousPublished(String tenantId, String flowId, int beforeRevision) {
        if (beforeRevision <= 1) {
            return Optional.empty();
        }
        return dslContextWrapper.transactionResult(
            configuration -> findPreviousPublished(DSL.using(configuration), tenantId, flowId, beforeRevision)
        );
    }

    /**
     * 复用调用方事务上下文查询指定版本号之前的最近一个非草稿正式版本。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param beforeRevision 上界版本号（不含本版本）；小于等于 1 时直接返回 {@link Optional#empty()}
     * @return 早于 {@code beforeRevision} 的最近正式版流程定义；不存在时返回 {@link Optional#empty()}
     */
    public Optional<FlowWithSource> findPreviousPublished(
        DSLContext dsl,
        String tenantId,
        String flowId,
        int beforeRevision
    ) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");
        if (beforeRevision <= 1) {
            return Optional.empty();
        }

        FlowEntry entry = dsl.select(FLOWS.fields())
            .from(FLOWS)
            .where(FLOWS.TENANT_ID.eq(tenantId))
            .and(FLOWS.ID.eq(flowId))
            .and(FLOWS.DRAFT.isFalse())
            .and(FLOWS.REVISION.lt(beforeRevision))
            .orderBy(FLOWS.REVISION.desc())
            .limit(1)
            .fetchOneInto(FlowEntry.class);
        return entry == null ? Optional.empty() : Optional.of(entry.to());
    }

    /**
     * 查询指定企业下目标流程的最新未删除版本（包含草稿版本）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 最新未删除流程定义；不存在时返回 {@link Optional#empty()}
     */
    public Optional<FlowWithSource> findLatest(String tenantId, String flowId) {
        return dslContextWrapper.transactionResult(
            configuration -> findLatest(DSL.using(configuration), tenantId, flowId)
        );
    }

    /**
     * 复用调用方事务上下文查询目标流程的最新未删除版本（包含草稿版本）。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 最新未删除流程定义；不存在时返回 {@link Optional#empty()}
     */
    public Optional<FlowWithSource> findLatest(DSLContext dsl, String tenantId, String flowId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");

        FlowEntry entry = dsl.select(FLOWS.fields())
            .from(FLOWS)
            .where(FLOWS.TENANT_ID.eq(tenantId))
            .and(FLOWS.ID.eq(flowId))
            .and(FLOWS.DELETED.isFalse())
            .orderBy(FLOWS.REVISION.desc())
            .limit(1)
            .fetchOneInto(FlowEntry.class);
        return entry == null ? Optional.empty() : Optional.of(entry.to());
    }

    /**
     * 按企业、流程标识与精确版本号查询未删除流程定义（支持历史版本与草稿版本）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param revision 目标版本号；必须大于等于 1
     * @return 匹配的流程定义；不存在或已删除时返回 {@link Optional#empty()}
     */
    public Optional<FlowWithSource> findByRevision(String tenantId, String flowId, int revision) {
        return findByRevision(tenantId, flowId, revision, false);
    }

    /**
     * 按企业、流程标识与精确版本号查询流程定义，可选是否包含已软删除版本。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param revision 目标版本号；必须大于等于 1
     * @param includeDeleted 为 {@code true} 时允许返回已软删除行；为 {@code false} 时过滤已删除行
     * @return 匹配的流程定义；不存在时返回 {@link Optional#empty()}
     */
    public Optional<FlowWithSource> findByRevision(String tenantId, String flowId, int revision, boolean includeDeleted) {
        return dslContextWrapper.transactionResult(
            configuration -> findByRevision(DSL.using(configuration), tenantId, flowId, revision, includeDeleted)
        );
    }

    /**
     * 复用调用方事务上下文按精确版本号查询流程定义（支持历史版本与草稿版本）。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param revision 目标版本号；必须大于等于 1
     * @param includeDeleted 为 {@code true} 时包含已删除版本；为 {@code false} 时仅返回未删除版本
     * @return 匹配的流程定义；不存在时返回 {@link Optional#empty()}
     */
    public Optional<FlowWithSource> findByRevision(
        DSLContext dsl,
        String tenantId,
        String flowId,
        int revision,
        boolean includeDeleted
    ) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");
        if (revision < 1) {
            throw new IllegalArgumentException("revision must be >= 1");
        }

        String key = buildKey(tenantId, flowId, revision);
        Condition condition = FLOWS.KEY.eq(key)
            .and(FLOWS.TENANT_ID.eq(tenantId));
        if (!includeDeleted) {
            condition = condition.and(FLOWS.DELETED.isFalse());
        }

        FlowEntry entry = dsl.select(FLOWS.fields())
            .from(FLOWS)
            .where(condition)
            .fetchOneInto(FlowEntry.class);
        return entry == null ? Optional.empty() : Optional.of(entry.to());
    }

    /**
     * 查询指定企业下全部未删除流程的最新正式版本列表（默认跳过草稿）。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @return 按流程标识升序排列的最新正式版列表；无记录时返回空列表
     */
    public List<FlowWithSource> findAll(String tenantId) {
        return findAll(tenantId, false);
    }

    /**
     * 查询指定企业下全部未删除流程的最新版本列表，可选是否包含草稿。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param includeDrafts 为 {@code true} 时包含草稿；为 {@code false} 时跳过草稿仅返回正式版
     * @return 按流程标识升序排列的流程定义列表
     */
    public List<FlowWithSource> findAll(String tenantId, boolean includeDrafts) {
        return dslContextWrapper.transactionResult(
            configuration -> findAll(DSL.using(configuration), tenantId, includeDrafts)
        );
    }

    /**
     * 复用调用方事务上下文查询指定企业下全部未删除流程的最新版本列表。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param includeDrafts 为 {@code true} 时包含草稿；为 {@code false} 时跳过草稿仅返回正式版
     * @return 按流程标识升序排列的流程定义列表
     */
    public List<FlowWithSource> findAll(DSLContext dsl, String tenantId, boolean includeDrafts) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");

        Condition condition = FLOWS.TENANT_ID.eq(tenantId)
            .and(FLOWS.DELETED.isFalse());
        if (!includeDrafts) {
            condition = condition.and(FLOWS.DRAFT.isFalse());
        }

        List<FlowEntry> entries = dsl.select(FLOWS.fields())
            .distinctOn(FLOWS.ID)
            .from(FLOWS)
            .where(condition)
            .orderBy(FLOWS.ID.asc(), FLOWS.REVISION.desc())
            .fetchInto(FlowEntry.class);
        List<FlowWithSource> result = new ArrayList<>(entries.size());
        for (FlowEntry entry : entries) {
            result.add(entry.to());
        }
        return List.copyOf(result);
    }

    /**
     * 窄列查询指定企业下全部未删除流程的最新正式版本（跳过大体积 {@code source_code} 列，返回对象的 {@code source} 为 {@code null}），
     * 供子流程环路检测等仅需结构元数据的热路径使用。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @return 按流程标识升序排列的不含原始源码文本的正式版流程列表
     */
    public List<FlowWithSource> findAllPublishedFlowsWithoutSource(String tenantId) {
        return dslContextWrapper.transactionResult(
            configuration -> findAllPublishedFlowsWithoutSource(DSL.using(configuration), tenantId)
        );
    }

    /**
     * 复用调用方事务上下文窄列查询指定企业下全部最新正式版流程（不拉取 {@code source_code} 列）。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @return 按流程标识升序排列的不含原始源码文本的正式版流程列表
     */
    public List<FlowWithSource> findAllPublishedFlowsWithoutSource(DSLContext dsl, String tenantId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");

        List<FlowEntry> entries = dsl.select(
                FLOWS.KEY,
                FLOWS.TENANT_ID,
                FLOWS.ID,
                FLOWS.REVISION,
                FLOWS.VALUE,
                FLOWS.DRAFT,
                FLOWS.DISABLED,
                FLOWS.DELETED,
                FLOWS.UPDATED_AT
            )
            .distinctOn(FLOWS.ID)
            .from(FLOWS)
            .where(FLOWS.TENANT_ID.eq(tenantId))
            .and(FLOWS.DELETED.isFalse())
            .and(FLOWS.DRAFT.isFalse())
            .orderBy(FLOWS.ID.asc(), FLOWS.REVISION.desc())
            .fetchInto(FlowEntry.class);
        List<FlowWithSource> result = new ArrayList<>(entries.size());
        for (FlowEntry entry : entries) {
            result.add(entry.to());
        }
        return List.copyOf(result);
    }

    /**
     * 在独立事务内按 {@code DEF-08} 规则软删除指定企业下的流程定义：
     * 递增版本号写入一条 {@code deleted = true} 的软删除记录，并同步将所有历史未删版本置为 {@code deleted = true} 以防止旧版本复活。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 递增版本号后的软删除流程快照；若目标不存在或已删除则返回 {@link Optional#empty()}
     */
    public Optional<FlowWithSource> delete(String tenantId, String flowId) {
        return dslContextWrapper.transactionResult(
            configuration -> delete(DSL.using(configuration), tenantId, flowId)
        );
    }

    /**
     * 复用调用方事务上下文按 {@code DEF-08} 软删除目标流程：
     * 将全部既有未删版本标记为 {@code deleted = true}，并追加一条版本号为 {@code maxRevision + 1} 的软删除墓碑记录。
     *
     * @param dsl 调用方传入的 jOOQ 上下文；不能为 {@code null}
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @return 递增版本号后的软删除流程快照；若不存在未删除版本则返回 {@link Optional#empty()}
     */
    public Optional<FlowWithSource> delete(DSLContext dsl, String tenantId, String flowId) {
        Objects.requireNonNull(dsl, "dsl must not be null");
        requireText(tenantId, "tenantId");
        requireText(flowId, "flowId");

        Optional<FlowWithSource> latestOpt = findLatest(dsl, tenantId, flowId);
        if (latestOpt.isEmpty()) {
            return Optional.empty();
        }
        FlowWithSource latest = latestOpt.get();
        Integer maxRevision = dsl.select(DSL.max(FLOWS.REVISION))
            .from(FLOWS)
            .where(FLOWS.TENANT_ID.eq(tenantId))
            .and(FLOWS.ID.eq(flowId))
            .fetchOne(0, Integer.class);
        int deleteRevision = (maxRevision == null ? latest.getRevision() : maxRevision) + 1;

        long now = clock.nowMillis();
        dsl.update(FLOWS)
            .set(FLOWS.DELETED, true)
            .set(FLOWS.UPDATED_AT, now)
            .where(FLOWS.TENANT_ID.eq(tenantId))
            .and(FLOWS.ID.eq(flowId))
            .and(FLOWS.DELETED.isFalse())
            .execute();

        FlowWithSource deletedSnapshot = latest.toBuilder()
            .tenantId(tenantId)
            .id(flowId)
            .revision(deleteRevision)
            .draft(false)
            .disabled(true)
            .deleted(true)
            .updated(Instant.ofEpochMilli(now))
            .build();
        FlowEntry entry = FlowEntry.from(deletedSnapshot, now);
        try {
            dsl.insertInto(FLOWS)
                .set(entry.buildInsertMap())
                .execute();
        } catch (DataAccessException e) {
            if (isUniqueViolation(e)) {
                throw FlowConflictException.revisionConflict(tenantId, flowId, deleteRevision - 1);
            }
            throw e;
        }
        return Optional.of(deletedSnapshot);
    }

    /**
     * 检查数据库异常链中是否包含 PostgreSQL 唯一键冲突错误码（{@code 23505}）。
     *
     * @param exception jOOQ 抛出的数据库访问异常；不能为 {@code null}
     * @return 属于唯一键冲突返回 {@code true}，否则返回 {@code false}
     */
    private static boolean isUniqueViolation(DataAccessException exception) {
        Throwable cursor = exception;
        while (cursor != null) {
            if (cursor instanceof SQLException sqlException
                && PG_UNIQUE_VIOLATION_SQL_STATE.equals(sqlException.getSQLState())) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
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
