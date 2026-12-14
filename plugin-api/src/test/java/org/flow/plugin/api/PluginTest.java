package org.flow.plugin.api;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import org.flow.plugin.api.annotations.Plugin;

class PluginTest {

    @Test
    void shouldReturnTrueForInternal() {
        Assertions.assertTrue(org.flow.plugin.api.Plugin.isInternal(TestPlugin.class));
    }

    @Test
    void shouldReturnTrueForPrimary() {
        Assertions.assertTrue(org.flow.plugin.api.Plugin.isPrimary(TestPlugin.class));
    }

    @Test
    void shouldReturnPluginId() {
        Assertions.assertEquals(Optional.of("test"), org.flow.plugin.api.Plugin.getId(TestPlugin.class));
    }

    /**
     * 验证未标注注解或未显式设置 {@code exposed} 时默认返回 {@code false}，显式设置为 {@code true} 时返回 {@code true}。
     */
    @Test
    void shouldResolveExposedFlagWithDefaultFalse() {
        Assertions.assertFalse(org.flow.plugin.api.Plugin.isExposed(UnannotatedPlugin.class));
        Assertions.assertFalse(org.flow.plugin.api.Plugin.isExposed(TestPlugin.class));
        Assertions.assertTrue(org.flow.plugin.api.Plugin.isExposed(ExposedTaggedPlugin.class));
    }

    /**
     * 验证传入 {@code null} 调用 {@code isExposed} 时抛出 {@link NullPointerException}。
     */
    @Test
    void shouldRejectNullWhenCheckingExposed() {
        Assertions.assertThrows(NullPointerException.class, () -> org.flow.plugin.api.Plugin.isExposed(null));
    }

    /**
     * 验证 {@code getTags} 对空白标签过滤、首尾去空白、保序去重及返回不可变列表的行为。
     */
    @Test
    void shouldNormalizeAndDeduplicateTagsInDeclarationOrder() {
        List<String> emptyFromUnannotated = org.flow.plugin.api.Plugin.getTags(UnannotatedPlugin.class);
        Assertions.assertTrue(emptyFromUnannotated.isEmpty());
        Assertions.assertThrows(UnsupportedOperationException.class, () -> emptyFromUnannotated.add("x"));

        List<String> emptyFromDefault = org.flow.plugin.api.Plugin.getTags(TestPlugin.class);
        Assertions.assertTrue(emptyFromDefault.isEmpty());
        Assertions.assertThrows(UnsupportedOperationException.class, () -> emptyFromDefault.add("x"));

        List<String> tags = org.flow.plugin.api.Plugin.getTags(ExposedTaggedPlugin.class);
        Assertions.assertEquals(List.of("alpha", "beta", "Gamma"), tags);
        Assertions.assertThrows(UnsupportedOperationException.class, () -> tags.add("delta"));
    }

    /**
     * 验证传入 {@code null} 调用 {@code getTags} 时抛出 {@link NullPointerException}。
     */
    @Test
    void shouldRejectNullWhenGettingTags() {
        Assertions.assertThrows(NullPointerException.class, () -> org.flow.plugin.api.Plugin.getTags(null));
    }

    @Plugin(internal = true, priority = Plugin.Priority.PRIMARY)
    @Plugin.Id("test")
    public static class TestPlugin implements org.flow.plugin.api.Plugin {

    }

    @Plugin(
        exposed = true,
        tags = { " alpha ", "", "   ", "beta", "alpha", "\tbeta\n", "Gamma" }
    )
    public static class ExposedTaggedPlugin implements org.flow.plugin.api.Plugin {

    }

    public static class UnannotatedPlugin implements org.flow.plugin.api.Plugin {

    }
}
