package org.flow.core.validations;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import jakarta.validation.Payload;

/**
 * 标记流程定义（{@link org.flow.core.models.flows.Flow}）的跨字段结构校验元数据。
 * 由 {@link FlowValidationService} 在纯 Java 规则链中校验重名步骤/触发器、禁止自递归、输入依赖图与默认值合法性等规则。
 */
@Retention(RetentionPolicy.RUNTIME)
public @interface FlowValidation {
    /**
     * 默认校验失败提示消息。
     *
     * @return 错误消息模板
     */
    String message() default "invalid Flow";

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
