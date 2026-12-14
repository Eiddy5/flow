package org.flow.plugin.api.annotations;

import java.lang.annotation.*;

import org.flow.plugin.api.enums.MonacoLanguages;

import static java.lang.annotation.RetentionPolicy.RUNTIME;

@Documented
@Inherited
@Retention(RUNTIME)
@Target({ ElementType.TYPE, ElementType.ANNOTATION_TYPE })
public @interface Plugin {
    Example[] examples() default {};

    Metric[] metrics() default {};

    /**
     * @return whether the plugin is in beta
     */
    boolean beta() default false;

    /**
     * Specifies whether the annotated plugin class is internal to Flow.
     * <p>
     * An internal plugin can be resolved through the PluginRegistry, but cannot
     * be referenced directly in a YAML flow definition.
     *
     * @return {@code true} if the plugin is internal. Otherwise {@code false}.
     */
    boolean internal() default false;

    /**
     * 声明该插件是否允许对外暴露给可视化编排器或业务目录。
     * <p>
     * 默认值为 {@code false}（白名单制），仅用于目录发现过滤，不影响现有 YAML 解析与执行行为。
     *
     * @return {@code true} 表示允许对外暴露，{@code false} 表示默认不对外暴露
     */
    boolean exposed() default false;

    /**
     * 声明该插件的通用标签列表。
     * <p>
     * 标签由调用方或宿主按需用于目录筛选，Flow 引擎本身不赋予固定业务语义。
     *
     * @return 标签数组；未声明时为空数组
     */
    String[] tags() default {};

    /**
     * Specifies optional plugin aliases.
     * <p>
     * Aliases are alternate name for the plugin that will resolve to the class annotated.
     * For the moment, aliases are considered as deprecated plugins replaced by the class annotated.
     */
    String[] aliases() default {};

    Priority priority() default Priority.SECONDARY;

    /**
     *
     * @return the main language used for the plugin
     */
    MonacoLanguages language() default MonacoLanguages.NONE;

    enum Priority {
        PRIMARY,
        SECONDARY
    }

    @Documented
    @Inherited
    @Retention(RUNTIME)
    @Target({ ElementType.TYPE })
    @interface Id {
        /**
         * Specifies the unique ID for identifying a plugin. ID is case-insensitive.
         * 
         * @return The string identifier.
         */
        String value();
    }
}
