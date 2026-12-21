package org.flow.http.plugins;

import java.util.List;

import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;
import org.paas.response.wrapper.annotation.SkipResponseWrap;

/** Publishes the Flow plugin catalog through the host's PaaS HTTP server. */
@Controller("/flow/plugins")
@Requires(property = "flow.http.plugins.enabled", notEquals = "false")
@SkipResponseWrap
@ExecuteOn(TaskExecutors.BLOCKING)
public final class PluginController {
    private final PluginQueries plugins;

    public PluginController(PluginQueries plugins) {
        this.plugins = plugins;
    }

    /**
     * 列出已注册的插件类型摘要，支持按类别、是否对外暴露及通用标签筛选。
     * <p>
     * 省略可选查询参数时不过滤对应维度；传入空白的 {@code category} 或 {@code tag} 时返回 {@code 400 Bad Request}。
     *
     * @param category 插件注册类别（如 {@code tasks}、{@code triggers}）；为 {@code null} 时不过滤，空白时返回 400
     * @param exposed 是否允许对外暴露给编排目录；为 {@code null} 时不过滤，{@code true} 仅返回对外暴露插件，{@code false} 仅返回未暴露插件
     * @param tag 通用标签筛选条件（忽略大小写）；为 {@code null} 时不过滤，空白时返回 400
     * @return 符合筛选条件的插件摘要列表；参数非法时返回 400 响应
     */
    @Get
    public HttpResponse<List<PluginModels.Metadata>> list(
        @QueryValue @Nullable String category,
        @QueryValue @Nullable Boolean exposed,
        @QueryValue @Nullable String tag
    ) {
        if ((category != null && category.isBlank()) || (tag != null && tag.isBlank())) {
            return HttpResponse.badRequest();
        }
        return HttpResponse.ok(plugins.list(category, exposed, tag));
    }

    /** Returns the configuration schema, examples and output fields for one canonical type. */
    @Get("/{type}")
    public HttpResponse<PluginModels.Details> detail(@PathVariable String type) {
        if (type.isBlank()) {
            return HttpResponse.badRequest();
        }
        return plugins.detail(type).map(HttpResponse::ok).orElseGet(HttpResponse::notFound);
    }

    /** Lists the loaded versions of a registered canonical type. */
    @Get("/{type}/versions")
    public HttpResponse<List<String>> versions(@PathVariable String type) {
        if (type.isBlank()) {
            return HttpResponse.badRequest();
        }
        return plugins.versions(type).map(HttpResponse::ok).orElseGet(HttpResponse::notFound);
    }
}
