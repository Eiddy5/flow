package org.flow.core.runtime.model;

import java.util.Objects;

/**
 * 流程运行时冲突异常，用于表示同企业流程重名、乐观锁版本冲突、同企业自定义实例编号冲突或 CAS 并发冲突。
 */
public class FlowConflictException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private ConflictType conflictType;
    private String tenantId;
    private String resourceId;

    /**
     * 冲突类别枚举，区分业务级唯一/版本冲突与并发 CAS 冲突。
     */
    public enum ConflictType {
        DUPLICATE_FLOW,
        REVISION_CONFLICT,
        DUPLICATE_EXECUTION_ID,
        CAS_CONFLICT
    }

    /**
     * 构造流程冲突异常。
     *
     * @param conflictType 冲突类别；不能为 {@code null}
     * @param tenantId 所属企业或租户标识；允许为 {@code null}
     * @param resourceId 发生冲突的资源标识（如 flowId 或 executionId）；允许为 {@code null}
     * @param message 冲突描述信息；不能为 {@code null} 或空白
     * @param cause 底层原因异常；允许为 {@code null}
     * @throws NullPointerException 当 {@code conflictType} 为 {@code null} 时抛出
     * @throws IllegalArgumentException 当 {@code message} 为 {@code null} 或空白时抛出
     */
    public FlowConflictException(
        ConflictType conflictType,
        String tenantId,
        String resourceId,
        String message,
        Throwable cause
    ) {
        super(requireMessage(message), cause);
        this.conflictType = Objects.requireNonNull(conflictType, "conflictType must not be null");
        this.tenantId = tenantId;
        this.resourceId = resourceId;
    }

    /**
     * 创建同企业流程重名冲突异常。
     *
     * @param tenantId 企业标识；不能为 {@code null}
     * @param flowId 重复的流程标识；不能为 {@code null}
     * @return 冲突类型为 {@link ConflictType#DUPLICATE_FLOW} 的异常实例
     */
    public static FlowConflictException duplicateFlow(String tenantId, String flowId) {
        return new FlowConflictException(
            ConflictType.DUPLICATE_FLOW,
            tenantId,
            flowId,
            "Flow already exists for tenant '" + tenantId + "' and flowId '" + flowId + "'",
            null
        );
    }

    /**
     * 创建流程编辑乐观锁版本冲突异常。
     *
     * @param tenantId 企业标识；不能为 {@code null}
     * @param flowId 流程标识；不能为 {@code null}
     * @param expectedRevision 调用方期望的基线版本号
     * @return 冲突类型为 {@link ConflictType#REVISION_CONFLICT} 的异常实例
     */
    public static FlowConflictException revisionConflict(String tenantId, String flowId, int expectedRevision) {
        return new FlowConflictException(
            ConflictType.REVISION_CONFLICT,
            tenantId,
            flowId,
            "Flow revision conflict for tenant '" + tenantId + "', flowId '" + flowId
                + "', expectedRevision=" + expectedRevision,
            null
        );
    }

    /**
     * 创建同企业自定义执行实例编号冲突异常。
     *
     * @param tenantId 企业标识；不能为 {@code null}
     * @param executionId 重复的执行实例编号；不能为 {@code null}
     * @return 冲突类型为 {@link ConflictType#DUPLICATE_EXECUTION_ID} 的异常实例
     */
    public static FlowConflictException duplicateExecutionId(String tenantId, String executionId) {
        return new FlowConflictException(
            ConflictType.DUPLICATE_EXECUTION_ID,
            tenantId,
            executionId,
            "Execution already exists for tenant '" + tenantId + "' and executionId '" + executionId + "'",
            null
        );
    }

    /**
     * 创建行级 CAS 乐观更新冲突异常。
     *
     * @param tenantId 企业标识；允许为 {@code null}
     * @param resourceId 发生并发写冲突的记录标识；允许为 {@code null}
     * @return 冲突类型为 {@link ConflictType#CAS_CONFLICT} 的异常实例
     */
    public static FlowConflictException casConflict(String tenantId, String resourceId) {
        return new FlowConflictException(
            ConflictType.CAS_CONFLICT,
            tenantId,
            resourceId,
            "CAS conflict for tenant '" + tenantId + "' and resource '" + resourceId + "'",
            null
        );
    }

    /**
     * 使用指定参数创建通用冲突异常。
     *
     * @param conflictType 冲突类别；不能为 {@code null}
     * @param tenantId 企业标识；允许为 {@code null}
     * @param resourceId 资源标识；允许为 {@code null}
     * @param message 冲突描述；不能为 {@code null} 或空白
     * @param cause 底层原因异常；允许为 {@code null}
     * @return 新的冲突异常实例
     */
    public static FlowConflictException of(
        ConflictType conflictType,
        String tenantId,
        String resourceId,
        String message,
        Throwable cause
    ) {
        return new FlowConflictException(conflictType, tenantId, resourceId, message, cause);
    }

    /**
     * 返回冲突类别。
     *
     * @return 非空冲突类别枚举
     */
    public ConflictType conflictType() {
        return conflictType;
    }

    /**
     * 返回冲突所属的企业标识。
     *
     * @return 企业标识；未指定时为 {@code null}
     */
    public String tenantId() {
        return tenantId;
    }

    /**
     * 返回发生冲突的资源标识。
     *
     * @return 资源标识；未指定时为 {@code null}
     */
    public String resourceId() {
        return resourceId;
    }

    /**
     * 校验异常消息非空非空白。
     *
     * @param message 待校验的消息文本
     * @return 原始消息文本
     * @throws IllegalArgumentException 当消息为 {@code null} 或空白时抛出
     */
    private static String requireMessage(String message) {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message must not be blank");
        }
        return message;
    }
}
