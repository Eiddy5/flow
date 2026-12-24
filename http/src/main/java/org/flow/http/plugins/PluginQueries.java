package org.flow.http.plugins;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.inject.Singleton;
import org.flow.core.docs.JsonSchemaGenerator;
import org.flow.core.plugins.PluginClassAndMetadata;
import org.flow.core.services.PluginService;
import org.flow.plugin.api.Plugin;
import org.flow.plugin.api.annotations.PluginSubGroup;

/** Builds HTTP representations of entries from the engine's existing plugin registry. */
@Singleton
class PluginQueries {
    private final PluginService plugins;
    private final JsonSchemaGenerator schemas;

    PluginQueries(PluginService plugins, JsonSchemaGenerator schemas) {
        this.plugins = plugins;
        this.schemas = schemas;
    }

    /**
     * 按可选的类别、是否对外暴露及标签条件查询已注册插件的元数据列表，结果按规范类型名升序排列。
     *
     * @param category 插件注册类别；为 {@code null} 时不按类别过滤
     * @param exposed 是否对外暴露筛选；为 {@code null} 时不过滤，{@code true} 仅返回暴露插件，{@code false} 仅返回未暴露插件
     * @param tag 通用标签筛选（忽略大小写）；为 {@code null} 时不过滤，非空时去除首尾空白后匹配
     * @return 满足全部筛选条件的插件元数据列表；无匹配项时返回空列表
     */
    List<PluginModels.Metadata> list(String category, Boolean exposed, String tag) {
        String normalizedTag = tag == null ? null : tag.strip();
        Map<String, CatalogEntry> types = new TreeMap<>();
        entries().forEach(entry -> types.merge(entry.type().getName(), entry, (first, second) ->
            registeredType(second.type().getName()).filter(second.type()::equals).isPresent() ? second : first
        ));
        return types.values().stream()
            .filter(entry -> category == null || category.equals(entry.category()))
            .filter(entry -> exposed == null || Plugin.isExposed(entry.type()) == exposed)
            .filter(entry -> normalizedTag == null || matchesTag(entry.type(), normalizedTag))
            .map(CatalogEntry::metadata)
            .toList();
    }

    Optional<PluginModels.Details> detail(String type) {
        return registeredType(type)
            .flatMap(registered -> entries().filter(entry -> entry.type().equals(registered)).findFirst())
            .map(this::detail);
    }

    Optional<List<String>> versions(String type) {
        return registeredType(type).map(registered -> plugins.versions(registered.getName()));
    }

    private Optional<Class<?>> registeredType(String type) {
        return plugins.plugin(type)
            .<Class<?>>map(PluginClassAndMetadata::type)
            .filter(registered -> registered.getName().equals(type));
    }

    private Stream<CatalogEntry> entries() {
        return plugins.plugins().stream().flatMap(bundle -> bundle.allClassGrouped().entrySet().stream()
            .flatMap(category -> category.getValue().stream()
                .map(type -> new CatalogEntry(type, category.getKey(), bundle.group()))));
    }

    private PluginModels.Details detail(CatalogEntry entry) {
        Map<String, Object> schema = schemas.properties(null, entry.type());
        schema.putIfAbsent("type", "object");
        List<PluginModels.Output> outputs = schemas.outputProperties(entry.type()).entrySet().stream()
            .map(property -> {
                Map<?, ?> attributes = (Map<?, ?>) property.getValue();
                String description = text(attributes.get("description"));
                return new PluginModels.Output(property.getKey(), text(attributes.get("type")),
                    description != null ? description : text(attributes.get("title")));
            })
            .toList();
        return new PluginModels.Details(entry.metadata(), schema, examples(entry.type()), outputs);
    }

    private static List<PluginModels.Example> examples(Class<?> type) {
        org.flow.plugin.api.annotations.Plugin annotation = type.getAnnotation(org.flow.plugin.api.annotations.Plugin.class);
        if (annotation == null) {
            return List.of();
        }
        return Arrays.stream(annotation.examples())
            .map(example -> new PluginModels.Example(example.title(), example.lang(), example.full(),
                List.of(String.join("\n", example.code()).split("\\R", -1))))
            .toList();
    }

    private static String text(Object value) {
        return value instanceof String string && !string.isBlank() ? string : null;
    }

    /**
     * 判断指定插件类是否包含给定标签（忽略大小写）。
     *
     * @param type 插件类；不能为 {@code null}
     * @param tag 已去空白的待匹配标签；不能为 {@code null}
     * @return 插件标签列表中存在忽略大小写匹配项时返回 {@code true}，否则返回 {@code false}
     */
    private static boolean matchesTag(Class<?> type, String tag) {
        if (tag.isEmpty()) {
            return false;
        }
        return Plugin.getTags(type).stream().anyMatch(candidate -> candidate.equalsIgnoreCase(tag));
    }

    /**
     * 读取插件所在包上通过 {@link PluginSubGroup} 声明的标题。
     *
     * @param type 插件类；不能为 {@code null}
     * @return 非空白的包级子分组标题；未声明注解或标题为空白时返回 {@code null}
     */
    private static String subGroupTitle(Class<?> type) {
        Package pkg = type.getPackage();
        if (pkg == null) {
            return null;
        }
        PluginSubGroup subGroup = pkg.getDeclaredAnnotation(PluginSubGroup.class);
        return subGroup == null ? null : text(subGroup.title());
    }

    private record CatalogEntry(Class<?> type, String category, String group) {
        /**
         * 从当前目录条目对应的插件类提取对外元数据。
         *
         * @return 填充了类型、类别、标题、说明、分组、暴露标志、标签、短标识和子分组标题的元数据对象
         */
        PluginModels.Metadata metadata() {
            Schema schema = type.getAnnotation(Schema.class);
            String title = schema == null ? null : text(schema.title());
            String description = schema == null ? null : text(schema.description());
            boolean exposed = Plugin.isExposed(type);
            List<String> tags = Plugin.getTags(type);
            String id = Plugin.getId(type).map(PluginQueries::text).orElse(null);
            String subGroupTitle = subGroupTitle(type);
            return new PluginModels.Metadata(
                type.getName(),
                category,
                title != null ? title : type.getSimpleName(),
                description,
                group,
                exposed,
                tags,
                id,
                subGroupTitle
            );
        }
    }
}
