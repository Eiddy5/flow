package org.flow.core.runtime.persistence.codec;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.flow.core.serializers.JacksonMapper;
import org.flow.jdbc.JdbcJsonbUtils;
import org.jooq.JSONB;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * 通用 JSON 对象映射编解码器，负责 {@code Map<String, Object>} 与 PostgreSQL {@link JSONB} 之间的转换。
 */
public class JsonMapCodec {
    private static TypeReference<LinkedHashMap<String, Object>> mapType = new TypeReference<>() {
    };

    /**
     * 禁止实例化纯静态编解码工具类。
     */
    private JsonMapCodec() {
    }

    /**
     * 将映射编码为非空 {@link JSONB}；当输入为 {@code null} 或空映射时编码为 {@code {}}。
     *
     * @param values 待编码的键值映射；允许为 {@code null}
     * @return 非空 {@link JSONB} 实例
     * @throws IllegalStateException 当 JSON 序列化失败时抛出
     */
    public static JSONB encodeNonNull(Map<String, Object> values) {
        if (values == null || values.isEmpty()) {
            return JdbcJsonbUtils.valueOf("{}");
        }
        return encodeInternal(values);
    }

    /**
     * 将映射编码为可空 {@link JSONB}；当输入为 {@code null} 时返回 {@code null}。
     *
     * @param values 待编码的键值映射；允许为 {@code null}
     * @return 编码后的 {@link JSONB}，输入为 {@code null} 时返回 {@code null}
     * @throws IllegalStateException 当 JSON 序列化失败时抛出
     */
    public static JSONB encodeNullable(Map<String, Object> values) {
        if (values == null) {
            return null;
        }
        if (values.isEmpty()) {
            return JdbcJsonbUtils.valueOf("{}");
        }
        return encodeInternal(values);
    }

    /**
     * 将 {@link JSONB} 解码为不可变映射；当输入为 {@code null} 或空串时返回空映射。
     *
     * @param jsonb 数据库读取的 JSONB 值；允许为 {@code null}
     * @return 不可变键值映射；输入为空时返回空映射
     * @throws IllegalStateException 当 JSON 反序列化失败时抛出
     */
    public static Map<String, Object> decode(JSONB jsonb) {
        Map<String, Object> decoded = decodeNullable(jsonb);
        return decoded == null ? Collections.emptyMap() : decoded;
    }

    /**
     * 将 {@link JSONB} 解码为可空不可变映射；当输入为 {@code null} 或空串时返回 {@code null}。
     *
     * @param jsonb 数据库读取的 JSONB 值；允许为 {@code null}
     * @return 解码后的不可变映射；输入为 {@code null} 或空串时返回 {@code null}
     * @throws IllegalStateException 当 JSON 反序列化失败时抛出
     */
    public static Map<String, Object> decodeNullable(JSONB jsonb) {
        if (jsonb == null || jsonb.data() == null || jsonb.data().isBlank()) {
            return null;
        }
        try {
            LinkedHashMap<String, Object> parsed = JacksonMapper.ofJson().readValue(jsonb.data(), mapType);
            if (parsed == null || parsed.isEmpty()) {
                return Collections.emptyMap();
            }
            return Collections.unmodifiableMap(parsed);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to decode JSONB map", e);
        }
    }

    /**
     * 将非空映射序列化为已剔除空字节的 {@link JSONB}。
     *
     * @param values 非空映射
     * @return 编码后的 {@link JSONB}
     */
    private static JSONB encodeInternal(Map<String, Object> values) {
        try {
            String json = JacksonMapper.ofJson().writeValueAsString(values);
            return JdbcJsonbUtils.valueOf(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to encode map to JSONB", e);
        }
    }
}
