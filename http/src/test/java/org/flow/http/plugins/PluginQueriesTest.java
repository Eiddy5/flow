package org.flow.http.plugins;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.flow.core.docs.JsonSchemaGenerator;
import org.flow.core.plugins.PluginClassAndMetadata;
import org.flow.core.plugins.RegisteredPlugin;
import org.flow.core.services.PluginService;
import org.flow.http.plugins.fixture.ExposedCatalogTask;
import org.flow.http.plugins.fixture.HiddenTaggedTask;
import org.flow.plugin.core.http.Request;
import org.flow.plugin.core.log.Log;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PluginQueriesTest {

    /**
     * 验证 {@link PluginQueries#list(String, Boolean, String)} 的全量返回、过滤组合与元数据字段提取。
     */
    @Test
    void listsAndFiltersPluginsWithExtendedMetadata() {
        PluginService pluginService = mock(PluginService.class);
        JsonSchemaGenerator schemas = mock(JsonSchemaGenerator.class);
        RegisteredPlugin bundle = mock(RegisteredPlugin.class);

        when(bundle.group()).thenReturn("org.flow.plugin.core");
        when(bundle.allClassGrouped()).thenReturn(Map.of(
            "tasks", List.of(Log.class, Request.class, ExposedCatalogTask.class, HiddenTaggedTask.class)
        ));
        when(pluginService.plugins()).thenReturn(List.of(bundle));
        stubRegistered(pluginService, Log.class);
        stubRegistered(pluginService, Request.class);
        stubRegistered(pluginService, ExposedCatalogTask.class);
        stubRegistered(pluginService, HiddenTaggedTask.class);

        PluginQueries queries = new PluginQueries(pluginService, schemas);

        List<PluginModels.Metadata> all = queries.list(null, null, null);
        assertEquals(4, all.size());

        List<PluginModels.Metadata> exposed = queries.list("tasks", true, null);
        assertEquals(1, exposed.size());
        PluginModels.Metadata exposedMeta = exposed.get(0);
        assertEquals(ExposedCatalogTask.class.getName(), exposedMeta.type());
        assertTrue(exposedMeta.exposed());
        assertEquals(List.of("notify", "action"), exposedMeta.tags());
        assertEquals("exposedcatalog", exposedMeta.id());
        assertEquals("Sample Catalog", exposedMeta.subGroupTitle());

        List<PluginModels.Metadata> hiddenByTag = queries.list("tasks", false, " action ");
        assertEquals(1, hiddenByTag.size());
        PluginModels.Metadata hiddenMeta = hiddenByTag.get(0);
        assertEquals(HiddenTaggedTask.class.getName(), hiddenMeta.type());
        assertFalse(hiddenMeta.exposed());
        assertEquals(List.of("internal-only", "Action"), hiddenMeta.tags());
        assertNull(hiddenMeta.id());
        assertEquals("Sample Catalog", hiddenMeta.subGroupTitle());

        PluginModels.Metadata logMeta = all.stream()
            .filter(item -> item.type().equals(Log.class.getName()))
            .findFirst()
            .orElseThrow();
        assertFalse(logMeta.exposed());
        assertEquals(List.of(), logMeta.tags());
        assertNull(logMeta.id());
        assertNull(logMeta.subGroupTitle());

        PluginModels.Metadata httpMeta = all.stream()
            .filter(item -> item.type().equals(Request.class.getName()))
            .findFirst()
            .orElseThrow();
        assertFalse(httpMeta.exposed());
        assertEquals(List.of(), httpMeta.tags());
        assertNull(httpMeta.id());
        assertEquals("HTTP", httpMeta.subGroupTitle());

        assertTrue(queries.list(null, null, "   ").isEmpty());
    }

    /**
     * 验证 {@link PluginModels.Metadata} 紧凑构造方法对 {@code tags} 进行空值归一化与不可变防御复制。
     */
    @Test
    void metadataDefensivelyCopiesTags() {
        PluginModels.Metadata withNullTags = new PluginModels.Metadata(
            "t", "tasks", "T", null, null, false, null, null, null
        );
        assertEquals(List.of(), withNullTags.tags());
        assertThrows(UnsupportedOperationException.class, () -> withNullTags.tags().add("x"));

        List<String> mutable = new ArrayList<>(List.of("a"));
        PluginModels.Metadata copied = new PluginModels.Metadata(
            "t", "tasks", "T", null, null, true, mutable, "id", "Sub"
        );
        mutable.add("b");
        assertEquals(List.of("a"), copied.tags());
        assertThrows(UnsupportedOperationException.class, () -> copied.tags().add("c"));
    }

    /**
     * 为模拟的 {@link PluginService} 注册指定插件类的解析映射。
     *
     * @param pluginService 模拟的插件服务
     * @param pluginClass 待注册的插件类
     */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static void stubRegistered(PluginService pluginService, Class<?> pluginClass) {
        PluginClassAndMetadata metadata = mock(PluginClassAndMetadata.class);
        when(metadata.type()).thenReturn((Class) pluginClass);
        when(pluginService.plugin(pluginClass.getName())).thenReturn(Optional.of(metadata));
    }
}
