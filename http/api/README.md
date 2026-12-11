# Flow HTTP API 索引

| 模块 | 说明 | API 文档 |
| --- | --- | --- |
| 插件 | Flow 通过 PaaS Web 提供插件发现、详情和已加载版本查询 | [插件 API](./flow-plugins-api.json) |

## 宿主接入

`http` 模块已聚合进根制品 `org.flow:flow`，宿主只需引入单一依赖并沿用宿主的 PaaS Web 依赖（Java 25）：

```groovy
dependencies {
    implementation('org.flow:flow:2.0.6')
}
```

通过 CSES 的 HTTP 鉴权入口保护 `/flow/plugins` 和 `/flow/plugins/**`，然后在宿主配置中启用插件路由。PaaS 的 `@UserSession` 参数绑定只覆盖声明了该参数的接口，此处由宿主的路由级鉴权处理。

```yaml
flow:
  http:
    plugins:
      enabled: true
```

客户端沿用 CSES 的地址、端口和登录凭据，可直接请求 `GET /flow/plugins?category=tasks`。Micronaut 从 Flow 依赖中发现 `org.flow.http.plugins.PluginController` 并处理请求。PaaS 响应过滤器按 `@SkipResponseWrap` 保留契约中的原生 JSON 响应。

## 验证

在 Flow 仓库运行 `./gradlew :http:test :verifyRuntimeIsolation`，验证宿主 HTTP 路由和引擎依赖隔离。
