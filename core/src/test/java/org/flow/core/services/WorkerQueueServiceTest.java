package org.flow.core.services;

import java.util.Collections;

import org.junit.jupiter.api.Test;

import org.flow.core.exceptions.NoMatchingWorkerQueueException;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.Flow;
import org.flow.core.models.flows.FlowInterface;
import org.flow.core.runners.WorkerTask;
import org.flow.core.runners.WorkerTrigger;
import org.flow.core.runners.WorkerTriggerData;
import org.flow.plugin.core.debug.Return;
import org.flow.plugin.core.execution.PurgeExecutions;
import org.flow.plugin.core.trigger.Schedule;

import static org.assertj.core.api.Assertions.assertThat;

class WorkerQueueServiceTest {

    private final WorkerQueueService service = new WorkerQueueService.Default();

    @Test
    void shouldRoutePurgeTaskToDefaultQueueByDefault() throws NoMatchingWorkerQueueException {
        WorkerTask workerTask = WorkerTask.builder()
            .task(PurgeExecutions.builder().id("purge").type(PurgeExecutions.class.getName()).build())
            .taskRun(TaskRun.builder().build())
            .build();

        assertThat(service.resolveWorkerQueueForJob(buildFlow(), workerTask)).isEmpty();
    }

    @Test
    void shouldDelegateToDoResolveWhenWorkerJobIsRegularTask() throws NoMatchingWorkerQueueException {
        WorkerTask workerTask = WorkerTask.builder()
            .task(Return.builder().id("return").build())
            .taskRun(TaskRun.builder().build())
            .build();

        assertThat(service.resolveWorkerQueueForJob(buildFlow(), workerTask)).isEmpty();
    }

    @Test
    void shouldDelegateToDoResolveWhenWorkerJobIsTrigger() throws NoMatchingWorkerQueueException {
        WorkerTrigger workerTrigger = WorkerTrigger.builder()
            .trigger(Schedule.builder().id("trigger").build())
            .data(
                new WorkerTriggerData(
                    "tenant", "flow", null, null, null, null,
                    Collections.emptyMap(), null, Collections.emptyMap()
                )
            )
            .build();

        assertThat(service.resolveWorkerQueueForJob(buildFlow(), workerTrigger)).isEmpty();
    }

    private FlowInterface buildFlow() {
        return Flow.builder()
            .id("flow")
            .tenantId("tenant")
            .build();
    }
}
