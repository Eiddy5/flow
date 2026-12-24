package org.flow.core.runtime.persistence.codec;

import java.io.IOException;
import java.util.List;

import org.flow.core.serializers.JacksonMapper;
import org.flow.jdbc.JdbcJsonbUtils;
import org.jooq.JSONB;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * {@code executions.recent_event_ids} 列编解码器，负责已完结事件滑动去重窗与 {@link JSONB} 转换。
 */
public class RecentEventIdsCodec {
    private static TypeReference<List<String>> stringListType = new TypeReference<>() {
    };

    /**
     * 禁止实例化纯静态编解码工具类。
     */
    private RecentEventIdsCodec() {
    }

    /**
     * 将已完结事件标识列表编码为非空 {@link JSONB} 数组；输入为空时编码为 {@code []}。
     *
     * @param recentEventIds 已完结事件标识列表；允许为 {@code null}
     * @return 非空 {@link JSONB} 数组
     * @throws IllegalStateException 当序列化失败时抛出
     */
    public static JSONB encode(List<String> recentEventIds) {
        if (recentEventIds == null || recentEventIds.isEmpty()) {
            return JdbcJsonbUtils.valueOf("[]");
        }
        try {
            String json = JacksonMapper.ofJson().writeValueAsString(recentEventIds);
            return JdbcJsonbUtils.valueOf(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to encode recentEventIds to JSONB", e);
        }
    }

    /**
     * 将 {@link JSONB} 解码为不可变事件标识列表。
     *
     * @param jsonb 数据库读取的 {@code recent_event_ids} 列值；允许为 {@code null}
     * @return 不可变字符串列表；输入为空时返回空列表
     * @throws IllegalStateException 当反序列化失败时抛出
     */
    public static List<String> decode(JSONB jsonb) {
        if (jsonb == null || jsonb.data() == null || jsonb.data().isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = JacksonMapper.ofJson().readValue(jsonb.data(), stringListType);
            return parsed == null || parsed.isEmpty() ? List.of() : List.copyOf(parsed);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to decode recentEventIds from JSONB", e);
        }
    }
}
