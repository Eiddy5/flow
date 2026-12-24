package org.flow.core.runtime.model;

import java.util.List;
import java.util.Objects;

/**
 * 启动前检查阻断异常，用于表示流程启动前 {@code Check} 规则命中 {@code BLOCK_EXECUTION} 或 {@code FAIL_EXECUTION}。
 */
public class FlowCheckBlockedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private String flowId;
    private String behavior;
    private List<String> checkMessages;

    /**
     * 构造启动前检查阻断异常。
     *
     * @param flowId 被阻断的流程标识；不能为 {@code null} 或空白
     * @param behavior 命中的前检裁决策略名称（如 {@code BLOCK_EXECUTION} 或 {@code FAIL_EXECUTION}）；不能为 {@code null} 或空白
     * @param checkMessages 失败检查项的消息列表；允许为 {@code null}，将被防御性复制为不可变列表
     * @param message 异常主消息；不能为 {@code null} 或空白
     * @throws IllegalArgumentException 当 {@code flowId}、{@code behavior} 或 {@code message} 为空或空白时抛出
     */
    public FlowCheckBlockedException(String flowId, String behavior, List<String> checkMessages, String message) {
        super(requireText(message, "message"));
        this.flowId = requireText(flowId, "flowId");
        this.behavior = requireText(behavior, "behavior");
        this.checkMessages = checkMessages == null ? List.of() : List.copyOf(checkMessages);
    }

    /**
     * 基于多条检查失败原因创建前检阻断异常。
     *
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param behavior 命中的裁决策略名称；不能为 {@code null} 或空白
     * @param checkMessages 失败检查项消息列表；允许为 {@code null} 或空
     * @return 新的 {@link FlowCheckBlockedException} 实例
     */
    public static FlowCheckBlockedException blocked(String flowId, String behavior, List<String> checkMessages) {
        List<String> copied = checkMessages == null ? List.of() : List.copyOf(checkMessages);
        String detail = copied.isEmpty() ? behavior : String.join("; ", copied);
        return new FlowCheckBlockedException(
            flowId,
            behavior,
            copied,
            "Flow '" + flowId + "' pre-start check blocked (" + behavior + "): " + detail
        );
    }

    /**
     * 基于单条失败原因创建前检阻断异常。
     *
     * @param flowId 流程标识；不能为 {@code null} 或空白
     * @param behavior 命中的裁决策略名称；不能为 {@code null} 或空白
     * @param checkMessage 单条检查失败消息；不能为 {@code null}
     * @return 新的 {@link FlowCheckBlockedException} 实例
     */
    public static FlowCheckBlockedException of(String flowId, String behavior, String checkMessage) {
        Objects.requireNonNull(checkMessage, "checkMessage must not be null");
        return blocked(flowId, behavior, List.of(checkMessage));
    }

    /**
     * 返回被阻断的流程标识。
     *
     * @return 流程标识
     */
    public String flowId() {
        return flowId;
    }

    /**
     * 返回命中的前检裁决策略名称。
     *
     * @return 裁决策略名称
     */
    public String behavior() {
        return behavior;
    }

    /**
     * 返回全部失败检查项的不可变消息列表。
     *
     * @return 不可变消息列表；无明细时返回空列表
     */
    public List<String> checkMessages() {
        return checkMessages;
    }

    /**
     * 校验文本参数非空且非空白。
     *
     * @param value 待校验文本
     * @param fieldName 参数名称
     * @return 原始文本值
     * @throws IllegalArgumentException 当参数为 {@code null} 或空白时抛出
     */
    private static String requireText(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value;
    }
}
