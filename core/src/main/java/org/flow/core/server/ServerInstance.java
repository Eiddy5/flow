package org.flow.core.server;

import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import org.flow.core.utils.IdUtils;

/**
 * 当前内嵌引擎所属宿主节点的运行时信息（每个 Pod/JVM 共享同一个静态节点标识）。
 *
 * @param id 节点实例标识
 * @param version Flow 版本号
 * @param hostname 节点主机名
 * @param props 节点扩展属性
 * @param metrics 节点指标集合
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonIgnoreProperties(ignoreUnknown = true)
public record ServerInstance(
    String id,
    String version,
    String hostname,
    Map<String, Object> props,
    Set<Metric> metrics) {

    /** 静态 JVM 节点标识。 */
    public static final String INSTANCE_ID = IdUtils.create();

    /**
     * 使用当前 JVM 静态节点标识构造 {@link ServerInstance}。
     *
     * @param version Flow 版本号
     * @param hostname 节点主机名
     * @param props 节点扩展属性
     * @param metrics 节点指标集合
     */
    public ServerInstance(
        final String version,
        final String hostname,
        final Map<String, Object> props,
        final Set<Metric> metrics) {
        this(INSTANCE_ID, version, hostname, props, metrics);
    }
}
