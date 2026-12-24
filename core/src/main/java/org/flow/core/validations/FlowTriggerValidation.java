package org.flow.core.validations;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import jakarta.validation.Payload;

/**
 * 标记上游流程触发器（{@code org.flow.plugin.core.trigger.Flow}）的结构校验元数据。
 * 由 {@link FlowValidationService} 在纯 Java 规则链中校验 {@code mode=AT_LEAST} 时 {@code minSatisfied} 的必填性与上界。
 */
@Retention(RetentionPolicy.RUNTIME)
public @interface FlowTriggerValidation {
    /**
     * 默认校验失败提示消息。
     *
     * @return 错误消息模板
     */
    String message() default "invalid flow trigger configuration";

    /**
     * 校验分组声明。
     *
     * @return 分组类数组
     */
    Class<?>[] groups() default {};

    /**
     * 约束附加负载声明。
     *
     * @return 负载类型数组
     */
    Class<? extends Payload>[] payload() default {};
}
