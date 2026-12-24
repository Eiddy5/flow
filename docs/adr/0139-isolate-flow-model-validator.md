# ADR 0139 隔离 Flow 模型校验器以避免污染宿主容器

## 状态

Accepted。

## 背景

Flow 以 Java Library 形式直接嵌入宿主 Micronaut 应用并与宿主共享同一个 `ApplicationContext`。此前 `core` 模块存在三处全局校验器侵入点：

1. `core/build.gradle` 传递引入了 `io.micronaut.beanvalidation:micronaut-hibernate-validator`，其中的 `MicronautHibernateValidator` 通过 `@Singleton @Primary @Replaces(DefaultValidator.class)` 全局替换宿主容器的 Micronaut 原生 `DefaultValidator`，并向容器注入 `@Primary DefaultConstraintValidatorFactory` 与 `HibernateMessageBundle`。
2. `CustomValidatorFactoryProvider` 通过 `@Replaces(ValidatorFactoryProvider.class)` 与 `@Replaces(ValidatorFactory.class)` 接管全局 `ValidatorFactory`，且仅硬编码注册了 Flow 自身的 `PropertyValueExtractor`，导致宿主或其他模块注册的 `ValueExtractor` Bean 被静默丢弃。
3. `OverrideParameterNameProvider` 通过 `@Replaces(DefaultParameterNameProvider.class)` 全局替换 `ParameterNameProvider`，改变整个应用的参数名解析并在宿主自定义 `ParameterNameProvider` 时引发 Bean 冲突。

同时，Flow 领域模型（`Flow`、`Task`、`Trigger`、`Input`、外部插件等）未普遍标注 `@Introspected`，且部分模型使用了带参数的 `org.hibernate.validator.constraints.time.DurationMin`，因此 Flow 内部仍需基于 Hibernate Validator 的反射校验能力。

## 选项

1. 保留 `micronaut-hibernate-validator`，仅删除 `CustomValidatorFactoryProvider`。仍会通过传递依赖强行替换宿主的 Micronaut `DefaultValidator`，污染不启用 Hibernate Validator 的宿主项目。
2. 移除 `micronaut-hibernate-validator` 桥接依赖及全部 `@Replaces` 校验 Bean，直接依赖 `hibernate-validator` 并在 `ModelValidator` 内封装 Flow 私有的 `ValidatorFactory` / `Validator`，不向 Micronaut 容器暴露任何校验器框架 Bean。采用。

## 决定

- **依赖边界与防线**：
  - `gradle/libs.versions.toml` 移除 `micronaut-hibernate-validator`，显式引入 `org.hibernate.validator:hibernate-validator`；`core/build.gradle` 改为 `implementation libs.hibernate.validator`。
  - 根 `build.gradle` 的 `verifyRuntimeIsolation` 任务显式禁止 `io.micronaut.beanvalidation:micronaut-hibernate-validator` 进入运行时 classpath。
- **移除全局替换类与全局 `ValueExtractor`**：
  - 删除 `CustomValidatorFactoryProvider` 与 `OverrideParameterNameProvider`。
  - 移除 `PropertyValueExtractor` 上的 `@Context`，使其仅作为普通类在 Flow 私有校验工厂内显式注册。
- **收口 Flow 私有校验器**：
  - `ModelValidator` 通过 `Validation.byProvider(HibernateValidator.class).configure()` 构建并私有持有 `ValidatorFactory` 与 `Validator`，启用 `ignoreXmlConfiguration()`、配置 `ParameterMessageInterpolator`、显式注册 `PropertyValueExtractor`，并通过私有 `ConstraintValidatorFactory` 委派 `BeanContext` 创建/释放带依赖注入的 Flow 自定义约束校验器；容器销毁时由 `@PreDestroy` 关闭 `ValidatorFactory`。
  - `ModelValidator` 对外提供 `getValidator()` 与 `validateViolations(...)`，不向容器暴露 `jakarta.validation.Validator`、`ValidatorFactory`、`ConstraintValidatorFactory`、`ParameterNameProvider` 或 `ValueExtractor` Bean。
  - `FlowBeansFactory`（`StorageInterfaceFactory` / `LogDataStoreInterfaceFactory`）与 `DefaultRunContext` 统一复用 `ModelValidator.getValidator()`。

## 理由

通过将 Hibernate Validator 实例完全封装在 `ModelValidator` 内部并移除 `micronaut-hibernate-validator` 桥接包，无论宿主应用使用 Micronaut 原生 `DefaultValidator` 还是自行装配 `micronaut-hibernate-validator` 及自定义 `ValueExtractor`/`ParameterNameProvider`，都不会被 Flow 替换、覆盖或丢弃扩展；同时 Flow 内部模型与外部插件的反射校验、`Property<T>` 解包、`@DurationMin` 及带 `@Inject` 的自定义校验器行为完全保持一致。

## 后果与验证

- 宿主容器内的默认 `io.micronaut.validation.validator.Validator` / `jakarta.validation.Validator` 与 `ValidatorFactory` 保持宿主自身配置（未引入其他实现时为 Micronaut 原生 `DefaultValidator` 与 `DefaultValidatorFactory`）。
- 仅校验 Flow 领域模型或插件对象时，测试与内部调用应注入 `ModelValidator` 而非直接注入容器全局 `Validator`。
- 通过 `ValidatorIsolationTest`、`PropertyValueExtractorTest`、`FlowableConcurrencyValidationTest`、`verifyRuntimeIsolation` 及全量编译测试验证隔离效果与既有校验行为。
