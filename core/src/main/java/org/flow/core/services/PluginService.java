package org.flow.core.services;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.flow.core.plugins.PluginClassAndMetadata;
import org.flow.core.plugins.PluginRegistry;
import org.flow.core.plugins.RegisteredPlugin;
import org.flow.plugin.api.Plugin;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 读取当前引擎全局插件注册表的公开查询入口，内部委托至 {@link FlowCatalogService}，
 * 保持与 {@code http} 及 {@code tooling} 模块原有调用签名完全兼容。
 */
@Singleton
public class PluginService {
    private FlowCatalogService catalogService;

    /**
     * 使用统一的插件目录门面构造兼容查询入口。
     *
     * @param catalogService 统一插件目录门面；不能为 {@code null}
     * @throws NullPointerException 当 {@code catalogService} 为 {@code null} 时抛出
     */
    @Inject
    public PluginService(FlowCatalogService catalogService) {
        this.catalogService = Objects.requireNonNull(catalogService, "catalogService must not be null");
    }

    /**
     * 兼容直接传入 {@link PluginRegistry} 的构造方式，不创建第二份插件目录。
     *
     * @param registry 同一容器中的插件注册表；不能为 {@code null}
     * @throws NullPointerException 当 {@code registry} 为 {@code null} 时抛出
     */
    public PluginService(PluginRegistry registry) {
        this(new FlowCatalogService(registry, null));
    }

    /**
     * 返回当前引擎的全局注册插件列表快照。
     *
     * @return 不可修改的列表快照，目录为空时返回空列表；插件元数据对象仍来自注册表
     */
    public List<RegisteredPlugin> plugins() {
        return catalogService.plugins();
    }

    /**
     * 按标识查询全局注册表中的插件类型及元数据。
     *
     * @param identifier 插件类型标识；不能为 {@code null} 或空白
     * @return 注册表中的插件元数据；未知类型返回空值
     * @throws IllegalArgumentException 插件标识为 {@code null} 或空白时抛出
     */
    public Optional<PluginClassAndMetadata<? extends Plugin>> plugin(String identifier) {
        return catalogService.plugin(identifier);
    }

    /**
     * 查询全局注册表中指定插件类型的已加载版本。
     *
     * @param type 插件类型标识；不能为 {@code null} 或空白
     * @return 不可修改的版本列表；未知类型返回空列表
     * @throws IllegalArgumentException 插件类型为 {@code null} 或空白时抛出
     */
    public List<String> versions(String type) {
        return catalogService.versions(type);
    }
}
