# 当前构建与验收入口

当前根项目通过原生 Java 模块直接使用，包名为 `org.flow.*`，配置前缀为 `flow.*`。
运行入口依据 [ADR 0121](../architecture/decisions/0121-use-native-modules-directly.md)，
命名约定依据 [ADR 0122](../architecture/decisions/0122-use-flow-namespace-and-configuration.md)。

## 活跃入口与手册

- [原生 Java 入口、具名数据源、生命周期和插件导出](java-engine.md)
- [数据库对象生成指南](jooq-generation.md) 与 [生成脚本](generate-jooq.sh)
- [临时 PostgreSQL 技术验收脚本](verify-flow.sh)（编排门禁规范见 [`../verification/orchestration-gate.md`](../verification/orchestration-gate.md)）
- [TOML 依赖管理与版本比较](dependency-management.md) 与 [版本捕获脚本](capture-dependency-versions.init.gradle)

## 历史迁移档案

各次 Kestra 迁移、功能裁剪、PostgreSQL 收敛、JDBC Worker 迁移及旧工程备份说明已统一归档至 [`../archive/kestra-migration/`](../archive/kestra-migration/)，日常开发与验收请以本页活跃入口为准。
