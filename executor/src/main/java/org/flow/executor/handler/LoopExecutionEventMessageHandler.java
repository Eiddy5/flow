package org.flow.executor.handler;

import java.io.IOException;
import java.util.*;

import org.flow.core.utils.TruthUtils;
import org.apache.commons.lang3.tuple.Pair;

import org.flow.core.exceptions.FlowNotFoundException;
import org.flow.core.exceptions.InternalException;
import org.flow.core.killswitch.EvaluationType;
import org.flow.core.killswitch.KillSwitchService;
import org.flow.core.models.executions.*;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.models.tasks.Task;
import org.flow.core.queues.BroadcastQueueInterface;
import org.flow.core.queues.DispatchQueueInterface;
import org.flow.core.queues.QueueException;
import org.flow.core.runners.*;
import org.flow.core.services.ExecutionService;
import org.flow.core.services.TaskOutputService;
import org.flow.core.utils.ListUtils;
import org.flow.core.utils.MapUtils;
import org.flow.executor.*;
import org.flow.plugin.core.flow.Loop;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;

/**
 * Handles {@link LoopExecutionEvent} messages, propagating loop sub-execution state changes
 * (terminated or paused) to the parent execution.
 */
@Singleton
@Slf4j
public class LoopExecutionEventMessageHandler implements ExecutorMessageHandler<LoopExecutionEvent> {
    private final ExecutorService executorService;
    private final ExecutionService executionService;
    private final TaskOutputService taskOutputService;
    private final ExecutionStateStore executionStateStore;
    private final RunContextFactory runContextFactory;
    private final FlowMetaStoreInterface flowMetaStore;
    private final DispatchQueueInterface<Execution> executionQueue;
    private final BroadcastQueueInterface<FollowExecutionEvent> followExecutionEventQueue;
    private final KillSwitchService killSwitchService;
    private final RunContextLoggerFactory runContextLoggerFactory;

    @Inject
    public LoopExecutionEventMessageHandler(
        ExecutorService executorService,
        ExecutionService executionService,
        TaskOutputService taskOutputService,
        ExecutionStateStore executionStateStore,
        RunContextFactory runContextFactory,
        FlowMetaStoreInterface flowMetaStore,
        DispatchQueueInterface<Execution> executionQueue,
        BroadcastQueueInterface<FollowExecutionEvent> followExecutionEventQueue,
        KillSwitchService killSwitchService,
        RunContextLoggerFactory runContextLoggerFactory) {
        this.executorService = executorService;
        this.executionService = executionService;
        this.taskOutputService = taskOutputService;
        this.executionStateStore = executionStateStore;
        this.runContextFactory = runContextFactory;
        this.flowMetaStore = flowMetaStore;
        this.executionQueue = executionQueue;
        this.followExecutionEventQueue = followExecutionEventQueue;
        this.killSwitchService = killSwitchService;
        this.runContextLoggerFactory = runContextLoggerFactory;
    }

    @Override
    public Optional<ExecutorContext> handle(LoopExecutionEvent message) {
        if (killSwitchService.evaluate(message.executionId()) != EvaluationType.PASS) {
            log.warn("Ignoring loop execution event for sub-execution {} as there is a kill switch on it", message.executionId());
            return Optional.empty();
        }
        if (killSwitchService.evaluate(message.loopRun().parent().getId()) != EvaluationType.PASS) {
            log.warn("Ignoring loop execution event for parent execution {} as there is a kill switch on it", message.loopRun().parent().getId());
            return Optional.empty();
        }

        if (log.isDebugEnabled()) {
            executorService.log(log, true, message);
        }

        if (message.state().isPaused()) {
            return handlePaused(message);
        }
        if (message.state() == State.Type.RESTARTED) {
            return handleRestarted(message);
        }
        return handleTerminated(message);
    }

    private Optional<ExecutorContext> handleTerminated(LoopExecutionEvent message) {
        return executionStateStore.lock(message.loopRun().parent().getId(), execution ->
        {
            try {
                final FlowWithSource flow = flowMetaStore.findByExecutionForRuntime(execution).orElseThrow(() -> new FlowNotFoundException(execution));
                ExecutorContext executor = new ExecutorContext(execution, flow);
                TaskRun parentTaskRun = execution.findTaskRunByTaskRunId(message.loopRun().taskRunId());
                Loop loop = (Loop) executor.getFlow().findTaskByTaskId(message.loopRun().taskId());

                // record this iteration's terminal state before deciding whether to keep looping
                Map<String, Object> outputs = taskOutputService.getOutputs(parentTaskRun);
                int iterationCount = (Integer) outputs.get(Loop.ITERATION_COUNT_OUTPUT);
                int runningIteration = (Integer) outputs.get(Loop.RUNNING_ITERATIONS_OUTPUT) - 1;
                @SuppressWarnings("unchecked")
                Map<String, Integer> terminatedByState = outputs.containsKey(Loop.TERMINATED_ITERATIONS_OUTPUT)
                    ? (Map<String, Integer>) outputs.get(Loop.TERMINATED_ITERATIONS_OUTPUT)
                    : HashMap.newHashMap(6);
                terminatedByState.merge(message.state().name(), 1, Integer::sum);
                int terminatedIteration = terminatedByState.values().stream().mapToInt(Integer::intValue).sum();
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> taskOutputs = outputs.containsKey(Loop.OUTPUTS_OUTPUT) ? (List<Map<String, Object>>) outputs.get(Loop.OUTPUTS_OUTPUT) : new ArrayList<>();
                if (!MapUtils.isEmpty(message.outputs())) {
                    taskOutputs.add(buildIterationOutput(message));
                }

                if (loop.getTransmitFailed() && message.state().isTerminatedInError()) {
                    // the failure happened inside an isolated loop sub-execution: log inside the parent exec
                    computeOutputs(parentTaskRun, taskOutputs, iterationCount, runningIteration, terminatedByState, null);
                    logLoopIterationFailure(parentTaskRun, loop, executor, message);
                    // immediately terminate the loop
                    return terminateLoop(parentTaskRun, loop, executor, message.state());
                } else if (execution.getState().getCurrent() == State.Type.KILLING) {
                    // 父执行正在终止时不再启动新的循环迭代，待所有在途迭代结束后收敛为 KILLED
                    computeOutputs(parentTaskRun, taskOutputs, iterationCount, runningIteration, terminatedByState, null);
                    if (runningIteration <= 0) {
                        return terminateLoop(parentTaskRun, loop, executor, State.Type.KILLED);
                    }
                    followExecutionEventQueue.emit(new FollowExecutionEvent(execution, ExecutionEventType.UPDATED));
                    return null;
                } else {
                    // Check the next iteration index
                    int nextIndex = runningIteration + terminatedIteration;
                    if (nextIndex < iterationCount) {
                        RunContext runContext = runContextFactory.of(executor.getFlow(), loop, executor.getExecution(), parentTaskRun);

                        // decide if we should continue to iterate or not
                        if (loop.getBreakWhen() != null) {
                            Map<String, Object> iterationVariables = Map.of(
                                "item", RunVariables.of(message.loopRun()),
                                "iteration", Map.of(
                                    "executionId", message.executionId(),
                                    "state", message.state(),
                                    "outputs", MapUtils.emptyOnNull(message.outputs())
                                    )
                            );
                            boolean shouldBreak = runContext.render(loop.getBreakWhen()).skipCache().as(String.class, iterationVariables).map(s -> TruthUtils.isTruthy(s)).orElse(false);
                            if (shouldBreak) {
                                // update the outputs with SKIPPED iterations
                                terminatedByState.put(State.Type.SKIPPED.name(), iterationCount - nextIndex);
                                computeOutputs(parentTaskRun, taskOutputs, iterationCount, runningIteration, terminatedByState, null);
                                var state = loop.getTransmitFailed() && message.state().isTerminatedInError() ? message.state() : State.Type.SUCCESS;
                                return terminateLoop(parentTaskRun, loop, executor, state);
                            }
                        }

                        if (outputs.containsKey(Loop.NEXT_OFFSET_OUTPUT)) {
                            // URI mode: seek to stored offset and read the next value
                            long nextOffset = ((Number) outputs.get(Loop.NEXT_OFFSET_OUTPUT)).longValue();
                            String valuesUri = FlowableUtils.resolveLoopValuesUri(runContext, loop.getValues())
                                .orElseThrow(() -> new InternalException("Loop has a nextOffset output but values did not resolve to a URI"));
                            var valuesAndOffset = FlowableUtils.readLoopValuesFromUri(runContext, valuesUri, nextOffset, 1);
                            if (valuesAndOffset.getLeft().isEmpty()) {
                                throw new InternalException(
                                    "Loop 'values' has no value left at offset %d for iteration %d; the underlying source likely changed between iterations.".formatted(nextOffset, nextIndex)
                                );
                            }
                            String value = valuesAndOffset.getLeft().getFirst();
                            computeOutputs(parentTaskRun, taskOutputs, iterationCount, runningIteration + 1, terminatedByState, valuesAndOffset.getRight());
                            var loopExecution = executor.getExecution().loopExecution(parentTaskRun, nextIndex, null, value);
                            executionQueue.emit(loopExecution);
                        } else {
                            // Non-URI mode: resolve all values in memory and pick by index
                            computeOutputs(parentTaskRun, taskOutputs, iterationCount, runningIteration + 1, terminatedByState, null);
                            var either = FlowableUtils.resolveValues(runContext, loop.getValues());
                            if (either.isLeft()) {
                                List<String> values = either.getLeft();
                                if (nextIndex >= values.size()) {
                                    throw new InternalException(
                                        "Loop 'values' resolved to %d element(s), but iteration %d was expected; the underlying source likely changed between iterations."
                                            .formatted(values.size(), nextIndex)
                                    );
                                }
                                String value = values.get(nextIndex);
                                var loopExecution = executor.getExecution().loopExecution(parentTaskRun, nextIndex, null, value);
                                executionQueue.emit(loopExecution);
                            } else {
                                List<Pair<String, String>> values = either.getRight();
                                if (nextIndex >= values.size()) {
                                    throw new InternalException(
                                        "Loop 'values' resolved to %d element(s), but iteration %d was expected; the underlying source likely changed between iterations."
                                            .formatted(values.size(), nextIndex)
                                    );
                                }
                                Pair<String, String> value = values.get(nextIndex);
                                var loopExecution = executor.getExecution().loopExecution(parentTaskRun, nextIndex, value.getKey(), value.getValue());
                                executionQueue.emit(loopExecution);
                            }
                        }

                        // we don't update the execution itself as the loop is still running, but we send a follow execution event to update the UI
                        followExecutionEventQueue.emit(new FollowExecutionEvent(execution, ExecutionEventType.UPDATED));
                        return null;
                    } else {
                        // All iterations have been started — save the decremented counts and either
                        // terminate (if all are done) or wait for the remaining in-flight ones.
                        computeOutputs(parentTaskRun, taskOutputs, iterationCount, runningIteration, terminatedByState, null);
                        if (terminatedIteration == iterationCount) {
                            // All iterations have completed — end the loop with success.
                            return terminateLoop(parentTaskRun, loop, executor, State.Type.SUCCESS);
                        } else {
                            // Some iterations are still running — wait for them.
                            // we don't update the execution itself as the loop is still running, but we send a follow execution event to update the UI
                            followExecutionEventQueue.emit(new FollowExecutionEvent(execution, ExecutionEventType.UPDATED));
                            return null;
                        }
                    }
                }
            } catch (FlowNotFoundException e) {
                // avoid infinite loop for FlowNotFoundException
                if (!execution.getState().getCurrent().isFailed()) {
                    return executorService.handleFailedExecutionFromExecutor(new ExecutorContext(execution), e);
                }

                return null;
            } catch (InternalException | QueueException | IOException e) {
                return executorService.handleFailedExecutionFromExecutor(new ExecutorContext(execution), e);
            }
        });
    }

    /**
     * 处理来自循环子执行的暂停事件，将对应的父 {@link Loop} 任务置为 {@link State.Type#PAUSED}；
     * 若父执行已进入 {@link State.Type#KILLING} 或终态则忽略该事件，避免覆盖终止状态。
     *
     * @param message 循环暂停事件，不能为 {@code null}
     * @return 更新后的执行上下文；被忽略时返回空 {@link Optional}
     */
    private Optional<ExecutorContext> handlePaused(LoopExecutionEvent message) {
        return executionStateStore.lock(message.loopRun().parent().getId(), execution ->
        {
            if (execution.getState().getCurrent() == State.Type.KILLING || execution.getState().isTerminated()) {
                return null;
            }
            try {
                ExecutorContext executor = new ExecutorContext(execution);
                // throws InternalException if not found — treated as a hard failure below
                TaskRun loopTaskRun = execution.findTaskRunByTaskRunId(message.loopRun().taskRunId());

                Execution pausedExecution = executionService.pauseFlowable(execution, loopTaskRun);

                return executor.withExecution(pausedExecution, "pausedLoopIteration");
            } catch (InternalException e) {
                return executorService.handleFailedExecutionFromExecutor(new ExecutorContext(execution), e);
            }
        });
    }

    /**
     * 处理来自循环子执行的恢复事件，将对应的父 {@link Loop} 任务切回 {@link State.Type#RUNNING}；
     * 若父执行已进入 {@link State.Type#KILLING} 或终态则直接忽略，避免将终止中的父执行误判为失败。
     *
     * @param message 循环恢复事件，不能为 {@code null}
     * @return 更新后的执行上下文；被忽略时返回空 {@link Optional}
     */
    private Optional<ExecutorContext> handleRestarted(LoopExecutionEvent message) {
        return executionStateStore.lock(message.loopRun().parent().getId(), execution ->
        {
            if (execution.getState().getCurrent() == State.Type.KILLING || execution.getState().isTerminated()) {
                return null;
            }

            try {
                ExecutorContext executor = new ExecutorContext(execution);
                // throws InternalException if not found — treated as a hard failure below
                TaskRun loopTaskRun = execution.findTaskRunByTaskRunId(message.loopRun().taskRunId());
                if (!execution.getState().isPaused() && !loopTaskRun.getState().isPaused()) {
                    return executorService.handleFailedExecutionFromExecutor(executor, new IllegalArgumentException("The execution should be paused."));
                }

                Execution resumedExecution = executionService.resumeFlowable(execution, loopTaskRun);

                return executor.withExecution(resumedExecution, "resumedLoopIteration");
            } catch (InternalException e) {
                return executorService.handleFailedExecutionFromExecutor(new ExecutorContext(execution), e);
            }
        });
    }

    private void logLoopIterationFailure(TaskRun parentTaskRun, Loop loop, ExecutorContext executor, LoopExecutionEvent message) {
        RunContextLogger runContextLogger = runContextLoggerFactory.create(parentTaskRun, loop, executor.getExecution().getKind());
        runContextLogger.logger().error(
            "Loop iteration {} ended in {} in sub-execution [[link execution=\"{}\" flowId=\"{}\"]], check that execution's logs for details",
            message.loopRun().index(),
            message.state(),
            message.executionId(),
            executor.getExecution().getFlowId()
        );
    }

    private Map<String, Object> buildIterationOutput(LoopExecutionEvent message) {
        Map<String, Object> item = HashMap.newHashMap(3);
        item.put("value", message.loopRun().value());
        item.put("iteration", message.loopRun().index());
        if (message.loopRun().key() != null) {
            item.put("key", message.loopRun().key());
        }
        return Map.of(
            "item", item,
            "outputs", message.outputs()
        );
    }

    private void computeOutputs(TaskRun parentTaskRun, List<Map<String, Object>> taskOutputs, Integer iterationCount, Integer runningIteration, Map<String, Integer> terminatedByState,
        Long offset)
        throws InternalException {
        Map<String, Object> outputs = taskOutputService.getOutputs(parentTaskRun);
        outputs.put(Loop.ITERATION_COUNT_OUTPUT, iterationCount);
        outputs.put(Loop.RUNNING_ITERATIONS_OUTPUT, runningIteration);
        outputs.put(Loop.TERMINATED_ITERATIONS_OUTPUT, terminatedByState);
        if (offset != null) {
            outputs.put(Loop.NEXT_OFFSET_OUTPUT, offset);
        }
        if (!ListUtils.isEmpty(taskOutputs)) {
            outputs.put(Loop.OUTPUTS_OUTPUT, taskOutputs);
        }
        taskOutputService.saveOutputs(parentTaskRun, outputs);
    }

    /**
     * 结束父 {@link Loop} 任务及其当前尝试：失败态按容错配置折算，{@link State.Type#KILLED} 与
     * {@link State.Type#CANCELLED} 如实保留，其余按 {@link State.Type#SUCCESS} 收敛。
     *
     * @param parentTaskRun 父 {@link Loop} 任务运行记录，不能为 {@code null}
     * @param task 对应的 {@link Loop} 任务定义，不能为 {@code null}
     * @param executor 当前执行上下文，不能为 {@code null}
     * @param state 触发结束的子执行终态，不能为 {@code null}
     * @return 更新后的执行上下文
     * @throws InternalException 合并任务终态结果失败时抛出
     */
    private ExecutorContext terminateLoop(TaskRun parentTaskRun, Task task, final ExecutorContext executor, State.Type state) throws InternalException {
        State.Type finalState = switch (state) {
            case FAILED -> stateFailure(task);
            case KILLED, CANCELLED -> state;
            default -> State.Type.SUCCESS;
        };
        // as loops can run concurrently, the state might already be set by another task run
        TaskRun newTaskRun = parentTaskRun.getState().getCurrent() == finalState ? parentTaskRun : parentTaskRun.withStateAndAttempt(finalState);

        WorkerTaskResult workerTaskResult = new WorkerTaskResult(newTaskRun);
        executorService.addWorkerTaskResult(executor, () -> executor.getFlow(), workerTaskResult);
        return executor;
    }

    private State.Type stateFailure(Task task) {
        return task.isAllowFailure() ? (task.isAllowWarning() ? State.Type.SUCCESS : State.Type.WARNING) : State.Type.FAILED;
    }
}
