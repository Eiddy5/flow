package org.flow.core.contexts;

import java.nio.file.Files;
import java.nio.file.Path;

import org.flow.core.plugins.DefaultPluginRegistry;
import org.flow.core.plugins.PluginRegistry;
import org.flow.core.plugins.PluginScanner;
import org.flow.core.storages.NoopStorage;
import org.flow.core.storages.StorageInterface;

import io.micronaut.context.annotation.Bean;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Value;
import jakarta.inject.Singleton;

@Factory
public class FlowBeansFactory {

    /**
     * 创建原生插件注册表并加载配置的外部目录，返回前完成插件发现。
     *
     * @param pluginsPath 插件目录；空字符串只加载 classpath 插件，非空目录必须存在
     * @param scanPackages 可选的 classpath 插件扫描包前缀（逗号分隔）；为空时自动扫描非三方库包
     * @return 已加载配置目录的原生插件注册表
     * @throws IllegalArgumentException 插件目录不存在或不是目录时抛出
     */
    @Requires(missingBeans = PluginRegistry.class)
    @Singleton
    public PluginRegistry pluginRegistry(
        @Value("${flow.plugins.path:}") String pluginsPath,
        @Value("${flow.plugins.scan-packages:}") String scanPackages) {
        PluginRegistry registry = DefaultPluginRegistry.getOrCreate(PluginScanner.parseScanPackages(scanPackages));
        if (!pluginsPath.isBlank()) {
            Path path = Path.of(pluginsPath).toAbsolutePath().normalize();
            if (!Files.isDirectory(path)) {
                throw new IllegalArgumentException("插件目录不存在：" + path);
            }
            registry.registerIfAbsent(path);
        }
        return registry;
    }

    /**
     * 当宿主未提供自定义 {@link StorageInterface} Bean 时，提供默认的 {@link NoopStorage} 兜底实现。
     *
     * @return 默认的 No-op 存储实例
     */
    @Requires(missingBeans = StorageInterface.class)
    @Singleton
    @Bean(preDestroy = "close")
    public StorageInterface storageInterface() {
        return new NoopStorage();
    }
}
