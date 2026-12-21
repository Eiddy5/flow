package org.flow.core.contexts;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import com.google.common.base.Suppliers;

import org.flow.core.plugins.PluginRegistry;
import org.flow.core.storages.StorageInterface;
import org.flow.core.utils.VersionProvider;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Requires;
import lombok.extern.slf4j.Slf4j;

/**
 * Utility class for retrieving common information about a Flow Server at runtime.
 */
@Slf4j
@SuppressWarnings("this-escape")
public abstract class FlowContext {

    private static final AtomicReference<FlowContext> INSTANCE = new AtomicReference<>();

    // Properties
    public static final String FLOW_ALLOCATED_CPU_CORES = "flow.allocated-cpu-cores";

    /**
     * Gets the current {@link FlowContext}.
     *
     * @return The context.
     * @throws IllegalStateException if not context is initialized.
     */
    public static FlowContext getContext() {
        return Optional.ofNullable(INSTANCE.get())
            .orElseThrow(() -> new IllegalStateException("Flow context not initialized"));
    }

    /**
     * Sets the current {@link FlowContext}.
     *
     * @param context The context.
     */
    public static void setContext(final FlowContext context) {
        FlowContext.INSTANCE.set(context);
    }

    /**
     * Number of CPU cores allocated for the Flow process.
     * It defaults to the number of available CPU cores but can be overridden by setting {@link #FLOW_ALLOCATED_CPU_CORES} configuration property.
     * It is used everywhere we compute a number of threads based on the number of CPU cores instead of directly relying on the number of available CPU cores.
     */
    public abstract int getAllocatedCpuCores();

    /**
     * Returns the Flow Version.
     *
     * @return the string version.
     */
    public abstract String getVersion();

    /**
     * Returns the Flow Plugin Registry.
     *
     * @return the {@link PluginRegistry}.
     */
    public abstract PluginRegistry getPluginRegistry();

    public abstract StorageInterface getStorageInterface();

    /**
     * Returns the Micronaut active environments.
     */
    public abstract Set<String> getEnvironments();

    /**
     * Shutdowns the Flow application.
     * WARNING: this method is not safe to be called from the global FlowContext static instance as in unit test,
     * this instance may have already been replaced by a fresh one, so you might shut down the next test run!
     * The safe pattern is to inject a FlowContext instance and call this method on it.
     */
    public void shutdown() {
        // noop
    }

    /**
     * Flow context initializer
     */
    @Context
    @Requires(missingBeans = FlowContext.class)
    public static class Initializer extends FlowContext {

        private final ApplicationContext applicationContext;
        private final Supplier<String> version;

        private final AtomicBoolean isShutdown = new AtomicBoolean(false);

        /**
         * 创建绑定当前宿主 {@link ApplicationContext} 的内嵌上下文初始化器。
         *
         * @param applicationContext 宿主应用容器；不能为 {@code null}
         */
        public Initializer(ApplicationContext applicationContext) {
            this.applicationContext = applicationContext;
            // Lazy init of the version
            this.version = Suppliers.memoize(() ->
            // VersionProvider is not always available, for example in unit tests, so we use Optional to avoid issues in those cases.
            Optional.ofNullable(applicationContext.getBean(VersionProvider.class)).map(VersionProvider::getVersion).orElse(null)
            );
            FlowContext.setContext(this);
        }

        /** 宿主 Context 销毁后释放静态引用；不清除随后创建的其他 Context。 */
        @jakarta.annotation.PreDestroy
        public void releaseContext() {
            INSTANCE.compareAndSet(this, null);
        }

        @Override
        public int getAllocatedCpuCores() {
            return applicationContext.getProperty(FLOW_ALLOCATED_CPU_CORES, Integer.class)
                .orElse(Runtime.getRuntime().availableProcessors());
        }

        /**
         * 仅请求停止本容器内的 {@link org.flow.core.runners.FlowEngine}，绝不关闭宿主 {@link ApplicationContext}。
         */
        @Override
        public void shutdown() {
            if (isShutdown.compareAndSet(false, true)) {
                if (!applicationContext.isRunning()) {
                    log.info("Flow engine - Shutdown skipped because application context is not running");
                    return;
                }
                Optional<org.flow.core.runners.FlowEngine> engine = applicationContext.findBean(org.flow.core.runners.FlowEngine.class);
                if (engine.isPresent() && engine.get().hasStarted()) {
                    engine.get().requestStop();
                    log.info("Flow engine - Shutdown requested; host application context remains running");
                } else {
                    log.warn("Flow engine - Shutdown requested while FlowEngine is absent or not started; keeping host application context running");
                }
            }
        }

        /** {@inheritDoc} **/
        @Override
        public String getVersion() {
            return version.get();
        }

        /** {@inheritDoc} **/
        @Override
        public PluginRegistry getPluginRegistry() {
            if (this.applicationContext == null) {
                throw new IllegalStateException("ApplicationContext is null");
            }
            // Lazy init of the PluginRegistry.
            return this.applicationContext.getBean(PluginRegistry.class);
        }

        @Override
        public StorageInterface getStorageInterface() {
            if (this.applicationContext == null) {
                throw new IllegalStateException("ApplicationContext is null");
            }
            // Lazy init of the StorageInterface.
            return this.applicationContext.getBean(StorageInterface.class);
        }

        @Override
        public Set<String> getEnvironments() {
            return this.applicationContext.getEnvironment().getActiveNames();
        }
    }
}
