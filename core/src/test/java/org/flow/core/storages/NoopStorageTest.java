package org.flow.core.storages;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.net.URI;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 验证默认 {@link NoopStorage} 的读写/清理契约及宿主自定义 {@link StorageInterface} Bean 的覆盖行为。
 */
class NoopStorageTest {

    /**
     * 验证只读存在性检查与批量清理方法返回安全空值，读取具体对象抛出 {@link FileNotFoundException}，
     * 写入与目录变更方法抛出 {@link UnsupportedOperationException}。
     */
    @Test
    void handlesReadCleanAndWriteContracts() {
        NoopStorage storage = new NoopStorage();
        URI uri = URI.create("/demo/file.txt");

        assertThat(storage.exists("company-1", uri)).isFalse();
        assertThat(storage.existsInstanceResource(uri)).isFalse();
        assertThat(storage.allByPrefix("company-1", uri, true)).isEmpty();
        assertThat(storage.list("company-1", uri)).isEmpty();
        assertThat(storage.listInstanceResource(uri)).isEmpty();
        assertThat(storage.delete("company-1", uri)).isFalse();
        assertThat(storage.deleteInstanceResource(uri)).isFalse();
        assertThat(storage.deleteByPrefix("company-1", uri)).isEmpty();
        assertThat(storage.purgeByLastModified("company-1", uri, Instant.EPOCH, Instant.now(), false)).isEmpty();

        assertThatThrownBy(() -> storage.get("company-1", uri)).isInstanceOf(FileNotFoundException.class);
        assertThatThrownBy(() -> storage.getInstanceResource(uri)).isInstanceOf(FileNotFoundException.class);
        assertThatThrownBy(() -> storage.getWithMetadata("company-1", uri)).isInstanceOf(FileNotFoundException.class);
        assertThatThrownBy(() -> storage.getAttributes("company-1", uri)).isInstanceOf(FileNotFoundException.class);
        assertThatThrownBy(() -> storage.getInstanceAttributes(uri)).isInstanceOf(FileNotFoundException.class);

        StorageObject object = new StorageObject(null, new ByteArrayInputStream(new byte[0]));
        assertThatThrownBy(() -> storage.put("company-1", uri, object)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> storage.putInstanceResource(uri, object)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> storage.createDirectory("company-1", uri)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> storage.createInstanceDirectory(uri)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> storage.move("company-1", uri, URI.create("/demo/other.txt")))
            .isInstanceOf(UnsupportedOperationException.class);
    }

    /**
     * 验证宿主未提供自定义 Bean 时容器默认装配 {@link NoopStorage}；提供自定义 Bean 时自动让位。
     */
    @Test
    void defaultsToNoopAndYieldsToHostBean() {
        try (ApplicationContext defaultContext = ApplicationContext.builder()
            .deduceEnvironment(false)
            .properties(java.util.Map.of("pulsar.consumer.enabled", false))
            .start()) {
            assertThat(defaultContext.getBean(StorageInterface.class)).isInstanceOf(NoopStorage.class);
        }

        try (ApplicationContext hostContext = ApplicationContext.builder()
            .deduceEnvironment(false)
            .properties(java.util.Map.of(
                "pulsar.consumer.enabled", false,
                "test.host-storage.enabled", true
            ))
            .start()) {
            assertThat(hostContext.getBean(StorageInterface.class)).isInstanceOf(HostCustomStorage.class);
        }
    }

    /**
     * 测试专用宿主存储替身，仅在 {@code test.host-storage.enabled=true} 时激活以验证自动让位机制。
     */
    @Singleton
    @Requires(property = "test.host-storage.enabled", value = "true")
    static class HostCustomStorage extends NoopStorage {
        /**
         * 返回空列表，用于区分宿主替换实现。
         *
         * @param tenantId 租户标识；允许为 {@code null}
         * @param uri 目录 URI；允许为 {@code null}
         * @return 不可变空列表
         */
        @Override
        public List<FileAttributes> list(String tenantId, URI uri) {
            return List.of();
        }
    }
}
