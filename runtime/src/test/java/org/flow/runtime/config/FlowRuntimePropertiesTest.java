package org.flow.runtime.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link FlowRuntimeProperties} 配置默认值与超时安全护栏单元测试。
 */
class FlowRuntimePropertiesTest {

    /**
     * 验证默认配置全部符合架构设计红线且能够通过合法性校验。
     */
    @Test
    void defaultsShouldSatisfyAllGuardrails() {
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();

        assertThatCode(properties::validate).doesNotThrowAnyException();
        assertThat(properties.getAdvanceTopic()).isEqualTo("flow_advance");
        assertThat(properties.getTaskTopic()).isEqualTo("flow_task");
        assertThat(properties.getControlTopic()).isEqualTo("flow_control");
        assertThat(properties.getCronSyncTopic()).isEqualTo("flow_cron_sync");
        assertThat(properties.isPulsarEnabled()).isTrue();
        assertThat(properties.isTemporalEnabled()).isTrue();
        assertThat(properties.isConsumersEnabled()).isTrue();
        assertThat(properties.getMaxAllowedTaskTimeoutMillis()).isEqualTo(300_000L);
        assertThat(properties.getTaskAckTimeoutMillis()).isEqualTo(360_000L);
        assertThat(properties.getTenantTaskConcurrencyRatio()).isEqualTo(0.5d);
        assertThat(properties.getTenantDeferDelayMillis()).isEqualTo(500L);
        assertThat(properties.getPendingActionRecoveryIntervalMillis()).isEqualTo(30_000L);
        assertThat(properties.getPendingActionStaleThresholdMillis()).isEqualTo(10_000L);
        assertThat(properties.getTemporalTaskQueue()).isEqualTo("flow-delay");
        assertThat(properties.getTemporalNamespace()).isEqualTo("default");
        assertThat(properties.maxTenantTaskSlots()).isEqualTo(8);
    }

    /**
     * 验证 {@code taskAckTimeoutMillis < maxAllowedTaskTimeoutMillis + 60_000L} 时必须被护栏拒绝。
     */
    @Test
    void validateShouldRejectInsufficientTaskAckTimeout() {
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        properties.setMaxAllowedTaskTimeoutMillis(300_000L);
        properties.setTaskAckTimeoutMillis(359_999L);

        assertThatThrownBy(properties::validate)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("taskAckTimeoutMillis")
            .hasMessageContaining("360000");

        properties.setTaskAckTimeoutMillis(360_000L);
        assertThatCode(properties::validate).doesNotThrowAnyException();
    }

    /**
     * 验证单企业槽位占比上限非法值校验与单线程节点至少保留 1 槽位的防死锁下限。
     */
    @Test
    void tenantConcurrencyRatioAndSlotsShouldBeGuarded() {
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        properties.setTaskWorkers(1);
        properties.setTenantTaskConcurrencyRatio(0.5d);
        assertThat(properties.maxTenantTaskSlots()).isEqualTo(1);

        properties.setTenantTaskConcurrencyRatio(0.0d);
        assertThatThrownBy(properties::validate)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("tenantTaskConcurrencyRatio");

        properties.setTenantTaskConcurrencyRatio(1.1d);
        assertThatThrownBy(properties::validate)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("tenantTaskConcurrencyRatio");
    }

    /**
     * 验证 {@code temporalUri} 优先使用显式配置并在为空时回退至根级 {@code temporal.uri}。
     */
    @Test
    void temporalUriShouldFallbackToRootProperty() {
        FlowRuntimeProperties properties = FlowRuntimeProperties.defaults();
        assertThat(properties.getTemporalUri()).isNull();

        properties.setRootTemporalUri("127.0.0.1:7233");
        assertThat(properties.getTemporalUri()).isEqualTo("127.0.0.1:7233");

        properties.setTemporalUri("temporal.internal:7233");
        assertThat(properties.getTemporalUri()).isEqualTo("temporal.internal:7233");
    }
}
