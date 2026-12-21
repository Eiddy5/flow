package org.flow.core.runners;

import java.util.Optional;

import org.flow.core.docs.JsonSchemaGenerator;
import org.flow.core.models.tasks.runners.TaskLogLineMatcher;
import org.flow.core.trace.TracerFactory;
import org.flow.core.utils.UriProvider;

import io.micrometer.observation.ObservationRegistry;
import io.micronaut.context.ApplicationContext;

/**
 * Provides access to Flow internal services beans.
 * Must only be called when absolutely necessary.
 * Not part of the official plugin API, so it may be changed without notice.
 */
public class Services {
    private ApplicationContext applicationContext;

    Services(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    /**
     * Provides access to the {@link TracerFactory} bean.
     */
    public TracerFactory tracerFactory() {
        return applicationContext.getBean(TracerFactory.class);
    }

    /**
     * Provides access to the {@link UriProvider} bean from.
     */
    public UriProvider uriProvider() {
        return applicationContext.getBean(UriProvider.class);
    }

    /**
     * Provides access to the {@link TaskLogLineMatcher} bean.
     */
    public TaskLogLineMatcher taskLogLineMatcher() {
        return applicationContext.getBean(TaskLogLineMatcher.class);
    }

    /**
     * Provides access to the {@link ObservationRegistry} bean.
     */
    public Optional<ObservationRegistry> observationRegistry() {
        return applicationContext.findBean(ObservationRegistry.class);
    }

    /**
     * Provides access to the {@link JsonSchemaGenerator} bean.
     */
    public JsonSchemaGenerator jsonSchemaGenerator() {
        return applicationContext.getBean(JsonSchemaGenerator.class);
    }

    /**
     * 从当前应用上下文获取指定类型的内部服务 Bean。
     *
     * @param clazz 目标服务类型；不能为 {@code null}
     * @param <T> 服务类型参数
     * @return 容器中的对应服务实例
     */
    public <T> T additionalService(Class<T> clazz) {
        return this.applicationContext.getBean(clazz);
    }
}
