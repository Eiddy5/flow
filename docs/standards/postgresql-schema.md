# PostgreSQL Schema 基线规范

## 适用范围与单一基线入口

依据 [ADR 0137](../architecture/decisions/0137-provision-postgres-schema-explicitly.md)、[ADR 0138](../architecture/decisions/0138-remove-namespace-and-isolate-by-company.md)、[ADR 0142](../architecture/decisions/0142-remove-indexer-and-database-log-store.md) 与 [ADR 0144](../architecture/decisions/0144-remove-postgres-custom-types-and-functions.md)，原生引擎的唯一 PostgreSQL 建表基线位于：

```text
core/src/main/resources/db/postgres/tables.sql
```

- 核心运行数据库包含 12 张原生表（单一自包含建表脚本 `tables.sql`，零数据库自定义 `TYPE` 与 `FUNCTION`，已移除 `types.sql`、`state_type` 枚举、`logs` 表与 `log_level` 类型），由宿主在应用启动前显式执行建表 SQL（或代码侧显式调用 `PostgresSchema.initialize()`），引擎运行期不自动建表、不维护增量迁移历史。
- 状态枚举校验收口在代码侧（`State.Type`），数据库 `executions.state_current` 为 `VARCHAR(32)`；时间、时长与 `fulltext` 索引列由 Java 仓储显式写入，全文检索仅使用 PostgreSQL 内置 `to_tsvector` / `to_tsquery` / `regexp_replace`。
- jOOQ 生成类与仓储访问边界由 [`jooq.md`](jooq.md) 约束，生成操作见 [`../harness/jooq-generation.md`](../harness/jooq-generation.md)。

## 命名与多租户约束

- 表名与列名统一使用小写 `snake_case`。
- 核心业务表统一以 `tenant_id NOT NULL` 承载宿主 `companyId` 多租户隔离，不再保留 `namespace` 列。
- 约束与索引名称需带完整表名前缀（如 `pk_*`、`idx_*`），保持可定位与幂等重复执行。

## 约束与校验边界

- 表结构不承担业务状态机合法性校验，业务逻辑、状态转换和租户越权防护必须在 Domain / Service / Repository 边界完成并由测试保护。
- 保留原生引擎运行所必需的主键、唯一约束、查询索引、生成列、时间类型与查询函数；新增或修改表结构时不得破坏空库幂等建表能力（重复执行建表基线须保留已有运行数据）。

## 基线修改后的强制验证

1. 执行 `bash docs/harness/generate-jooq.sh` 重新生成 `gen` 模块对象并同步仓储引用。
2. 执行 `bash docs/harness/verify-flow.sh` 在临时 PostgreSQL 上验证空库建表、重复建表幂等、生成元数据及核心测试全部通过。
