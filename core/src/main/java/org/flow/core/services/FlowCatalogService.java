package org.flow.core.services;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

import org.flow.core.docs.JsonSchemaGenerator;
import org.flow.core.plugins.PluginClassAndMetadata;
import org.flow.core.plugins.PluginRegistry;
import org.flow.core.plugins.RegisteredPlugin;
import org.flow.plugin.api.Plugin;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 统一的插件目录与 JSON Schema 对外查询门面，收口插件注册表检索、按类别/暴露态/标签筛选
 * 以及属性与输出 Schema 生成能力，避免宿主业务模块直接依赖底层注册表与 Schema 生成器。
 */
@Singleton
public class FlowCatalogService {
    private PluginRegistry registry;
    private JsonSchemaGenerator schemaGenerator;

    /**
     * 使用插件注册表与可选 Schema 生成器构造插件目录门面。
     *
     * @param registry 引擎全局插件注册表；不能为 {@code null}
     * @param schemaGenerator JSON Schema 生成器；为 {@code null} 时基于 {@code registry} 自动创建
     * @throws NullPointerException 当 {@code registry} 为 {@code null} 时抛出
     */
    @Inject
    public FlowCatalogService(PluginRegistry registry, @Nullable JsonSchemaGenerator schemaGenerator) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
        this.schemaGenerator = schemaGenerator != null ? schemaGenerator : new JsonSchemaGenerator(registry);
    }

    /**
     * 返回当前引擎全局已注册插件包的不可变快照列表。
     *
     * @return 不可修改的插件包列表快照；目录为空时返回空列表
     */
    public List<RegisteredPlugin> plugins() {
        return List.copyOf(registry.plugins());
    }

    /**
     * 按规范类名或短别名查询插件类型及元数据。
     *
     * @param identifier 插件类型标识或别名；不能为 {@code null} 或空白
     * @return 匹配的插件元数据；未知标识返回 {@link Optional#empty()}
     * @throws IllegalArgumentException 当 {@code identifier} 为 {@code null} 或空白时抛出
     */
    public Optional<PluginClassAndMetadata<? extends Plugin>> plugin(String identifier) {
        return registry.findMetadataByIdentifier(requireQueryKey(identifier, "identifier"));
    }

    /**
     * 查询指定插件类型的全部已加载版本列表。
     *
     * @param type 插件类型标识；不能为 {@code null} 或空白
     * @return 不可修改的版本号列表；未知类型返回空列表
     * @throws IllegalArgumentException 当 {@code type} 为 {@code null} 或空白时抛出
     */
    public List<String> versions(String type) {
        return List.copyOf(registry.getAllVersionsForType(requireQueryKey(type, "type")));
    }

    /**
     * 生成指定插件类型的配置属性 JSON Schema。
     *
     * @param type 插件规范类型标识或别名；不能为 {@code null} 或空白
     * @return 包含配置属性 Schema 的不可变映射；插件未注册时返回 {@link Optional#empty()}
     * @throws IllegalArgumentException 当 {@code type} 为 {@code null} 或空白时抛出
     */
    public Optional<Map<String, Object>> propertiesSchema(String type) {
        return plugin(type).map(metadata -> {
            Map<String, Object> generated = schemaGenerator.properties(null, metadata.type());
            Map<String, Object> result = new LinkedHashMap<>(generated);
            result.putIfAbsent("type", "object");
            return Collections.unmodifiableMap(result);
        });
    }

    /**
     * 生成指定插件类型的输出字段 JSON Schema 属性映射。
     *
     * @param type 插件规范类型标识或别名；不能为 {@code null} 或空白
     * @return 以输出字段名为键的不可变映射；插件未注册时返回 {@link Optional#empty()}
     * @throws IllegalArgumentException 当 {@code type} 为 {@code null} 或空白时抛出
     */
    public Optional<Map<String, Object>> outputsSchema(String type) {
        return plugin(type).map(metadata -> {
            Map<String, Object> generated = schemaGenerator.outputProperties(metadata.type());
            return Collections.unmodifiableMap(new LinkedHashMap<>(generated));
        });
    }

    /**
     * 按可选的注册类别、对外暴露标记与通用标签筛选已注册插件类型，结果按规范类名升序排列。
     *
     * @param category 插件类别（如 {@code tasks}、{@code triggers}）；为 {@code null} 时不过滤
     * @param exposed 是否对外暴露给编排目录；为 {@code null} 时不过滤
     * @param tag 通用标签（忽略大小写）；为 {@code null} 时不过滤
     * @return 满足全部筛选条件的插件类型元数据不可变列表
     * @throws IllegalArgumentException 当 {@code category} 或 {@code tag} 为非空空白串时抛出
     */
    public List<PluginClassAndMetadata<? extends Plugin>> listTypes(
        @Nullable String category,
        @Nullable Boolean exposed,
        @Nullable String tag
    ) {
        if (category != null && category.isBlank()) {
            throw new IllegalArgumentException("category 不能为空");
        }
        if (tag != null && tag.isBlank()) {
            throw new IllegalArgumentException("tag 不能为空");
        }
        String normalizedCategory = category == null ? null : category.trim();
        String normalizedTag = tag == null ? null : tag.strip();

        Map<String, Class<?>> uniqueTypes = new TreeMap<>();
        for (RegisteredPlugin bundle : registry.plugins()) {
            for (Map.Entry<String, List<Class>> groupEntry : bundle.allClassGrouped().entrySet()) {
                if (normalizedCategory != null && !normalizedCategory.equals(groupEntry.getKey())) {
                    continue;
                }
                for (Class<?> pluginClass : groupEntry.getValue()) {
                    uniqueTypes.putIfAbsent(pluginClass.getName(), pluginClass);
                }
            }
        }

        List<PluginClassAndMetadata<? extends Plugin>> results = new ArrayList<>();
        for (Map.Entry<String, Class<?>> entry : uniqueTypes.entrySet()) {
            Class<?> pluginClass = entry.getValue();
            if (exposed != null && Plugin.isExposed(pluginClass) != exposed) {
                continue;
            }
            if (normalizedTag != null && !matchesTag(pluginClass, normalizedTag)) {
                continue;
            }
            registry.findMetadataByIdentifier(entry.getKey()).ifPresent(results::add);
        }
        return List.copyOf(results);
    }

    /**
     * 判断指定插件类是否包含目标标签（忽略大小写）。
     *
     * @param pluginClass 插件类
     * @param tag 已去除首尾空白的目标标签
     * @return 匹配返回 {@code true}，否则返回 {@code false}
     */
    private static boolean matchesTag(Class<?> pluginClass, String tag) {
        for (String candidate : Plugin.getTags(pluginClass)) {
            if (candidate.equalsIgnoreCase(tag)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 校验查询参数非空非空白并去除首尾空白。
     *
     * @param value 待校验参数值
     * @param name 参数名称
     * @return 规范化后的查询键
     * @throws IllegalArgumentException 当值为 {@code null} 或空白时抛出
     */
    private static String requireQueryKey(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        return value.trim();
    }
}
