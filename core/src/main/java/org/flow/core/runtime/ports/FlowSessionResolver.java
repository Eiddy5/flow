package org.flow.core.runtime.ports;

import java.util.Map;
import java.util.Optional;

import org.paas.session.Session;
import org.paas.session.SessionUser;

/**
 * 宿主可选 SPI，用于在异步节点执行时按企业标识、操作者标识与执行标签还原宿主业务 {@link Session}。
 *
 * @param <S> 宿主会话类型
 * @param <U> 宿主会话用户类型
 */
public interface FlowSessionResolver<S extends Session<U>, U extends SessionUser> {
    /**
     * 根据执行上下文身份信息解析宿主会话。
     *
     * @param tenantId 企业标识；不能为 {@code null} 或空白
     * @param actorId 触发或恢复操作者标识；后台自动触发时可能为 {@code null}
     * @param labels 执行实例附加标签映射；可能为空映射，不应被实现修改
     * @return 解析到的宿主会话；无法还原或无对应会话时返回 {@link Optional#empty()}
     */
    Optional<S> resolve(String tenantId, String actorId, Map<String, String> labels);
}
