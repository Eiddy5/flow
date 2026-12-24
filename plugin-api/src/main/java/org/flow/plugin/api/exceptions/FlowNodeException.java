package org.flow.plugin.api.exceptions;

/**
 * 流程节点执行异常，用于在插件与宿主节点执行失败时显式区分业务永久错与瞬时可重试错。
 */
public class FlowNodeException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private boolean retryable;
    private String errorCode;

    /**
     * 构造节点执行异常。调用时传入是否可重试标记、可选错误码、失败描述和底层原因；
     * 若错误码为空白字符串，将归一化为 {@code null}。
     *
     * @param retryable 是否为瞬时可重试错误；{@code true} 表示允许按策略重试，{@code false} 表示业务永久错误不应重试
     * @param errorCode 可选业务或技术错误码；允许为 {@code null} 或空白，空白值会被归一化为 {@code null}
     * @param message 失败描述信息；不能为 {@code null} 或空白
     * @param cause 触发本次失败的底层异常；允许为 {@code null}
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白时抛出
     */
    public FlowNodeException(boolean retryable, String errorCode, String message, Throwable cause) {
        super(requireMessage(message), cause);
        this.retryable = retryable;
        this.errorCode = normalizeErrorCode(errorCode);
    }

    /**
     * 创建不携带错误码与原因异常的业务永久错误。
     *
     * @param message 失败描述信息；不能为 {@code null} 或空白
     * @return {@code retryable} 为 {@code false} 的 {@link FlowNodeException} 实例
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白时抛出
     */
    public static FlowNodeException permanent(String message) {
        return new FlowNodeException(false, null, message, null);
    }

    /**
     * 创建携带原因异常的业务永久错误。
     *
     * @param message 失败描述信息；不能为 {@code null} 或空白
     * @param cause 底层原因异常；允许为 {@code null}
     * @return {@code retryable} 为 {@code false} 的 {@link FlowNodeException} 实例
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白时抛出
     */
    public static FlowNodeException permanent(String message, Throwable cause) {
        return new FlowNodeException(false, null, message, cause);
    }

    /**
     * 创建携带错误码的业务永久错误。
     *
     * @param errorCode 错误码；允许为 {@code null} 或空白，空白值会被归一化为 {@code null}
     * @param message 失败描述信息；不能为 {@code null} 或空白
     * @return {@code retryable} 为 {@code false} 的 {@link FlowNodeException} 实例
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白时抛出
     */
    public static FlowNodeException permanent(String errorCode, String message) {
        return new FlowNodeException(false, errorCode, message, null);
    }

    /**
     * 创建携带错误码与原因异常的业务永久错误。
     *
     * @param errorCode 错误码；允许为 {@code null} 或空白，空白值会被归一化为 {@code null}
     * @param message 失败描述信息；不能为 {@code null} 或空白
     * @param cause 底层原因异常；允许为 {@code null}
     * @return {@code retryable} 为 {@code false} 的 {@link FlowNodeException} 实例
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白时抛出
     */
    public static FlowNodeException permanent(String errorCode, String message, Throwable cause) {
        return new FlowNodeException(false, errorCode, message, cause);
    }

    /**
     * 创建不携带错误码与原因异常的瞬时可重试错误。
     *
     * @param message 失败描述信息；不能为 {@code null} 或空白
     * @return {@code retryable} 为 {@code true} 的 {@link FlowNodeException} 实例
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白时抛出
     */
    public static FlowNodeException retryable(String message) {
        return new FlowNodeException(true, null, message, null);
    }

    /**
     * 创建携带原因异常的瞬时可重试错误。
     *
     * @param message 失败描述信息；不能为 {@code null} 或空白
     * @param cause 底层原因异常；允许为 {@code null}
     * @return {@code retryable} 为 {@code true} 的 {@link FlowNodeException} 实例
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白时抛出
     */
    public static FlowNodeException retryable(String message, Throwable cause) {
        return new FlowNodeException(true, null, message, cause);
    }

    /**
     * 创建携带错误码的瞬时可重试错误。
     *
     * @param errorCode 错误码；允许为 {@code null} 或空白，空白值会被归一化为 {@code null}
     * @param message 失败描述信息；不能为 {@code null} 或空白
     * @return {@code retryable} 为 {@code true} 的 {@link FlowNodeException} 实例
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白时抛出
     */
    public static FlowNodeException retryable(String errorCode, String message) {
        return new FlowNodeException(true, errorCode, message, null);
    }

    /**
     * 创建携带错误码与原因异常的瞬时可重试错误。
     *
     * @param errorCode 错误码；允许为 {@code null} 或空白，空白值会被归一化为 {@code null}
     * @param message 失败描述信息；不能为 {@code null} 或空白
     * @param cause 底层原因异常；允许为 {@code null}
     * @return {@code retryable} 为 {@code true} 的 {@link FlowNodeException} 实例
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白时抛出
     */
    public static FlowNodeException retryable(String errorCode, String message, Throwable cause) {
        return new FlowNodeException(true, errorCode, message, cause);
    }

    /**
     * 判断当前异常是否属于瞬时可重试错误。
     *
     * @return 当允许执行器按重试策略重试时返回 {@code true}，业务永久错返回 {@code false}
     */
    public boolean isRetryable() {
        return retryable;
    }

    /**
     * 判断当前异常是否属于业务永久错误。
     *
     * @return 当属于不可重试的业务永久错误时返回 {@code true}，否则返回 {@code false}
     */
    public boolean isPermanent() {
        return !retryable;
    }

    /**
     * 读取附加错误码。
     *
     * @return 去首尾空白后的错误码；未指定或为空白时返回 {@code null}
     */
    public String getErrorCode() {
        return errorCode;
    }

    /**
     * 校验失败描述非空且非空白。
     *
     * @param message 待校验的失败描述；不能为 {@code null} 或空白
     * @return 原始失败描述字符串
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白时抛出
     */
    private static String requireMessage(String message) {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("FlowNodeException message must not be null or blank");
        }
        return message;
    }

    /**
     * 将空白错误码归一化为 {@code null}，并对非空错误码去除首尾空白。
     *
     * @param errorCode 待归一化的错误码；允许为 {@code null}
     * @return 去空白后的错误码；输入为 {@code null} 或空白时返回 {@code null}
     */
    private static String normalizeErrorCode(String errorCode) {
        if (errorCode == null) {
            return null;
        }
        String trimmed = errorCode.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
