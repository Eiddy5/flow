package org.flow.core.runtime.persistence.codec;

import java.io.IOException;
import java.util.Objects;

import org.flow.core.models.executions.Execution;
import org.flow.core.runtime.model.LoopRunMeta;
import org.flow.core.serializers.JacksonMapper;
import org.flow.jdbc.JdbcJsonbUtils;
import org.jooq.JSONB;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * {@code executions.value} 列编解码器，负责将领域 {@link Execution} 与多层循环祖先栈 {@link LoopRunMeta}
 * 共同编码为 {@link JSONB} 并无损还原。
 */
public class ExecutionPayloadCodec {
    /**
     * 禁止实例化纯静态编解码工具类。
     */
    private ExecutionPayloadCodec() {
    }

    /**
     * 将领域执行对象与可选循环祖先栈元数据共同编码为 {@link JSONB}。
     *
     * @param execution 领域执行对象；不能为 {@code null}
     * @param loopRun 循环子执行祖先栈元数据；非循环执行时允许为 {@code null}
     * @return 编码后的 {@link JSONB}
     * @throws NullPointerException 当 {@code execution} 为 {@code null} 时抛出
     * @throws IllegalStateException 当序列化失败时抛出
     */
    public static JSONB encode(Execution execution, LoopRunMeta loopRun) {
        Objects.requireNonNull(execution, "execution must not be null");
        try {
            String json = JacksonMapper.ofJson().writeValueAsString(DecodedPayload.from(execution, loopRun));
            return JdbcJsonbUtils.valueOf(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to encode Execution payload to JSONB", e);
        }
    }

    /**
     * 将 {@code executions.value} JSONB 解码为 {@link DecodedPayload}；同时兼容纯 {@link Execution} JSON 形态。
     *
     * @param value 数据库读取的 {@code executions.value} JSONB；不能为 {@code null}
     * @return 包含领域 {@link Execution} 与可选 {@link LoopRunMeta} 的解码结果
     * @throws IllegalStateException 当 JSONB 为空或反序列化失败时抛出
     */
    public static DecodedPayload decode(JSONB value) {
        if (value == null || value.data() == null || value.data().isBlank()) {
            throw new IllegalStateException("executions.value JSONB must not be empty");
        }
        try {
            ObjectMapper mapper = JacksonMapper.ofJson();
            JsonNode root = mapper.readTree(value.data());
            if (root != null && root.isObject() && root.has("execution")) {
                DecodedPayload payload = mapper.treeToValue(root, DecodedPayload.class);
                if (payload == null || payload.execution() == null) {
                    throw new IllegalStateException("Decoded Execution payload is missing execution field");
                }
                return payload;
            }
            Execution execution = mapper.treeToValue(root, Execution.class);
            return DecodedPayload.from(execution, null);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to decode Execution payload from JSONB", e);
        }
    }

    /**
     * {@code executions.value} JSONB 内部承载包装，用于无损持久化 {@link Execution} 与 {@link LoopRunMeta}。
     *
     * @param execution 领域执行对象；不能为 {@code null}
     * @param loopRun 循环祖先栈元数据；允许为 {@code null}
     */
    public record DecodedPayload(Execution execution, LoopRunMeta loopRun) {
        /**
         * 紧凑构造方法，校验领域执行对象非空。
         *
         * @param execution 领域执行对象；不能为 {@code null}
         * @param loopRun 循环祖先栈元数据；允许为 {@code null}
         * @throws NullPointerException 当 {@code execution} 为 {@code null} 时抛出
         */
        public DecodedPayload {
            Objects.requireNonNull(execution, "execution must not be null");
        }

        /**
         * 创建持久化载荷包装对象。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
         *
         * @param execution 领域执行对象；不能为 {@code null}
         * @param loopRun 循环祖先栈元数据；允许为 {@code null}
         * @return 不可变的 {@link DecodedPayload} 实例
         */
        public static DecodedPayload from(Execution execution, LoopRunMeta loopRun) {
            return new DecodedPayload(execution, loopRun);
        }
    }
}
