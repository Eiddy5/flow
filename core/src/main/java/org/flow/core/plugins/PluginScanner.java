package org.flow.core.plugins;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Collectors;

import org.apache.commons.io.IOUtils;

import org.flow.core.app.AppBlockInterface;
import org.flow.core.app.AppPluginInterface;
import org.flow.plugin.api.Plugin;
import org.flow.core.models.assets.Asset;
import org.flow.core.models.assets.AssetExporter;
import org.flow.core.models.policies.RulePluginInterface;
import org.flow.core.models.tasks.Task;
import org.flow.core.models.tasks.logs.LogExporter;
import org.flow.core.models.tasks.runners.TaskRunner;
import org.flow.core.models.triggers.AbstractTrigger;
import org.flow.core.preview.FileRenderer;
import org.flow.core.repositories.LogDataStoreInterface;
import org.flow.core.secret.SecretPluginInterface;
import org.flow.core.storages.StorageInterface;

import io.swagger.v3.oas.annotations.Hidden;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class PluginScanner {
    ClassLoader parent;
    private final List<String> scanPackagePrefixes;

    public PluginScanner(final ClassLoader parent) {
        this(parent, List.of());
    }

    public PluginScanner(final ClassLoader parent, final List<String> scanPackages) {
        this.parent = parent;
        this.scanPackagePrefixes = PluginBytecodeScanner.normalizePackagePrefixes(scanPackages);
    }

    /**
     * 解析逗号或分号分隔的扫描包配置。
     */
    public static List<String> parseScanPackages(final String configuredPackages) {
        return PluginBytecodeScanner.parseScanPackagePrefixes(configuredPackages);
    }

    /**
     * Scans the specified top-level plugin directory for plugins.
     *
     * @param pluginPaths the absolute path to a top-level plugin directory.
     */
    public List<RegisteredPlugin> scan(final Path pluginPaths) {
        long start = System.currentTimeMillis();
        List<RegisteredPlugin> scanResult = new PluginResolver(pluginPaths)
            .resolves()
            .parallelStream()
            .map(plugin ->
            {
                log.debug("Loading plugins from path: {}", plugin.getLocation());

                final PluginClassLoader classLoader = PluginClassLoader.of(
                    plugin.getLocation(),
                    plugin.getResources(),
                    this.parent
                );

                log.debug(
                    "Scanning plugins from paths '{}' with classLoader '{}'",
                    Arrays.stream(plugin.getResources()).map(URL::getPath).collect(Collectors.joining("", "\n\t", "")),
                    classLoader
                );

                return scanClassLoader(classLoader, plugin, null);
            })
            .filter(RegisteredPlugin::isValid)
            .toList();

        int nbPlugins = scanResult.stream().mapToInt(registeredPlugin -> registeredPlugin.allClass().size()).sum();
        log.info("Registered {} plugins from {} groups (scan done in {}ms)", nbPlugins, scanResult.size(), System.currentTimeMillis() - start);
        return scanResult;
    }

    /**
     * Scans the main ClassLoader
     */
    public RegisteredPlugin scan() {
        try {
            long start = System.currentTimeMillis();
            Manifest manifest = new Manifest(
                IOUtils.toInputStream(
                    """
                        Manifest-Version: 1.0
                        X-Flow-Title: core
                        X-Flow-Group: org.flow.plugin.core
                        """,
                    StandardCharsets.UTF_8
                )
            );

            RegisteredPlugin corePlugin = scanClassLoader(PluginScanner.class.getClassLoader(), null, manifest);
            log.info("Registered {} core plugins (scan done in {}ms)", corePlugin.allClass().size(), System.currentTimeMillis() - start);
            return corePlugin;
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

    }

    @SuppressWarnings("unchecked")
    private RegisteredPlugin scanClassLoader(final ClassLoader classLoader,
        final ExternalPlugin externalPlugin,
        Manifest manifest) {
        List<Class<? extends Task>> tasks = new ArrayList<>();
        List<Class<? extends AbstractTrigger>> triggers = new ArrayList<>();
        List<Class<? extends StorageInterface>> storages = new ArrayList<>();
        List<Class<? extends SecretPluginInterface>> secrets = new ArrayList<>();
        List<Class<? extends LogDataStoreInterface>> logDataStores = new ArrayList<>();
        List<Class<? extends TaskRunner<?>>> taskRunners = new ArrayList<>();
        List<Class<? extends Asset>> assets = new ArrayList<>();
        List<Class<? extends AssetExporter<?>>> assetExporters = new ArrayList<>();
        List<Class<? extends AppPluginInterface>> apps = new ArrayList<>();
        List<Class<? extends AppBlockInterface>> appBlocks = new ArrayList<>();
        List<Class<? extends LogExporter<?>>> logExporter = new ArrayList<>();
        List<Class<? extends RulePluginInterface>> rules = new ArrayList<>();
        List<Class<? extends AdditionalPlugin>> additionalPlugins = new ArrayList<>();
        List<Class<? extends FileRenderer>> fileRenderers = new ArrayList<>();
        List<String> guides = new ArrayList<>();
        Map<String, Class<?>> aliases = new HashMap<>();

        if (manifest == null) {
            manifest = getManifest(classLoader);
        }

        Set<String> candidateClassNames = externalPlugin != null
            ? PluginBytecodeScanner.scanUrls(externalPlugin.getResources())
            : PluginBytecodeScanner.scanClasspath(classLoader, this.scanPackagePrefixes);

        for (String className : candidateClassNames) {
            try {
                Class<?> rawClass = Class.forName(className, false, classLoader);
                if (!Plugin.class.isAssignableFrom(rawClass)
                    || rawClass.isInterface()
                    || Modifier.isAbstract(rawClass.getModifiers())
                    || rawClass.isAnnotationPresent(Hidden.class)) {
                    continue;
                }

                boolean matched = true;
                if (Task.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading Task plugin: '{}'", rawClass);
                    tasks.add((Class<? extends Task>) rawClass);
                } else if (AbstractTrigger.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading Trigger plugin: '{}'", rawClass);
                    triggers.add((Class<? extends AbstractTrigger>) rawClass);
                } else if (StorageInterface.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading Storage plugin: '{}'", rawClass);
                    storages.add((Class<? extends StorageInterface>) rawClass);
                } else if (SecretPluginInterface.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading Secret plugin: '{}'", rawClass);
                    secrets.add((Class<? extends SecretPluginInterface>) rawClass);
                } else if (LogDataStoreInterface.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading LogDataStore plugin: '{}'", rawClass);
                    logDataStores.add((Class<? extends LogDataStoreInterface>) rawClass);
                } else if (TaskRunner.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading TaskRunner plugin: '{}'", rawClass);
                    taskRunners.add((Class<? extends TaskRunner<?>>) rawClass);
                } else if (Asset.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading Asset plugin: '{}'", rawClass);
                    assets.add((Class<? extends Asset>) rawClass);
                } else if (AssetExporter.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading AssetExporter plugin: '{}'", rawClass);
                    assetExporters.add((Class<? extends AssetExporter<?>>) rawClass);
                } else if (AppPluginInterface.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading App plugin: '{}'", rawClass);
                    apps.add((Class<? extends AppPluginInterface>) rawClass);
                } else if (AppBlockInterface.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading AppBlock plugin: '{}'", rawClass);
                    appBlocks.add((Class<? extends AppBlockInterface>) rawClass);
                } else if (LogExporter.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading LogExporter plugin: '{}'", rawClass);
                    logExporter.add((Class<? extends LogExporter<?>>) rawClass);
                } else if (RulePluginInterface.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading Rule plugin: '{}'", rawClass);
                    rules.add((Class<? extends RulePluginInterface>) rawClass);
                } else if (AdditionalPlugin.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading additional plugin: '{}'", rawClass);
                    additionalPlugins.add((Class<? extends AdditionalPlugin>) rawClass);
                } else if (FileRenderer.class.isAssignableFrom(rawClass)) {
                    log.debug("Loading fileRenderer plugin: '{}'", rawClass);
                    fileRenderers.add((Class<? extends FileRenderer>) rawClass);
                } else {
                    matched = false;
                }

                if (matched) {
                    Plugin.getAliases((Class<? extends Plugin>) rawClass)
                        .forEach(alias -> aliases.put(alias, rawClass));
                }
            } catch (ClassNotFoundException | LinkageError e) {
                Object location = getLocation(externalPlugin);
                log.error(
                    "Unable to load plugin class '{}' from '{}'. Cause: [{}] {}",
                    className,
                    location,
                    e.getClass().getSimpleName(),
                    e.getMessage(),
                    e
                );
            }
        }

        var guidesDirectory = classLoader.getResource("doc/guides");
        if (guidesDirectory != null) {
            try {
                var root = Path.of(guidesDirectory.toURI());
                addGuides(root, guides);
            } catch (IOException | URISyntaxException e) {
                // silently fail
            } catch (FileSystemNotFoundException e) {
                addGuidesThroughNewFileSystem(guidesDirectory, guides);
            }
        }

        return RegisteredPlugin.builder()
            .externalPlugin(externalPlugin)
            .manifest(manifest)
            .classLoader(classLoader)
            .tasks(tasks)
            .triggers(triggers)
            .storages(storages)
            .secrets(secrets)
            .logDataStores(logDataStores)
            .assets(assets)
            .assetExporters(assetExporters)
            .apps(apps)
            .appBlocks(appBlocks)
            .taskRunners(taskRunners)
            .guides(guides)
            .logExporters(logExporter)
            .rules(rules)
            .additionalPlugins(additionalPlugins)
            .fileRenderers(fileRenderers)
            .aliases(
                aliases.entrySet().stream().collect(
                    Collectors.toMap(
                        e -> e.getKey().toLowerCase(),
                        Function.identity()
                    )
                )
            )
            .build();
    }

    private static Object getLocation(ExternalPlugin externalPlugin) {
        Object location = externalPlugin != null ? externalPlugin.getLocation() : "core";
        return location;
    }

    private static void addGuidesThroughNewFileSystem(URL guidesDirectory, List<String> guides) {
        try (var fileSystem = FileSystems.newFileSystem(guidesDirectory.toURI(), Collections.emptyMap())) {
            var root = fileSystem.getPath("doc/guides");
            addGuides(root, guides);
        } catch (IOException | URISyntaxException e) {
            // silently fail
        }
    }

    private static void addGuides(Path root, List<String> guides) throws IOException {
        try (var stream = Files.walk(root)) { // remove depth limit to walk recursively
            stream
                .filter(Files::isRegularFile)
                .sorted(Comparator.comparing(path -> path.getName(path.getParent().getNameCount()).toString()))
                .forEach(guide ->
                {
                    var guideName = guide.getName(guide.getParent().getNameCount()).toString();
                    guides.add(guideName.substring(0, guideName.lastIndexOf('.')));
                });
        }
    }

    public static Manifest getManifest(ClassLoader classLoader) {
        try {
            URL url = classLoader.getResource(JarFile.MANIFEST_NAME);
            if (url != null) {
                return new Manifest(url.openStream());
            }
        } catch (IOException ignored) {
        }

        return null;
    }
}
