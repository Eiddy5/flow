package org.flow.core.storages;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Instant;
import java.util.List;

import jakarta.annotation.Nullable;

/**
 * 默认的 No-op 存储实现，用于在宿主未提供自定义 {@link StorageInterface} Bean 时完成容器装配。
 * <p>
 * 只读查询与清理方法返回空结果或 {@code false}，读取具体对象抛出 {@link FileNotFoundException}，
 * 写入与变更方法抛出 {@link UnsupportedOperationException}，避免静默丢失文件数据。
 */
public class NoopStorage implements StorageInterface {
    private static final String WRITE_UNSUPPORTED_MESSAGE =
        "当前使用默认 No-op 存储，不支持文件或大对象写入；如需文件存储，请在宿主容器中提供自定义 StorageInterface Bean";

    /**
     * 按租户和 URI 读取对象流；No-op 实现始终视为对象不存在并抛出异常。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param uri 目标对象 URI；允许为 {@code null}
     * @return 不会正常返回
     * @throws FileNotFoundException 始终抛出，提示对象不存在
     */
    @Override
    public InputStream get(String tenantId, URI uri) throws IOException {
        throw notFound(uri);
    }

    /**
     * 读取实例级对象流；No-op 实现始终视为对象不存在并抛出异常。
     *
     * @param uri 目标对象 URI；允许为 {@code null}
     * @return 不会正常返回
     * @throws FileNotFoundException 始终抛出，提示对象不存在
     */
    @Override
    public InputStream getInstanceResource(URI uri) throws IOException {
        throw notFound(uri);
    }

    /**
     * 按租户和 URI 读取对象及元数据；No-op 实现始终视为对象不存在并抛出异常。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param uri 目标对象 URI；允许为 {@code null}
     * @return 不会正常返回
     * @throws FileNotFoundException 始终抛出，提示对象不存在
     */
    @Override
    public StorageObject getWithMetadata(String tenantId, URI uri) throws IOException {
        throw notFound(uri);
    }

    /**
     * 按前缀列举租户对象 URI；No-op 实现始终返回空列表。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param prefix 查询前缀 URI；允许为 {@code null}
     * @param includeDirectories 是否包含目录项；{@code true} 或 {@code false} 均返回空列表
     * @return 不可变空列表
     */
    @Override
    public List<URI> allByPrefix(String tenantId, URI prefix, boolean includeDirectories) {
        return List.of();
    }

    /**
     * 列举指定 URI 下的租户文件属性；No-op 实现始终返回空列表。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param uri 目录 URI；允许为 {@code null}
     * @return 不可变空列表
     */
    @Override
    public List<FileAttributes> list(String tenantId, URI uri) {
        return List.of();
    }

    /**
     * 列举指定 URI 下的实例级文件属性；No-op 实现始终返回空列表。
     *
     * @param uri 目录 URI；允许为 {@code null}
     * @return 不可变空列表
     */
    @Override
    public List<FileAttributes> listInstanceResource(URI uri) {
        return List.of();
    }

    /**
     * 检查租户对象是否存在；No-op 实现始终返回 {@code false}。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param uri 目标对象 URI；允许为 {@code null}
     * @return 始终返回 {@code false}
     */
    @Override
    public boolean exists(String tenantId, URI uri) {
        return false;
    }

    /**
     * 检查实例级对象是否存在；No-op 实现始终返回 {@code false}。
     *
     * @param uri 目标对象 URI；允许为 {@code null}
     * @return 始终返回 {@code false}
     */
    @Override
    public boolean existsInstanceResource(URI uri) {
        return false;
    }

    /**
     * 查询租户对象属性；No-op 实现始终视为对象不存在并抛出异常。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param uri 目标对象 URI；允许为 {@code null}
     * @return 不会正常返回
     * @throws FileNotFoundException 始终抛出，提示对象不存在
     */
    @Override
    public FileAttributes getAttributes(String tenantId, URI uri) throws IOException {
        throw notFound(uri);
    }

    /**
     * 查询实例级对象属性；No-op 实现始终视为对象不存在并抛出异常。
     *
     * @param uri 目标对象 URI；允许为 {@code null}
     * @return 不会正常返回
     * @throws FileNotFoundException 始终抛出，提示对象不存在
     */
    @Override
    public FileAttributes getInstanceAttributes(URI uri) throws IOException {
        throw notFound(uri);
    }

    /**
     * 写入租户对象；No-op 实现不支持写入并立即拒绝。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param uri 目标对象 URI；允许为 {@code null}
     * @param storageObject 待写入对象；不会被读取或持久化
     * @return 不会正常返回
     * @throws UnsupportedOperationException 始终抛出，提示宿主提供自定义存储 Bean
     */
    @Override
    public URI put(String tenantId, URI uri, StorageObject storageObject) {
        throw new UnsupportedOperationException(WRITE_UNSUPPORTED_MESSAGE);
    }

    /**
     * 写入实例级对象；No-op 实现不支持写入并立即拒绝。
     *
     * @param uri 目标对象 URI；允许为 {@code null}
     * @param storageObject 待写入对象；不会被读取或持久化
     * @return 不会正常返回
     * @throws UnsupportedOperationException 始终抛出，提示宿主提供自定义存储 Bean
     */
    @Override
    public URI putInstanceResource(URI uri, StorageObject storageObject) {
        throw new UnsupportedOperationException(WRITE_UNSUPPORTED_MESSAGE);
    }

    /**
     * 删除单个租户对象；No-op 实现无对象可删，返回 {@code false}。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param uri 目标对象 URI；允许为 {@code null}
     * @return 始终返回 {@code false}
     */
    @Override
    public boolean delete(String tenantId, URI uri) {
        return false;
    }

    /**
     * 删除单个实例级对象；No-op 实现无对象可删，返回 {@code false}。
     *
     * @param uri 目标对象 URI；允许为 {@code null}
     * @return 始终返回 {@code false}
     */
    @Override
    public boolean deleteInstanceResource(URI uri) {
        return false;
    }

    /**
     * 创建租户目录；No-op 实现不支持写入并立即拒绝。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param uri 目标目录 URI；允许为 {@code null}
     * @return 不会正常返回
     * @throws UnsupportedOperationException 始终抛出，提示宿主提供自定义存储 Bean
     */
    @Override
    public URI createDirectory(String tenantId, URI uri) {
        throw new UnsupportedOperationException(WRITE_UNSUPPORTED_MESSAGE);
    }

    /**
     * 创建实例级目录；No-op 实现不支持写入并立即拒绝。
     *
     * @param uri 目标目录 URI；允许为 {@code null}
     * @return 不会正常返回
     * @throws UnsupportedOperationException 始终抛出，提示宿主提供自定义存储 Bean
     */
    @Override
    public URI createInstanceDirectory(URI uri) {
        throw new UnsupportedOperationException(WRITE_UNSUPPORTED_MESSAGE);
    }

    /**
     * 移动租户对象；No-op 实现不支持写入并立即拒绝。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param from 源对象 URI；允许为 {@code null}
     * @param to 目标对象 URI；允许为 {@code null}
     * @return 不会正常返回
     * @throws UnsupportedOperationException 始终抛出，提示宿主提供自定义存储 Bean
     */
    @Override
    public URI move(String tenantId, URI from, URI to) {
        throw new UnsupportedOperationException(WRITE_UNSUPPORTED_MESSAGE);
    }

    /**
     * 按前缀批量删除租户对象；No-op 实现无对象可删，返回空列表。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param storagePrefix 待删除对象前缀 URI；允许为 {@code null}
     * @return 不可变空列表
     */
    @Override
    public List<URI> deleteByPrefix(String tenantId, URI storagePrefix) {
        return List.of();
    }

    /**
     * 按最后修改时间窗口清理租户对象；No-op 实现无对象可清理，返回空列表。
     *
     * @param tenantId 租户标识；允许为 {@code null}
     * @param prefix 扫描前缀 URI；允许为 {@code null}
     * @param startDate 起始时间（含）；允许为 {@code null}
     * @param endDate 结束时间（含）；允许为 {@code null}
     * @param dryRun 是否仅试运行；{@code true} 或 {@code false} 均返回空列表
     * @return 不可变空列表
     */
    @Override
    public List<URI> purgeByLastModified(
        String tenantId,
        URI prefix,
        @Nullable Instant startDate,
        @Nullable Instant endDate,
        boolean dryRun) {
        return List.of();
    }

    /**
     * 构造统一的对象不存在异常。
     *
     * @param uri 目标对象 URI；允许为 {@code null}
     * @return 包含 URI 信息的 {@link FileNotFoundException}
     */
    private static FileNotFoundException notFound(URI uri) {
        return new FileNotFoundException("Storage object not found (No-op storage): " + uri);
    }
}
