package org.flow.core.validations;

import java.util.List;

import org.flow.core.models.flows.Flow;

/**
 * 宿主业务域流程节点校验 SPI。
 * 宿主应用可按需注册一个或多个 {@code @Singleton} 实现，在流程保存或发布前由
 * {@link FlowValidationService#validateFlow(Flow, String, String)} 统一回调，
 * 用于校验业务节点引用的外部资源存在性与业务合法性。
 */
public interface FlowNodeValidator {

    /**
     * 对指定租户下的流程定义执行业务域节点校验，不应修改传入的流程对象。
     * 实现方可通过返回非空 {@link FlowValidationIssue} 列表报告违例，返回空列表表示校验通过；
     * 也可直接抛出 {@link jakarta.validation.ConstraintViolationException}，由校验管线统一汇总。
     *
     * @param flow 待校验的流程定义对象，不能为 {@code null}
     * @param tenantId 当前操作所属的企业/租户标识，允许为 {@code null}
     * @return 业务域违例列表；全部合法时返回空列表，不应返回 {@code null}
     */
    List<FlowValidationIssue> validate(Flow flow, String tenantId);
}
