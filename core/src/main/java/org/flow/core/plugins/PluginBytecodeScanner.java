package org.flow.core.plugins;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Annotation;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.reflect.AccessFlag;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import lombok.extern.slf4j.Slf4j;

/**
 * 基于 JDK {@link ClassFile} 的运行时插件字节码扫描器。
 * <p>
 * 只解析类文件的元数据（访问标志、类级注解与构造器签名），不触发无关类加载或静态初始化，
 * 用于在无需编译期 {@code META-INF/services} 清单的前提下统一发现内置与外部 {@code @Plugin} 类。
 */
@Slf4j
final class PluginBytecodeScanner {
    static final String SCAN_PACKAGES_PROPERTY = "flow.plugins.scan-packages";

    private static final String BUILTIN_PACKAGE_PREFIX = "org/flow/";
    private static final String PLUGIN_ANNOTATION_DESC = "Lorg/flow/plugin/api/annotations/Plugin;";
    private static final String HIDDEN_ANNOTATION_DESC = "Lio/swagger/v3/oas/annotations/Hidden;";
    private static final byte[] PLUGIN_ANNOTATION_DESC_BYTES =
        PLUGIN_ANNOTATION_DESC.getBytes(StandardCharsets.US_ASCII);

    private static final List<String> EXCLUDED_PACKAGE_PREFIXES = List.of(
        "java/", "javax/", "jakarta/", "jdk/", "sun/", "com/sun/",
        "io/netty/", "io/micronaut/", "io/swagger/", "io/micrometer/",
        "io/opentelemetry/", "io/grpc/", "io/pebbletemplates/",
        "com/fasterxml/", "tools/jackson/", "com/google/", "com/github/",
        "com/esotericsoftware/", "com/cronutils/", "com/networknt/",
        "com/jayway/", "com/zaxxer/", "com/devskiller/", "com/ibm/",
        "net/bytebuddy/", "net/thisptr/",
        "org/apache/", "org/eclipse/", "org/jooq/", "org/postgresql/",
        "org/hibernate/", "org/slf4j/", "ch/qos/", "org/ow2/",
        "org/junit/", "org/mockito/", "org/assertj/", "org/hamcrest/",
        "org/awaitility/", "org/bouncycastle/", "org/redisson/",
        "org/checkerframework/", "org/jetbrains/", "org/intellij/",
        "org/codehaus/", "org/antlr/", "org/yaml/", "org/xml/",
        "org/w3c/", "org/ietf/", "org/omg/", "org/jvnet/", "org/jboss/",
        "org/reactivestreams/", "reactor/", "kotlin/", "kotlinx/",
        "scala/", "groovy/", "dev/failsafe/", "de/focus_shift/", "nl/basjes/"
    );

    private PluginBytecodeScanner() {
    }

    /**
     * 解析以逗号或分号分隔的扫描包配置为内部路径前缀列表。
     */
    static List<String> parseScanPackagePrefixes(String configuredPackages) {
        if (configuredPackages == null || configuredPackages.isBlank()) {
            return List.of();
        }
        Set<String> prefixes = new LinkedHashSet<>();
        for (String raw : configuredPackages.split("[,;\\s]+")) {
            String normalized = normalizePackagePrefix(raw);
            if (!normalized.isEmpty()) {
                prefixes.add(normalized);
            }
        }
        return List.copyOf(prefixes);
    }

    /**
     * 将包名列表规范化为内部路径前缀列表（如 {@code org.cses -> org/cses/}）。
     */
    static List<String> normalizePackagePrefixes(List<String> packages) {
        if (packages == null || packages.isEmpty()) {
            return List.of();
        }
        Set<String> prefixes = new LinkedHashSet<>();
        for (String pkg : packages) {
            String normalized = normalizePackagePrefix(pkg);
            if (!normalized.isEmpty()) {
                prefixes.add(normalized);
            }
        }
        return List.copyOf(prefixes);
    }

    /**
     * 扫描主 ClassLoader 上的 classpath 目录与 JAR，返回所有满足条件的插件候选二进制类名。
     */
    static Set<String> scanClasspath(ClassLoader classLoader, List<String> configuredPackagePrefixes) {
        List<String> includePrefixes = resolveEffectiveIncludePrefixes(configuredPackagePrefixes);
        Set<Path> locations = collectClasspathLocations(classLoader);
        Set<String> candidates = new TreeSet<>();
        for (Path location : locations) {
            scanLocation(location, includePrefixes, true, candidates);
        }
        return candidates;
    }

    /**
     * 扫描外部插件目录对应的 URL 列表（JAR 或目录），不做包前缀排除。
     */
    static Set<String> scanUrls(URL[] urls) {
        Set<String> candidates = new TreeSet<>();
        if (urls == null || urls.length == 0) {
            return candidates;
        }
        Set<Path> locations = new LinkedHashSet<>();
        for (URL url : urls) {
            toLocalPath(url).ifPresent(locations::add);
        }
        for (Path location : locations) {
            scanLocation(location, List.of(), false, candidates);
        }
        return candidates;
    }

    private static List<String> resolveEffectiveIncludePrefixes(List<String> configuredPackagePrefixes) {
        List<String> effective = configuredPackagePrefixes;
        if (effective == null || effective.isEmpty()) {
            effective = parseScanPackagePrefixes(System.getProperty(SCAN_PACKAGES_PROPERTY));
        }
        if (effective.isEmpty()) {
            return List.of();
        }
        // 显式指定扫描包时始终保留 org.flow 内置插件，防止误过滤导致引擎核心任务缺失。
        Set<String> merged = new LinkedHashSet<>();
        merged.add(BUILTIN_PACKAGE_PREFIX);
        merged.addAll(effective);
        return List.copyOf(merged);
    }

    private static Set<Path> collectClasspathLocations(ClassLoader classLoader) {
        Set<Path> locations = new LinkedHashSet<>();
        Path javaHome = resolveJavaHome();

        for (ClassLoader current = classLoader; current != null; current = current.getParent()) {
            if (current instanceof URLClassLoader urlClassLoader) {
                for (URL url : urlClassLoader.getURLs()) {
                    toLocalPath(url).ifPresent(path -> addIfScannable(path, javaHome, locations));
                }
            }
        }

        String classPath = System.getProperty("java.class.path", "");
        if (!classPath.isBlank()) {
            for (String entry : classPath.split(File.pathSeparator)) {
                if (!entry.isBlank()) {
                    try {
                        addIfScannable(Path.of(entry), javaHome, locations);
                    } catch (Exception e) {
                        log.debug("Ignoring unparseable classpath entry '{}': {}", entry, e.getMessage());
                    }
                }
            }
        }

        if (classLoader != null) {
            try {
                Enumeration<URL> roots = classLoader.getResources("");
                while (roots.hasMoreElements()) {
                    toLocalPath(roots.nextElement()).ifPresent(path -> addIfScannable(path, javaHome, locations));
                }
            } catch (IOException e) {
                log.debug("Failed to enumerate classpath resource roots: {}", e.getMessage());
            }
        }

        return locations;
    }

    private static Path resolveJavaHome() {
        String javaHomeProp = System.getProperty("java.home");
        if (javaHomeProp == null || javaHomeProp.isBlank()) {
            return null;
        }
        return Path.of(javaHomeProp).toAbsolutePath().normalize();
    }

    private static void addIfScannable(Path rawPath, Path javaHome, Set<Path> target) {
        Path normalized = rawPath.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) {
            return;
        }
        if (javaHome != null && normalized.startsWith(javaHome)) {
            return;
        }
        target.add(normalized);
    }

    private static Optional<Path> toLocalPath(URL url) {
        if (url == null || !"file".equalsIgnoreCase(url.getProtocol())) {
            return Optional.empty();
        }
        try {
            return Optional.of(Path.of(url.toURI()).toAbsolutePath().normalize());
        } catch (URISyntaxException | IllegalArgumentException e) {
            log.debug("Ignoring non-path URL '{}': {}", url, e.getMessage());
            return Optional.empty();
        }
    }

    private static void scanLocation(Path location,
        List<String> includePrefixes,
        boolean applyDefaultExclusions,
        Set<String> candidates) {
        if (Files.isDirectory(location)) {
            scanDirectory(location, includePrefixes, applyDefaultExclusions, candidates);
        } else if (Files.isRegularFile(location) && isJarOrZip(location)) {
            scanJar(location, includePrefixes, applyDefaultExclusions, candidates);
        }
    }

    private static boolean isJarOrZip(Path file) {
        String name = file.getFileName().toString().toLowerCase();
        return name.endsWith(".jar") || name.endsWith(".zip");
    }

    private static void scanDirectory(Path rootDir,
        List<String> includePrefixes,
        boolean applyDefaultExclusions,
        Set<String> candidates) {
        try (Stream<Path> stream = Files.walk(rootDir)) {
            stream
                .filter(Files::isRegularFile)
                .forEach(file -> {
                    String relativePath = rootDir.relativize(file).toString().replace('\\', '/');
                    if (!shouldInspectClassEntry(relativePath, includePrefixes, applyDefaultExclusions)) {
                        return;
                    }
                    try {
                        byte[] bytes = Files.readAllBytes(file);
                        String candidate = inspectPluginCandidate(bytes);
                        if (candidate != null) {
                            candidates.add(candidate);
                        }
                    } catch (IOException e) {
                        log.debug("Failed to read class file '{}': {}", file, e.getMessage());
                    }
                });
        } catch (IOException e) {
            log.debug("Failed to walk classpath directory '{}': {}", rootDir, e.getMessage());
        }
    }

    private static void scanJar(Path jarPath,
        List<String> includePrefixes,
        boolean applyDefaultExclusions,
        Set<String> candidates) {
        try (JarFile jarFile = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String entryName = entry.getName();
                if (!shouldInspectClassEntry(entryName, includePrefixes, applyDefaultExclusions)) {
                    continue;
                }
                try (InputStream in = jarFile.getInputStream(entry)) {
                    byte[] bytes = in.readAllBytes();
                    String candidate = inspectPluginCandidate(bytes);
                    if (candidate != null) {
                        candidates.add(candidate);
                    }
                } catch (IOException e) {
                    log.debug("Failed to read class entry '{}' from '{}': {}", entryName, jarPath, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.debug("Failed to open jar '{}': {}", jarPath, e.getMessage());
        }
    }

    static boolean shouldInspectClassEntry(String entryName,
        List<String> includePrefixes,
        boolean applyDefaultExclusions) {
        if (entryName == null || !entryName.endsWith(".class")) {
            return false;
        }
        if (entryName.startsWith("META-INF/")
            || entryName.equals("module-info.class")
            || entryName.endsWith("/module-info.class")
            || entryName.equals("package-info.class")
            || entryName.endsWith("/package-info.class")) {
            return false;
        }
        if (includePrefixes != null && !includePrefixes.isEmpty()) {
            for (String prefix : includePrefixes) {
                if (entryName.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
        if (applyDefaultExclusions) {
            for (String excluded : EXCLUDED_PACKAGE_PREFIXES) {
                if (entryName.startsWith(excluded)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 校验类字节码是否为合法的 {@code @Plugin} 候选类（不触发类加载）。
     *
     * @return 符合条件时返回二进制类名，否则返回 {@code null}
     */
    static String inspectPluginCandidate(byte[] classBytes) {
        if (classBytes == null
            || classBytes.length < PLUGIN_ANNOTATION_DESC_BYTES.length
            || !containsAscii(classBytes, PLUGIN_ANNOTATION_DESC_BYTES)) {
            return null;
        }

        ClassModel model;
        try {
            model = ClassFile.of().parse(classBytes);
        } catch (IllegalArgumentException | UnsupportedOperationException e) {
            log.debug("Skipping unparseable class bytes during plugin scan: {}", e.getMessage());
            return null;
        }

        var flags = model.flags();
        if (!flags.has(AccessFlag.PUBLIC)
            || flags.has(AccessFlag.ABSTRACT)
            || flags.has(AccessFlag.INTERFACE)
            || flags.has(AccessFlag.ENUM)
            || flags.has(AccessFlag.ANNOTATION)
            || flags.has(AccessFlag.MODULE)) {
            return null;
        }

        Optional<RuntimeVisibleAnnotationsAttribute> annotationsAttr =
            model.findAttribute(Attributes.runtimeVisibleAnnotations());
        if (annotationsAttr.isEmpty()) {
            return null;
        }

        boolean hasPluginAnnotation = false;
        for (Annotation annotation : annotationsAttr.get().annotations()) {
            String desc = annotation.className().stringValue();
            if (HIDDEN_ANNOTATION_DESC.equals(desc)) {
                return null;
            }
            if (PLUGIN_ANNOTATION_DESC.equals(desc)) {
                hasPluginAnnotation = true;
            }
        }
        if (!hasPluginAnnotation) {
            return null;
        }

        if (!hasPublicNoArgConstructor(model)) {
            return null;
        }

        return model.thisClass().asInternalName().replace('/', '.');
    }

    private static boolean hasPublicNoArgConstructor(ClassModel model) {
        for (MethodModel method : model.methods()) {
            if ("<init>".equals(method.methodName().stringValue())
                && "()V".equals(method.methodType().stringValue())
                && method.flags().has(AccessFlag.PUBLIC)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAscii(byte[] haystack, byte[] needle) {
        int maxStart = haystack.length - needle.length;
        byte first = needle[0];
        for (int i = 0; i <= maxStart; i++) {
            if (haystack[i] != first) {
                continue;
            }
            int j = 1;
            while (j < needle.length && haystack[i + j] == needle[j]) {
                j++;
            }
            if (j == needle.length) {
                return true;
            }
        }
        return false;
    }

    private static String normalizePackagePrefix(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim().replace('\\', '/').replace('.', '/');
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? "" : trimmed + "/";
    }
}
