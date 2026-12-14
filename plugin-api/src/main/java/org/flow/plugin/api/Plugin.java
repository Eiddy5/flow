package org.flow.plugin.api;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.flow.plugin.api.annotations.Plugin.Id;

import jakarta.validation.constraints.NotNull;

/**
 * Top-level interface for the Flow plugins.
 */
public interface Plugin {

    /**
     * Gets the type of this plugin.
     *
     * @return the string type of the plugin.
     */
    @NotNull
    default String getType() {
        return this.getClass().getCanonicalName();
    }

    /**
     * Static helper method to get the aliases of a given plugin.
     *
     * @param plugin The plugin type.
     * @return {@code true} if the plugin is internal.
     */
    static Set<String> getAliases(final Class<?> plugin) {
        org.flow.plugin.api.annotations.Plugin annotation = plugin.getAnnotation(org.flow.plugin.api.annotations.Plugin.class);
        return Optional.ofNullable(annotation)
            .map(org.flow.plugin.api.annotations.Plugin::aliases)
            .stream()
            .flatMap(Arrays::stream)
            .collect(Collectors.toSet());
    }

    /**
     * Static helper method to check whether a given plugin is internal.
     *
     * @param plugin The plugin type.
     * @return {@code true} if the plugin is internal.
     */
    static boolean isInternal(final Class<?> plugin) {
        Objects.requireNonNull(plugin, "Cannot check if a plugin is internal from null");
        org.flow.plugin.api.annotations.Plugin annotation = plugin.getAnnotation(org.flow.plugin.api.annotations.Plugin.class);
        return Optional.ofNullable(annotation)
            .map(org.flow.plugin.api.annotations.Plugin::internal)
            .orElse(false);
    }

    /**
     * 判断指定插件类是否声明为允许对外暴露给编排目录。
     * <p>
     * 调用时传入插件类对象；方法读取类上的 {@link org.flow.plugin.api.annotations.Plugin} 注解，
     * 不会触发类初始化或修改输入对象。未标注该注解时默认返回 {@code false}。
     *
     * @param plugin 待检查的插件类；不能为 {@code null}
     * @return 当插件标注了 {@code @Plugin(exposed = true)} 时返回 {@code true}，否则返回 {@code false}
     * @throws NullPointerException 当 {@code plugin} 为 {@code null} 时抛出
     */
    static boolean isExposed(final Class<?> plugin) {
        Objects.requireNonNull(plugin, "Cannot check if a plugin is exposed from null");
        org.flow.plugin.api.annotations.Plugin annotation = plugin.getAnnotation(org.flow.plugin.api.annotations.Plugin.class);
        return Optional.ofNullable(annotation)
            .map(org.flow.plugin.api.annotations.Plugin::exposed)
            .orElse(false);
    }

    /**
     * 获取指定插件类声明的规范化通用标签列表。
     * <p>
     * 调用时传入插件类对象；方法读取 {@link org.flow.plugin.api.annotations.Plugin#tags()}，
     * 去除每个标签首尾空白、过滤空白项、按首次出现顺序去重，并返回不可变列表。
     *
     * @param plugin 待读取的插件类；不能为 {@code null}
     * @return 去空白、去重且保持声明顺序的不可变标签列表；未标注注解或无有效标签时返回空列表
     * @throws NullPointerException 当 {@code plugin} 为 {@code null} 时抛出
     */
    static List<String> getTags(final Class<?> plugin) {
        Objects.requireNonNull(plugin, "Cannot get plugin tags from null");
        org.flow.plugin.api.annotations.Plugin annotation = plugin.getAnnotation(org.flow.plugin.api.annotations.Plugin.class);
        if (annotation == null || annotation.tags().length == 0) {
            return List.of();
        }
        return Arrays.stream(annotation.tags())
            .filter(Objects::nonNull)
            .map(String::strip)
            .filter(tag -> !tag.isEmpty())
            .distinct()
            .toList();
    }

    /**
     * Static helper method to check whether a given plugin is deprecated.
     *
     * @param plugin The plugin type.
     * @return {@code true} if the plugin is deprecated.
     */
    static boolean isDeprecated(final Class<?> plugin) {
        Objects.requireNonNull(plugin, "Cannot check if a plugin is deprecated from null");
        Deprecated annotation = plugin.getAnnotation(Deprecated.class);
        return annotation != null;
    }

    /**
     * Static helper method to check whether a given plugin has PRIMARY priority.
     *
     * @param plugin The plugin class.
     * @return {@code true} if the plugin is annotated with {@link Plugin} and its priority is PRIMARY.
     */
    static boolean isPrimary(final Class<?> plugin) {
        Objects.requireNonNull(plugin, "Cannot check priority on null class");
        org.flow.plugin.api.annotations.Plugin annotation = plugin.getAnnotation(org.flow.plugin.api.annotations.Plugin.class);
        return Optional.ofNullable(annotation)
            .map(a -> a.priority() == org.flow.plugin.api.annotations.Plugin.Priority.PRIMARY)
            .orElse(false);
    }

    /**
     * Static helper method to get the id of a plugin.
     *
     * @param plugin The plugin type.
     * @return an optional string id.
     */
    static Optional<String> getId(final Class<?> plugin) {
        Objects.requireNonNull(plugin, "Cannot get plugin id from null");
        Id annotation = plugin.getAnnotation(Id.class);
        return Optional.ofNullable(annotation).map(Id::value).map(String::toLowerCase);
    }
}
