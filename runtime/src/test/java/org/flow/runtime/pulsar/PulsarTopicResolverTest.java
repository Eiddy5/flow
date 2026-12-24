package org.flow.runtime.pulsar;

import java.util.Optional;

import org.apache.pulsar.client.api.Producer;
import org.apache.pulsar.client.api.PulsarClientException;
import org.flow.core.runtime.events.FlowAdvanceEvent;
import org.junit.jupiter.api.Test;
import org.paas.pulsar.Pulsar;
import org.paas.pulsar.PulsarFactory;
import org.paas.pulsar.config.PulsarClientConfiguration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link PulsarTopicResolver} 物理 Topic 与订阅命名解析单元测试。
 */
class PulsarTopicResolverTest {

    /**
     * 验证已装配 {@link PulsarFactory} 且 Producer 正常返回物理 Topic 时优先使用 Producer Topic。
     */
    @Test
    @SuppressWarnings("unchecked")
    void shouldPreferPhysicalTopicFromPulsarProducer() throws PulsarClientException {
        PulsarFactory factory = mock(PulsarFactory.class);
        Pulsar<FlowAdvanceEvent> pulsar = mock(Pulsar.class);
        Producer<FlowAdvanceEvent> producer = mock(Producer.class);
        when(factory.get("flow_advance", FlowAdvanceEvent.class)).thenReturn(pulsar);
        when(pulsar.getProducer()).thenReturn(producer);
        when(producer.getTopic()).thenReturn("persistent://public/default/cses_flow_advance");

        PulsarTopicResolver resolver = new PulsarTopicResolver(factory, null, "cses", () -> "local-dev");

        String resolved = resolver.resolvePhysicalTopic("flow_advance", FlowAdvanceEvent.class);
        assertThat(resolved).isEqualTo("persistent://public/default/cses_flow_advance");
    }

    /**
     * 验证兜底命名规则在带/不带 {@code applicationName} 及 {@code development} 开关组合下与 {@code paas-pulsar} 完全一致。
     */
    @Test
    void shouldMatchPaasPulsarNamingRuleAcrossAppNameAndDevelopmentFlags() {
        PulsarClientConfiguration prodConfig = mock(PulsarClientConfiguration.class);
        when(prodConfig.getDevelopment()).thenReturn(Optional.of(false));

        PulsarClientConfiguration devConfig = mock(PulsarClientConfiguration.class);
        when(devConfig.getDevelopment()).thenReturn(Optional.of(true));

        PulsarTopicResolver noAppProd = new PulsarTopicResolver(null, prodConfig, null, () -> "devbox");
        assertThat(noAppProd.resolvePhysicalTopic("flow_advance", FlowAdvanceEvent.class))
            .isEqualTo("_flow_advance");
        assertThat(noAppProd.resolveSubscriptionName("flow_advance_sub"))
            .isEqualTo("_flow_advance_sub");

        PulsarTopicResolver withAppProd = new PulsarTopicResolver(null, prodConfig, "cses", () -> "devbox");
        assertThat(withAppProd.resolvePhysicalTopic("flow_advance", FlowAdvanceEvent.class))
            .isEqualTo("cses_flow_advance");
        assertThat(withAppProd.resolveSubscriptionName("flow_advance_sub"))
            .isEqualTo("cses_flow_advance_sub");

        PulsarTopicResolver withAppDev = new PulsarTopicResolver(null, devConfig, "cses", () -> "devbox");
        assertThat(withAppDev.resolvePhysicalTopic("flow_advance", FlowAdvanceEvent.class))
            .isEqualTo("debug_devbox_cses_flow_advance");
        assertThat(withAppDev.resolveSubscriptionName("flow_advance_sub"))
            .isEqualTo("debug_devbox_cses_flow_advance_sub");

        PulsarTopicResolver noAppDev = new PulsarTopicResolver(null, devConfig, "", () -> "devbox");
        assertThat(noAppDev.resolvePhysicalTopic("flow_task", FlowAdvanceEvent.class))
            .isEqualTo("debug_devbox__flow_task");
    }

    /**
     * 验证 Producer 获取失败时平滑降级到命名规则而不阻断解析。
     */
    @Test
    @SuppressWarnings("unchecked")
    void shouldFallbackToNamingRuleWhenProducerLookupFails() throws PulsarClientException {
        PulsarFactory factory = mock(PulsarFactory.class);
        Pulsar<FlowAdvanceEvent> pulsar = mock(Pulsar.class);
        when(factory.get("flow_advance", FlowAdvanceEvent.class)).thenReturn(pulsar);
        when(pulsar.getProducer()).thenThrow(new PulsarClientException("broker unreachable"));

        PulsarTopicResolver resolver = new PulsarTopicResolver(factory, null, "flowapp", () -> "node1");

        assertThat(resolver.resolvePhysicalTopic("flow_advance", FlowAdvanceEvent.class))
            .isEqualTo("flowapp_flow_advance");
    }
}
