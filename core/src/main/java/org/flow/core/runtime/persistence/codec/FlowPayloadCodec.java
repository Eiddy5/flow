package org.flow.core.runtime.persistence.codec;

import java.io.IOException;
import java.time.Instant;
import java.util.Objects;

import org.flow.core.models.flows.Flow;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.serializers.JacksonMapper;
import org.flow.jdbc.JdbcJsonbUtils;
import org.jooq.JSONB;

import com.fasterxml.jackson.core.JsonProcessingException;

/**
 * {@code flows.value} 列编解码器，负责 {@link FlowWithSource} 与 PostgreSQL {@link JSONB} 之间的序列化和反序列化。
 */
public class FlowPayloadCodec {
    /**
     * 禁止实例化纯静态编解码工具类。
     */
    private FlowPayloadCodec() {
    }

    /**
     * 将流程定义领域对象编码为 {@link JSONB}（不含 {@code source}，原始文本单独存于 {@code source_code} 列）。
     *
     * @param flow 待编码的流程定义；不能为 {@code null}
     * @return 编码后的 {@link JSONB}
     * @throws NullPointerException 当 {@code flow} 为 {@code null} 时抛出
     * @throws IllegalStateException 当序列化失败时抛出
     */
    public static JSONB encode(FlowWithSource flow) {
        Objects.requireNonNull(flow, "flow must not be null");
        try {
            String json = JacksonMapper.ofJson().writeValueAsString(flow.toFlow());
            return JdbcJsonbUtils.valueOf(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to encode FlowWithSource to JSONB", e);
        }
    }

    /**
     * 结合物理列元数据将 {@code flows.value} JSONB 解码还原为完整的 {@link FlowWithSource}。
     *
     * @param value 数据库读取的流程结构 JSONB；不能为 {@code null}
     * @param sourceCode 流程原始定义文本；允许为 {@code null}
     * @param tenantId 物理列上的企业标识；不能为 {@code null}
     * @param id 物理列上的流程标识；不能为 {@code null}
     * @param revision 物理列上的版本号
     * @param draft 物理列上的草稿标记
     * @param disabled 物理列上的禁用标记
     * @param deleted 物理列上的软删除标记
     * @param updatedAt 物理列上的更新 UTC 毫秒时间戳；允许为 {@code null}
     * @return 还原后的 {@link FlowWithSource} 实例
     * @throws IllegalStateException 当 JSONB 为空或反序列化失败时抛出
     */
    public static FlowWithSource decode(
        JSONB value,
        String sourceCode,
        String tenantId,
        String id,
        int revision,
        boolean draft,
        boolean disabled,
        boolean deleted,
        Long updatedAt
    ) {
        if (value == null || value.data() == null || value.data().isBlank()) {
            throw new IllegalStateException("flows.value JSONB must not be empty");
        }
        try {
            Flow parsed = JacksonMapper.ofJson().readValue(value.data(), Flow.class);
            FlowWithSource withSource = FlowWithSource.of(parsed, sourceCode);
            return withSource.toBuilder()
                .tenantId(tenantId)
                .id(id)
                .revision(revision)
                .draft(draft)
                .disabled(disabled)
                .deleted(deleted)
                .updated(updatedAt == null ? null : Instant.ofEpochMilli(updatedAt))
                .build();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to decode FlowWithSource from JSONB", e);
        }
    }
}
