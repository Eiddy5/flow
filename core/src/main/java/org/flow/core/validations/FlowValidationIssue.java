package org.flow.core.validations;

/**
 * 流程业务域校验违例记录，由宿主 {@link FlowNodeValidator} SPI 实现返回并由
 * {@link FlowValidationService} 统一汇总为标准约束违例。
 *
 * @param path 触发违例的属性或节点路径，例如 {@code tasks[0].targetId}；允许为空字符串，不能为 {@code null}
 * @param message 面向调用方的违例说明文本；不能为空白
 * @param invalidValue 触发违例的实际值；允许为 {@code null}
 */
public record FlowValidationIssue(
    String path,
    String message,
    Object invalidValue
) {
    /**
     * 紧凑构造方法，校验必填参数并规范化空路径。
     *
     * @param path 触发违例的属性路径，为 {@code null} 时转换为空字符串
     * @param message 违例说明文本，不能为空白
     * @param invalidValue 触发违例的实际值，可为 {@code null}
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白字符串时抛出
     */
    public FlowValidationIssue {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message must not be blank");
        }
        path = path == null ? "" : path;
    }

    /**
     * 创建包含路径、违例消息与非法值的校验违例记录。
     *
     * @param path 触发违例的属性或节点路径，为 {@code null} 时视为空字符串
     * @param message 违例说明文本，不能为空白
     * @param invalidValue 触发违例的实际值，允许为 {@code null}
     * @return 新的 {@link FlowValidationIssue} 实例
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白字符串时抛出
     */
    public static FlowValidationIssue from(String path, String message, Object invalidValue) {
        return new FlowValidationIssue(path, message, invalidValue);
    }

    /**
     * 创建不含非法值快照的校验违例记录。
     *
     * @param path 触发违例的属性或节点路径，为 {@code null} 时视为空字符串
     * @param message 违例说明文本，不能为空白
     * @return 新的 {@link FlowValidationIssue} 实例
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白字符串时抛出
     */
    public static FlowValidationIssue from(String path, String message) {
        return from(path, message, null);
    }
}
