package org.flow.core.runtime.persistence.codec;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.flow.core.runtime.events.OutboundAction;
import org.flow.core.serializers.JacksonMapper;
import org.flow.jdbc.JdbcJsonbUtils;
import org.jooq.JSONB;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * {@code executions.pending_actions} 列编解码器，负责按 {@code eventId} 分键的待发动作映射与 {@link JSONB} 转换。
 */
public class PendingActionsCodec {
    private static TypeReference<LinkedHashMap<String, List<OutboundAction>>> pendingActionsType = new TypeReference<>() {
    };

    /**
     * 禁止实例化纯静态编解码工具类。
     */
    private PendingActionsCodec() {
    }

    /**
     * 将待发动作映射编码为非空 {@link JSONB}；为空时编码为 {@code {}}，以配合部分索引 {@code pending_actions <> '{}'::jsonb}。
     *
     * @param pendingActions 按 {@code eventId} 分键的待发动作映射；允许为 {@code null}
     * @return 非空 {@link JSONB} 实例
     * @throws IllegalStateException 当序列化失败时抛出
     */
    public static JSONB encode(Map<String, List<OutboundAction>> pendingActions) {
        if (pendingActions == null || pendingActions.isEmpty()) {
            return JdbcJsonbUtils.valueOf("{}");
        }
        try {
            String json = JacksonMapper.ofJson().writeValueAsString(pendingActions);
            return JdbcJsonbUtils.valueOf(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to encode pendingActions to JSONB", e);
        }
    }

    /**
     * 将 {@link JSONB} 解码为深不可变的待发动作映射。
     *
     * @param jsonb 数据库读取的 {@code pending_actions} 列值；允许为 {@code null}
     * @return 深不可变的待发动作映射；输入为空时返回空映射
     * @throws IllegalStateException 当反序列化失败时抛出
     */
    public static Map<String, List<OutboundAction>> decode(JSONB jsonb) {
        if (jsonb == null || jsonb.data() == null || jsonb.data().isBlank()) {
            return Collections.emptyMap();
        }
        try {
            LinkedHashMap<String, List<OutboundAction>> raw = JacksonMapper.ofJson().readValue(jsonb.data(), pendingActionsType);
            if (raw == null || raw.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<String, List<OutboundAction>> result = new LinkedHashMap<>(raw.size());
            for (Map.Entry<String, List<OutboundAction>> entry : raw.entrySet()) {
                List<OutboundAction> actions = entry.getValue();
                result.put(entry.getKey(), actions == null ? List.of() : List.copyOf(actions));
            }
            return Collections.unmodifiableMap(result);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to decode pendingActions from JSONB", e);
        }
    }
}
