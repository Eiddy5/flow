package org.flow.runtime.pulsar;

import java.util.Objects;
import java.util.function.Supplier;

import org.apache.pulsar.client.api.Producer;
import org.apache.pulsar.client.api.PulsarClientException;
import org.paas.common.util.NetUtil;
import org.paas.pulsar.Pulsar;
import org.paas.pulsar.PulsarFactory;
import org.paas.pulsar.config.PulsarClientConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micronaut.context.annotation.Value;
import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * Pulsar 物理 Topic 与订阅名解析器：精确对齐 {@code paas-pulsar} 内部的命名规则。
 * 优先复用 {@link Pulsar#getProducer()} 返回的真实物理 Topic 名；兜底按
 * {@code (applicationName == null ? "" : applicationName) + "_" + name} 拼接，
 * 且在 {@code pulsar.development == true} 时自动追加 {@code "debug_" + NetUtil.getLocalName() + "_"} 前缀。
 */
@Singleton
public class PulsarTopicResolver {
    private static final Logger LOG = LoggerFactory.getLogger(PulsarTopicResolver.class);

    private PulsarFactory pulsarFactory;
    private PulsarClientConfiguration clientConfiguration;
    private String applicationName;
    private Supplier<String> localHostNameSupplier;

    /**
     * Micronaut 容器注入构造器，接入 {@code paas-pulsar} 工厂、配置与应用名。
     *
     * @param pulsarFactory 可选的 {@code paas-pulsar} 工厂，用于优先读取 Producer 真实物理 Topic 名
     * @param clientConfiguration 可选的 Pulsar 客户端配置，用于判定 {@code development} 调试前缀
     * @param applicationName 当前应用名（{@code micronaut.application.name}）；允许为 {@code null}
     */
    @Inject
    public PulsarTopicResolver(
        @Nullable PulsarFactory pulsarFactory,
        @Nullable PulsarClientConfiguration clientConfiguration,
        @Nullable @Value("${micronaut.application.name:}") String applicationName
    ) {
        this(pulsarFactory, clientConfiguration, applicationName, NetUtil::getLocalName);
    }

    /**
     * 完整构造器，允许单测注入确定性的本机主机名提供者。
     *
     * @param pulsarFactory 可选的 {@code paas-pulsar} 工厂
     * @param clientConfiguration 可选的 Pulsar 客户端配置
     * @param applicationName 当前应用名；允许为 {@code null}
     * @param localHostNameSupplier 本机主机名提供者；不能为 {@code null}
     */
    public PulsarTopicResolver(
        @Nullable PulsarFactory pulsarFactory,
        @Nullable PulsarClientConfiguration clientConfiguration,
        @Nullable String applicationName,
        Supplier<String> localHostNameSupplier
    ) {
        this.pulsarFactory = pulsarFactory;
        this.clientConfiguration = clientConfiguration;
        this.applicationName = applicationName;
        this.localHostNameSupplier = Objects.requireNonNull(localHostNameSupplier, "localHostNameSupplier must not be null");
    }

    /**
     * 解析逻辑 Topic 对应的物理 Topic 名称：优先从 {@link PulsarFactory#get} 取得的
     * {@link Producer#getTopic()} 读取，避免与 {@code paas-pulsar} 租户/命名空间规则产生偏差；
     * 若未装配工厂或无法获取 Producer，则按 {@code paas-pulsar} 的 {@code nameBy} 规则兜底构造。
     *
     * @param logicalTopic 逻辑 Topic 名（如 {@code flow_advance}）；不能为 {@code null} 或空白
     * @param messageType 消息载体类型；不能为 {@code null}
     * @param <T> 消息载体泛型
     * @return 解析后的物理 Topic 名称
     * @throws IllegalArgumentException 当 {@code logicalTopic} 为空白时抛出
     */
    public <T> String resolvePhysicalTopic(String logicalTopic, Class<T> messageType) {
        requireNonBlank(logicalTopic, "logicalTopic");
        Objects.requireNonNull(messageType, "messageType must not be null");

        if (pulsarFactory != null) {
            try {
                Pulsar<T> pulsar = pulsarFactory.get(logicalTopic, messageType);
                if (pulsar != null) {
                    Producer<T> producer = pulsar.getProducer();
                    if (producer != null && producer.getTopic() != null && !producer.getTopic().isBlank()) {
                        return producer.getTopic();
                    }
                }
            } catch (PulsarClientException | RuntimeException e) {
                LOG.warn(
                    "Unable to resolve physical topic from Pulsar producer for logicalTopic={}, falling back to naming rule: {}",
                    logicalTopic,
                    e.getMessage()
                );
            }
        }
        return formatName(logicalTopic);
    }

    /**
     * 按 {@code paas-pulsar} 同款前缀规则解析逻辑订阅名称。
     *
     * @param logicalSubscription 逻辑订阅名；不能为 {@code null} 或空白
     * @return 带应用名与调试前缀的物理订阅名称
     * @throws IllegalArgumentException 当 {@code logicalSubscription} 为空白时抛出
     */
    public String resolveSubscriptionName(String logicalSubscription) {
        requireNonBlank(logicalSubscription, "logicalSubscription");
        return formatName(logicalSubscription);
    }

    /**
     * 精确复刻 {@code paas-pulsar} 的 {@code Pulsar.nameBy(String)} 命名规则。
     *
     * @param logicalName 原始逻辑名；不能为 {@code null} 或空白
     * @return 拼接后的物理名称
     */
    public String formatName(String logicalName) {
        requireNonBlank(logicalName, "logicalName");
        String prefix = applicationName == null ? "" : applicationName;
        String resolved = prefix + "_" + logicalName;
        if (isDevelopmentMode()) {
            String hostName = localHostNameSupplier.get();
            String safeHost = hostName == null ? "" : hostName;
            resolved = "debug_" + safeHost + "_" + resolved;
        }
        return resolved;
    }

    /**
     * 判断当前 Pulsar 客户端是否启用了开发隔离前缀模式（{@code pulsar.development == true}）。
     *
     * @return 处于开发模式返回 {@code true}，否则返回 {@code false}
     */
    private boolean isDevelopmentMode() {
        return clientConfiguration != null && clientConfiguration.getDevelopment().orElse(false);
    }

    /**
     * 校验字符串非空且非空白。
     *
     * @param value 待校验值
     * @param name 参数名称
     */
    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
