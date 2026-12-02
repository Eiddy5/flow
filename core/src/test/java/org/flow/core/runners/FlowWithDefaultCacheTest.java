package org.flow.core.runners;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.flow.core.models.flows.FlowWithSource;

import static org.assertj.core.api.Assertions.assertThat;

class FlowWithDefaultCacheTest {
    private FlowWithDefaultCache cache;

    @BeforeEach
    void setUp() {
        cache = new FlowWithDefaultCache();
    }

    @Test
    void shouldReturnEmptyOnCacheMiss() {
        assertThat(cache.getIfPresent("unknown-key")).isEmpty();
    }

    @Test
    void shouldReturnValueOnCacheHit() {
        FlowWithSource flow = flowOf("tenant", "flow-a", 1);
        cache.put(flow.uid(), ProcessedFlow.of(flow));

        assertThat(cache.getIfPresent(flow.uid())).contains(ProcessedFlow.of(flow));
    }

    @Test
    void shouldInvalidateByKey() {
        FlowWithSource flow = flowOf("tenant", "flow-a", 1);
        cache.put(flow.uid(), ProcessedFlow.of(flow));

        cache.invalidate(flow.uid());

        assertThat(cache.getIfPresent(flow.uid())).isEmpty();
    }

    @Test
    void shouldFlushAllEntriesForTenant() {
        FlowWithSource flowA = flowOf("tenant-1", "flow-a", 1);
        FlowWithSource flowB = flowOf("tenant-1", "flow-b", 1);
        FlowWithSource flowC = flowOf("tenant-2", "flow-c", 1);
        cache.put(flowA.uid(), ProcessedFlow.of(flowA));
        cache.put(flowB.uid(), ProcessedFlow.of(flowB));
        cache.put(flowC.uid(), ProcessedFlow.of(flowC));

        cache.flush("tenant-1");

        assertThat(cache.getIfPresent(flowA.uid())).isEmpty();
        assertThat(cache.getIfPresent(flowB.uid())).isEmpty();
        assertThat(cache.getIfPresent(flowC.uid())).contains(ProcessedFlow.of(flowC));
    }

    @Test
    void shouldFlushNullTenantEntries() {
        FlowWithSource flowNull = flowOf(null, "flow-a", 1);
        FlowWithSource flowOther = flowOf("tenant-1", "flow-b", 1);
        cache.put(flowNull.uid(), ProcessedFlow.of(flowNull));
        cache.put(flowOther.uid(), ProcessedFlow.of(flowOther));

        cache.flush(null);

        assertThat(cache.getIfPresent(flowNull.uid())).isEmpty();
        assertThat(cache.getIfPresent(flowOther.uid())).contains(ProcessedFlow.of(flowOther));
    }

    @Test
    void shouldExpireEverythingOnFlushAll() {
        FlowWithSource flowA = flowOf("tenant-1", "flow-a", 1);
        FlowWithSource flowB = flowOf("tenant-2", "flow-b", 1);
        cache.put(flowA.uid(), ProcessedFlow.of(flowA));
        cache.put(flowB.uid(), ProcessedFlow.of(flowB));

        cache.flushAll();

        assertThat(cache.getIfPresent(flowA.uid())).isEmpty();
        assertThat(cache.getIfPresent(flowB.uid())).isEmpty();
    }

    @Test
    void shouldNotExpireFlowsOfOtherTenantWithSameFlowId() {
        FlowWithSource flowT1 = flowOf("tenant-1", "flow-a", 1);
        FlowWithSource flowT2 = flowOf("tenant-2", "flow-a", 1);
        cache.put(flowT1.uid(), ProcessedFlow.of(flowT1));
        cache.put(flowT2.uid(), ProcessedFlow.of(flowT2));

        cache.flush("tenant-1");

        assertThat(cache.getIfPresent(flowT1.uid())).isEmpty();
        assertThat(cache.getIfPresent(flowT2.uid())).contains(ProcessedFlow.of(flowT2));
    }

    private FlowWithSource flowOf(String tenantId, String id, int revision) {
        return FlowWithSource.builder()
            .tenantId(tenantId)
            .id(id)
            .revision(revision)
            .build();
    }
}
