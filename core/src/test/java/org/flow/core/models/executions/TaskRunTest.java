package org.flow.core.models.executions;

import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.flow.core.models.assets.AssetIdentifier;
import org.flow.core.models.assets.AssetsInOut;
import org.flow.core.models.flows.State;
import org.flow.core.serializers.JacksonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class TaskRunTest {
    private static final ObjectMapper MAPPER = JacksonMapper.ofJson();

    // Modern payloads serialize as `assetEmits` and never write the legacy `assets` key.
    @Test
    void shouldSerializeAsAssetEmitsAndNotLegacyAssets() throws Exception {
        TaskRun modern = TaskRun.builder()
            .tenantId("main").id("tr1").executionId("ex1").flowId("f").taskId("t")
            .state(new State())
            .assetEmits(
                List.of(
                    new AssetsInOut(
                        List.of(new AssetIdentifier("main", "asset_a", "org.flow.plugin.ee.assets.Table")),
                        List.of()
                    )
                )
            )
            .build();

        String json = MAPPER.writeValueAsString(modern);
        assertThat(json).contains("assetEmits");
        assertThat(json).doesNotContain("\"assets\"");

        TaskRun roundTrip = MAPPER.readValue(json, TaskRun.class);
        assertThat(roundTrip.getAssetEmits()).hasSize(1);
        assertThat(roundTrip.getAssetEmits().getFirst().getInputs().getFirst().id()).isEqualTo("asset_a");
    }

    @Test
    void onRunningResendNoAttempts() {
        TaskRun taskRun = TaskRun.builder()
            .state(new State())
            .build()
            .onRunningResend();

        assertThat(taskRun.getAttempts().size()).isEqualTo(1);
        assertThat(taskRun.getAttempts().getFirst().getState().getHistories().getFirst()).isEqualTo(taskRun.getState().getHistories().getFirst());
        assertThat(taskRun.getAttempts().getFirst().getState().getCurrent()).isEqualTo(State.Type.RESUBMITTED);
    }

    @Test
    void onRunningResendRunning() {
        TaskRun taskRun = TaskRun.builder()
            .state(new State())
            .attempts(
                Collections.singletonList(
                    TaskRunAttempt.builder()
                        .state(new State().withState(State.Type.RUNNING))
                        .build()
                )
            )
            .build()
            .onRunningResend();

        assertThat(taskRun.getAttempts().size()).isEqualTo(1);
        assertThat(taskRun.getAttempts().getFirst().getState().getHistories().getFirst()).isNotEqualTo(taskRun.getState().getHistories().getFirst());
        assertThat(taskRun.getAttempts().getFirst().getState().getCurrent()).isEqualTo(State.Type.RESUBMITTED);
    }

    @Test
    void onRunningResendTerminated() {
        TaskRun taskRun = TaskRun.builder()
            .state(new State())
            .attempts(
                Collections.singletonList(
                    TaskRunAttempt.builder()
                        .state(new State().withState(State.Type.SUCCESS))
                        .build()
                )
            )
            .build()
            .onRunningResend();

        assertThat(taskRun.getAttempts().size()).isEqualTo(2);
        assertThat(taskRun.getAttempts().get(1).getState().getHistories().getFirst()).isNotEqualTo(taskRun.getState().getHistories().getFirst());
        assertThat(taskRun.getAttempts().get(1).getState().getCurrent()).isEqualTo(State.Type.RESUBMITTED);
    }

}