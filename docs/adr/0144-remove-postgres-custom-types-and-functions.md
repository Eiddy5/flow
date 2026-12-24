# ADR 0144 移除 PostgreSQL 自定义类型与自定义函数

## 状态

Accepted。修订 ADR 0127、0137 与 0142 中关于 `types.sql` 与数据库枚举类型的条款。

## 背景

原 PostgreSQL 建表基线拆分为 `types.sql` 和 `tables.sql` 两份脚本：`types.sql` 定义了 `state_type` 枚举以及 `STATE_FROMTEXT`、`PARSE_ISO8601_DATETIME`、`PARSE_ISO8601_TIMESTAMP`、`PARSE_ISO8601_DURATION`、`FULLTEXT_REPLACE`、`FULLTEXT_INDEX`、`FULLTEXT_SEARCH` 等自定义函数。

这种设计源自上游 Kestra“只写 JSONB、由数据库存储生成列解析一切字段”的惯例，带来三类实际负担：

1. **部署与权限门槛**：生产环境往往禁止业务账号执行 `CREATE TYPE` / `CREATE FUNCTION`，且必须严格按顺序执行两份 SQL。
2. **演进与死代码**：执行状态枚举在 Java 领域层（`State.Type`）已有强校验，数据库重复维护 `state_type` 枚举增加变更成本；`PARSE_ISO8601_TIMESTAMP` 以及 `locks.locked_until`、`locks.tenant_id` 均已无业务引用。
3. **数据库端冗余计算**：每次写入都要在 PostgreSQL 侧重复拆解 JSONB、解析 ISO8601 字符串并执行正则分词。

## 决定

1. **删除 `core/src/main/resources/db/postgres/types.sql`**，`tables.sql` 成为唯一自包含建表基线（零自定义 `TYPE`、零自定义 `FUNCTION`）。`PostgresSchema.initialize()` 与 `docs/harness/generate-jooq.sh` 仅执行 `tables.sql`。
2. **数据库枚举收敛到代码侧**：`executions.state_current` 改为 `VARCHAR(32) NOT NULL GENERATED ALWAYS AS (value #>> '{state, current}') STORED`；移除 jOOQ 生成的 `org.flow.gen.flow.enums.StateType` 及生成器中的 `state_type` 包含规则；仓储状态过滤由 `State.Type` 校验后直接绑定字符串名称。
3. **时间、时长与全文索引列改由 Java 写入普通物理列**：
   - `executions` 的 `start_date`、`end_date` 统一为 `TIMESTAMPTZ`（与 `triggers`、`multipleconditions`、`executordelayed`、`service_instance` 对齐），连同 `state_duration`、`fulltext` 及其余 5 张表的时间/全文列改为普通列，由 `PostgresRepository.persistFields` 统一填充。
   - 全文检索词拆分收口到 `PostgresRepository`，查询与写入仅使用 PostgreSQL 内置 `to_tsvector('simple', ...)`、`to_tsquery('simple', ...)` 和 `regexp_replace(...)`；`flows_source_code` GIN 索引改用内置 `to_tsvector('simple', regexp_replace(source_code, '[^a-zA-Z0-9]+', ' ', 'g'))`。
4. **清理死列**：删除 `locks` 表中零业务引用的 `locked_until` 与 `tenant_id`。

## 后果与验证

- 生产部署只需对目标 schema 执行单一的 `core/src/main/resources/db/postgres/tables.sql`，幂等可重入，不要求 `CREATE TYPE` / `CREATE FUNCTION` 权限。
- 已有按旧基线创建的 schema 需在升级时新建空 schema 初始化，不提供存量原地迁移脚本。
- 通过 `bash docs/harness/generate-jooq.sh` 重新生成 `gen` 模块，并通过 `bash docs/harness/verify-flow.sh` 在临时 PostgreSQL 17 上验证建表、零自定义枚举/函数断言、幂等重复初始化及全链路回归。
