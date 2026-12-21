# ADR 0140 根聚合包统一内置 HTTP 插件路由与运行时插件发现

## 状态

Accepted。修订 ADR 0132 与 ADR 0135 的局部条款。

## 背景

外部宿主接入 Flow 时此前需要分别声明三个依赖：

- `implementation 'org.flow:flow:<version>'`（核心运行引擎）
- `implementation 'org.flow:http:<version>'`（插件查询 HTTP 路由）
- `annotationProcessor 'org.flow:processor:<version>'`（为宿主自定义 `@Plugin` 生成 `META-INF/services/org.flow.plugin.api.Plugin`）

这增加了下游接入方的构建配置复杂度；同时项目处于开发期，无需保留编译期清单与运行时扫描两套插件发现双轨机制。

## 选项

1. 保持 `flow`、`http`、`processor` 三个独立入口，由下游按需声明。
2. 保留 `ServiceLoader` 并增加运行时扫描双轨兜底。
3. 将 `http` 并入根聚合 `org.flow:flow`，移除 `processor` 模块与 `ServiceLoader` 路径，统一改为运行时 `@Plugin` 字节码自动发现。采用。

## 决定

- **根聚合包纳入 `http`**：根 `build.gradle` 增加 `runtimeOnly project(':http')`，`verifyRuntimeIsolation` 放行 `org.flow:http`（仍继续禁止 `micronaut-http-server-netty`、PaaS 聚合包、`tooling` 等）。`PluginController` 继续受 `@Requires(property = "flow.http.plugins.enabled", value = "true")` 条件控制，未开启时不装配路由。
- **移除 `processor` 模块与 `ServiceLoader` 双轨**：删除 `processor` 子模块及全部 `annotationProcessor project(':processor')` 声明；当前注册子模块收敛为 12 个。
- **统一运行时 `@Plugin` 字节码发现**：`PluginScanner` 通过 `PluginBytecodeScanner`（基于 JDK 25 标准 `java.lang.classfile` API，零新增第三方依赖）统一扫描主 ClassLoader 与 `flow.plugins.path` 外部插件目录：
  1. 字节码层仅解析元数据，不触发无关类加载：要求 `public` 具体类、类级直接标注 `@Plugin`、未标注 `@Hidden`、且具备 `public` 无参构造器；
  2. 类加载层严格校验实现 `org.flow.plugin.api.Plugin` 并归属已知插件体系（`Task`、`AbstractTrigger`、`StorageInterface`、`LogDataStoreInterface` 等），避免仅加注解但未继承插件基类的类被误判注册；
  3. 主 ClassLoader 默认跳过 JDK 与常见三方框架包前缀实现零配置发现，同时支持可选配置 `flow.plugins.scan-packages`（始终保留 `org.flow` 内置插件）进一步收窄扫描范围。
- **单包接入与发布范围**：外部工程只需声明 `implementation 'org.flow:flow:<version>'` 即可同时使用流程引擎、按需开启 `/flow/plugins` 接口及编写自定义 `@Plugin` 插件。Maven 发布覆盖根 `flow` 与 11 个运行/扩展子模块（排除离线工具 `tooling`，共 12 个模块）。

## 理由

- 外部工程接入成本收敛到单一依赖声明，不再需要单独配置 `http` 或编译期 `annotationProcessor`。
- 统一为单一运行时发现路径，消除 `ServiceLoader` 清单与运行时扫描双轨维护成本，同时保留严格的两道校验防止误判。
- `http` 本身不引入 Netty，且通过属性开关默认关闭，合并入根聚合不破坏引擎的运行时依赖隔离。

## 后果与验证

- 已有外部工程升级到 `2.0.6` 及以上版本时，直接移除 `org.flow:processor` 与 `org.flow:http` 显式依赖，仅保留 `org.flow:flow`。
- `PluginScannerTest` 验证了全部 49 个非隐藏内置 `core` 插件、`PostgresLogDataStore`、无 `META-INF/services` 外部插件 JAR 自动发现，以及仅标 `@Plugin` 未继承 `Task`/非已知插件体系/抽象类/`@Hidden`/无 `public` 无参构造器的防误判行为。
- `:verifyRuntimeIsolation`、`:tooling:verifyRuntimeIsolation`、`:http:test`、`:tooling:test` 与 `:plugin-api:test` 全部通过。
