package org.flow.scheduler.vnodes;

import org.junit.jupiter.api.Test;

import org.flow.core.models.flows.FlowId;
import org.flow.core.models.triggers.TriggerId;
import org.flow.core.scheduler.vnodes.VNodes;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;

class VNodesTest {

    @Test
    void shouldGetConsistentHashing() {
        int hash1 = VNodes.hash("random-string");
        int hash2 = VNodes.hash("random-string");
        assertThat(hash1).isEqualTo(hash2);
    }

    @Test
    void shouldComputeSameHashForBothTriggerAndFlow() {
        int vNode1 = VNodes.computeVNodeFromTrigger(TriggerId.of("tenant", "flow", "trigger"), 16);
        int vNode2 = VNodes.computeVNodeFromFlow(FlowId.of("tenant", "flow", null), 16);

        assertThat(vNode1).isEqualTo(vNode2);
    }
}