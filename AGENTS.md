# AGENTS.md

修改 `flow` 仓库前，按改动范围先读对应文档：

- 改架构原则、零污染边界、并发与持久化公理：[DEVELOPMENT.md](DEVELOPMENT.md)
- 查框架总览、4 表模型、公开服务、HTTP 路由、SPI 或常用命令：[README.md](README.md)
- 查上游业务行为真源（155 条已冻结规格）：[docs/01-scenarios.md](docs/01-scenarios.md)
- 查 v3 架构与技术设计（类图/状态机/时序/ER/故障树）：[docs/02-design.md](docs/02-design.md)
- 查 G0~G3 编排回归与压测红线：[docs/orchestration-gate.md](docs/orchestration-gate.md)
- 查架构决策基线（ADR 0114–0145）：[docs/adr/README.md](docs/adr/README.md)

## 同步规范

- 变更业务行为边界时，先同步 [docs/01-scenarios.md](docs/01-scenarios.md)；变更架构、表结构或公开契约时，同步 [docs/02-design.md](docs/02-design.md)、[README.md](README.md) 与 [docs/adr/](docs/adr/README.md)。
- 变更工程公理、零污染边界或持久化红线时，同步 [DEVELOPMENT.md](DEVELOPMENT.md) 与隔离守卫测试。
- 变更建表脚本 [tables.sql](core/src/main/resources/db/postgres/tables.sql) 后，必须执行 `bash scripts/generate-jooq.sh` 重新生成 `gen`。
- 提交使用常规提交前缀 + 中文描述；严禁提交任何密钥、令牌或环境凭据。

## 验收门禁

- 单并发运行 Gradle，禁止同时启动多个 Gradle 进程；严禁未经实测宣称通过。
- 任意代码或结构调整后，必跑隔离检查与对应门禁测试：
  ```bash
  ./gradlew classes jar verifyRuntimeIsolation
  bash scripts/verify-flow.sh
  ```
