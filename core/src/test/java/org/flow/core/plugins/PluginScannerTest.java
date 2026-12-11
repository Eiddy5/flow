package org.flow.core.plugins;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Objects;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.flow.core.models.tasks.RunnableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.models.tasks.VoidOutput;
import org.flow.core.runners.RunContext;
import org.flow.plugin.api.Plugin;
import org.flow.plugin.api.annotations.Plugin.Priority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.swagger.v3.oas.annotations.Hidden;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import static org.assertj.core.api.Assertions.assertThat;

class PluginScannerTest {
    @Test
    void scanPlugins() throws URISyntaxException {
        Path plugins = Paths.get(Objects.requireNonNull(PluginScannerTest.class.getClassLoader().getResource("plugins")).toURI());

        PluginScanner pluginScanner = new PluginScanner(PluginScannerTest.class.getClassLoader());
        List<RegisteredPlugin> scan = pluginScanner.scan(plugins);

        assertThat(scan.size()).isEqualTo(2);
        RegisteredPlugin templatePlugin = scan
            .stream()
            .filter(rp -> rp.group().equals("org.flow.plugin.templates"))
            .findFirst()
            .orElseThrow();
        assertThat(templatePlugin.getManifest().getMainAttributes().getValue("X-Flow-Group")).isEqualTo("org.flow.plugin.templates");
        assertThat(templatePlugin.allClass()).extracting(Class::getName)
            .containsExactly("org.flow.plugin.templates.ExampleTask");
        for (RegisteredPlugin plugin : scan) {
            assertThat(plugin.allClass()).isNotEmpty().allSatisfy(type ->
                assertThat(Plugin.class.isAssignableFrom(type)).isTrue());
        }
    }

    @Test
    void scanCoreDiscoversBuiltinAndValidCustomPluginsAndRejectsInvalidAnnotatedClasses() {
        PluginScanner pluginScanner = new PluginScanner(PluginScannerTest.class.getClassLoader());
        RegisteredPlugin scan = pluginScanner.scan();

        assertThat(scan.getManifest().getMainAttributes().getValue("X-Flow-Group")).isEqualTo("org.flow.plugin.core");

        List<String> discoveredNames = scan.allClass().stream().map(Class::getName).toList();
        // 内置核心插件与索引日志插件无需 META-INF/services 均应被发现
        assertThat(discoveredNames).contains(
            "org.flow.plugin.core.flow.Pause",
            "org.flow.plugin.core.flow.Subflow",
            "org.flow.plugin.core.flow.Sequential",
            "org.flow.plugin.core.log.Log",
            "org.flow.plugin.core.trigger.Schedule",
            "org.flow.indexer.jdbc.postgres.PostgresLogDataStore",
            ValidCustomTask.class.getName()
        );

        // 严格防误判：只标 @Plugin 未继承 Task/Plugin、未归属已知插件体系、抽象类、@Hidden、无 public 无参构造均不注册
        assertThat(discoveredNames).doesNotContain(
            AnnotatedPlainClassWithoutPluginInterface.class.getName(),
            AnnotatedUnknownPluginSubtype.class.getName(),
            AbstractAnnotatedTask.class.getName(),
            HiddenAnnotatedTask.class.getName(),
            NoDefaultConstructorTask.class.getName()
        );
    }

    @Test
    void scanExternalPluginJarWithoutServiceFile(@TempDir Path tempDir) throws IOException {
        Path pluginJar = tempDir.resolve("custom-plugin-without-services.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(pluginJar))) {
            jos.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            jos.write("""
                Manifest-Version: 1.0
                X-Flow-Title: custom-no-services
                X-Flow-Group: org.example.custom
                """.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();

            addClassToJar(jos, ValidCustomTask.class);
            addClassToJar(jos, AnnotatedPlainClassWithoutPluginInterface.class);
            addClassToJar(jos, HiddenAnnotatedTask.class);
        }

        PluginScanner pluginScanner = new PluginScanner(PluginScannerTest.class.getClassLoader());
        List<RegisteredPlugin> scanned = pluginScanner.scan(tempDir);

        assertThat(scanned).hasSize(1);
        RegisteredPlugin custom = scanned.getFirst();
        assertThat(custom.group()).isEqualTo("org.example.custom");
        assertThat(custom.allClass())
            .extracting(Class::getName)
            .containsExactly(ValidCustomTask.class.getName());
    }

    @Test
    void scanPackagesFilterKeepsBuiltinPlugins() {
        List<String> prefixes = PluginScanner.parseScanPackages("org.cses, com.example.custom");
        assertThat(prefixes).containsExactly("org/cses/", "com/example/custom/");

        PluginScanner filteredScanner = new PluginScanner(PluginScannerTest.class.getClassLoader(), List.of("org.cses"));
        RegisteredPlugin scan = filteredScanner.scan();
        assertThat(scan.allClass())
            .extracting(Class::getName)
            .contains("org.flow.plugin.core.flow.Pause", "org.flow.plugin.core.log.Log");
    }

    private static void addClassToJar(JarOutputStream jos, Class<?> clazz) throws IOException {
        String resourcePath = clazz.getName().replace('.', '/') + ".class";
        try (InputStream in = Objects.requireNonNull(clazz.getClassLoader().getResourceAsStream(resourcePath))) {
            jos.putNextEntry(new JarEntry(resourcePath));
            in.transferTo(jos);
            jos.closeEntry();
        }
    }

    @org.flow.plugin.api.annotations.Plugin
    @SuperBuilder
    @NoArgsConstructor
    public static class ValidCustomTask extends Task implements RunnableTask<VoidOutput> {
        @Override
        public VoidOutput run(RunContext runContext) {
            return null;
        }
    }

    @org.flow.plugin.api.annotations.Plugin
    public static class AnnotatedPlainClassWithoutPluginInterface {
        public AnnotatedPlainClassWithoutPluginInterface() {
        }
    }

    @org.flow.plugin.api.annotations.Plugin(priority = Priority.PRIMARY)
    public static class AnnotatedUnknownPluginSubtype implements Plugin {
        public AnnotatedUnknownPluginSubtype() {
        }
    }

    @org.flow.plugin.api.annotations.Plugin
    @NoArgsConstructor
    public abstract static class AbstractAnnotatedTask extends Task implements RunnableTask<VoidOutput> {
    }

    @Hidden
    @org.flow.plugin.api.annotations.Plugin
    @SuperBuilder
    @NoArgsConstructor
    public static class HiddenAnnotatedTask extends Task implements RunnableTask<VoidOutput> {
        @Override
        public VoidOutput run(RunContext runContext) {
            return null;
        }
    }

    @org.flow.plugin.api.annotations.Plugin
    public static class NoDefaultConstructorTask extends Task implements RunnableTask<VoidOutput> {
        public NoDefaultConstructorTask(String requiredArg) {
        }

        @Override
        public VoidOutput run(RunContext runContext) {
            return null;
        }
    }
}
