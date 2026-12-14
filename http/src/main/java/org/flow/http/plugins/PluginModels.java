package org.flow.http.plugins;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.micronaut.core.annotation.Introspected;

public final class PluginModels {
    private PluginModels() {
    }

    @Introspected
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Metadata(
        String type,
        String category,
        String title,
        String description,
        String group,
        boolean exposed,
        List<String> tags,
        String id,
        String subGroupTitle
    ) {
        /**
         * 规范化插件元数据中的标签列表为不可变集合。
         *
         * @param type 插件规范类型全限定名
         * @param category 插件注册类别
         * @param title 插件显示标题
         * @param description 插件说明，可为 {@code null}
         * @param group 插件分组，可为 {@code null}
         * @param exposed 是否允许对外暴露给编排目录；{@code true} 表示对外暴露，{@code false} 表示默认不暴露
         * @param tags 通用标签列表；为 {@code null} 时归一化为空列表，否则复制为不可变列表
         * @param id 插件短标识，可为 {@code null}
         * @param subGroupTitle 包级 {@code @PluginSubGroup} 声明的标题，可为 {@code null}
         */
        public Metadata {
            tags = tags == null ? List.of() : List.copyOf(tags);
        }
    }

    @Introspected
    public record Details(Metadata metadata, Map<String, Object> schema, List<Example> examples, List<Output> outputs) {
    }

    @Introspected
    public record Example(String title, String lang, boolean full, List<String> code) {
    }

    @Introspected
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Output(String name, String type, String description) {
    }
}
