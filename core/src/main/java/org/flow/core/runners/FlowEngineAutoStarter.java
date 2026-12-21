package org.flow.core.runners;

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.event.ApplicationEventListener;
import io.micronaut.context.event.StartupEvent;
import jakarta.inject.Singleton;

/**
 * 监听 Micronaut 容器启动事件并自动启动内嵌 {@link FlowEngine}。
 * <p>
 * 仅启动运行角色，不执行任何数据库建表操作；数据库结构由业务侧统一管理。
 * 如需由宿主或测试接管启动时机，可配置 {@code flow.engine.auto-start=false} 关闭自动启动。
 */
@Singleton
@Requires(beans = FlowEngine.class)
@Requires(property = "flow.engine.auto-start", notEquals = "false")
public class FlowEngineAutoStarter implements ApplicationEventListener<StartupEvent> {
    private FlowEngine flowEngine;

    /**
     * 创建绑定到当前容器内嵌引擎的自动启动监听器。
     *
     * @param flowEngine 待自动启动的内嵌引擎实例；不能为 {@code null}
     */
    public FlowEngineAutoStarter(FlowEngine flowEngine) {
        this.flowEngine = flowEngine;
    }

    /**
     * 在容器完成启动后拉起内嵌引擎的所有运行角色。
     *
     * @param event Micronaut 容器启动完成事件；不能为 {@code null}
     */
    @Override
    public void onApplicationEvent(StartupEvent event) {
        flowEngine.start();
    }
}
