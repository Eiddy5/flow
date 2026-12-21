package org.flow.core.server;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.flow.core.contexts.FlowContext;
import org.flow.core.utils.Network;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * 构造当前内嵌节点 {@link ServerInstance} 元数据的工厂。
 */
@Singleton
public class ServerInstanceFactory {

    private final FlowContext context;

    /**
     * 构造节点实例工厂。
     *
     * @param context 内嵌运行上下文；不能为 {@code null}
     */
    @Inject
    public ServerInstanceFactory(final FlowContext context) {
        this.context = Objects.requireNonNull(context, "FlowContext cannot be null");
    }

    /**
     * 基于当前版本与本机主机名构造节点实例快照。
     *
     * @return 新的 {@link ServerInstance} 实例
     */
    public ServerInstance newServerInstance() {
        return new ServerInstance(
            context.getVersion(),
            Network.localHostname(),
            Map.of(),
            Set.of()
        );
    }
}
