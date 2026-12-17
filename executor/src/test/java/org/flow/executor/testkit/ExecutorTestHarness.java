package org.flow.executor.testkit;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.Map;
import java.util.Optional;

import org.mockito.Mockito;

import org.flow.core.assets.AssetService;
import org.flow.core.async.AsyncOperationService;
import org.flow.core.async.AsyncOperationsConfiguration;
import org.flow.core.contexts.FlowContext;
import org.flow.core.encryption.EncryptionConfig;
import org.flow.core.executor.WorkerJobRunningStateStore;
import org.flow.core.executor.command.ExecutionCommand;
import org.flow.core.killswitch.EvaluationType;
import org.flow.core.killswitch.KillSwitchService;
import org.flow.core.metrics.MetricConfig;
import org.flow.core.metrics.MetricRegistry;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.ExecutionKilled;
import org.flow.core.models.executions.LogEntry;
import org.flow.core.models.executions.LoopExecutionEvent;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.models.triggers.multipleflows.MultipleConditionStateStore;
import org.flow.core.models.validations.ModelValidator;
import org.flow.core.queues.event.Event;
import org.flow.core.repositories.ExecutionRepositoryInterface;
import org.flow.core.repositories.LogDataStoreInterface;
import org.flow.core.runners.DisabledReusableInputsExpander;
import org.flow.core.runners.ExecutionEvent;
import org.flow.core.runners.ExecutionEventType;
import org.flow.core.runners.FlowInputOutput;
import org.flow.core.runners.FollowExecutionEvent;
import org.flow.core.runners.LocalPathFactory;
import org.flow.core.runners.MultipleConditionEvent;
import org.flow.core.runners.PausedTaskNotifier;
import org.flow.core.runners.RunContextInitializer;
import org.flow.core.runners.RunContextLoggerFactory;
import org.flow.core.runners.SubflowExecutionEnd;
import org.flow.core.runners.SubflowExecutionResult;
import org.flow.core.runners.VariableRenderer;
import org.flow.core.runners.WorkerJobEvent;
import org.flow.core.runners.WorkerTask;
import org.flow.core.runners.WorkerTaskResult;
import org.flow.core.runners.configuration.ExecutionDepthConfiguration;
import org.flow.core.runners.configuration.LocalFilesConfiguration;
import org.flow.core.runners.configuration.LoggingConfiguration;
import org.flow.core.runners.configuration.VariableConfiguration;
import org.flow.core.runners.pebble.PebbleEngineFactory;
import org.flow.core.scheduler.queue.TriggerEventQueue;
import org.flow.core.server.ServiceStateChangeEvent;
import org.flow.core.services.AsyncOperationWaiter;
import org.flow.core.services.ExecutionOutputService;
import org.flow.core.services.ExecutionService;
import org.flow.core.services.FlowParsingService;
import org.flow.core.services.MaintenanceService;
import org.flow.core.services.QuotaService;
import org.flow.core.services.TaskOutputService;
import org.flow.core.services.WorkerQueueService;
import org.flow.core.services.configuration.ExecutionOutputConfiguration;
import org.flow.core.services.configuration.TaskOutputConfiguration;
import org.flow.core.storages.StorageInterface;
import org.flow.core.trace.TracerFactory;
import org.flow.core.utils.ExecutorsUtils;
import org.flow.executor.DefaultExecutor;
import org.flow.executor.ExecutionDelayProcessor;
import org.flow.executor.ExecutorContext;
import org.flow.executor.ExecutorCore;
import org.flow.executor.ExecutorService;
import org.flow.executor.FlowTriggerService;
import org.flow.executor.KillSwitchActionService;
import org.flow.executor.configuration.ExecutorConfiguration;
import org.flow.executor.handler.ExecutionCommandMessageHandler;
import org.flow.executor.handler.ExecutionEventMessageHandler;
import org.flow.executor.handler.ExecutionKilledExecutionMessageHandler;
import org.flow.executor.handler.LoopExecutionEventMessageHandler;
import org.flow.executor.handler.MultipleConditionEventMessageHandler;
import org.flow.executor.handler.SubflowExecutionEndMessageHandler;
import org.flow.executor.handler.SubflowExecutionResultMessageHandler;
import org.flow.executor.handler.WorkerTaskResultListener;
import org.flow.executor.handler.WorkerTaskResultMessageHandler;

import com.google.common.util.concurrent.MoreExecutors;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.event.ApplicationEventPublisher;
import jakarta.validation.Validator;

/**
 * Composition root for executor unit tests: the real {@link ExecutorService}, message handlers,
 * processors and {@link DefaultExecutor} wired over in-memory fakes — no Micronaut context, no
 * database, no threads. Collaborators without executor logic ({@link KillSwitchService},
 * {@link QuotaService}, {@link AsyncOperationService}, {@link FlowTriggerService},
 * {@link KillSwitchActionService}) are Mockito mocks exposed for per-test stubbing.
 */
public final class ExecutorTestHarness {
    private static final int MAX_STEPS = 500;
    private static final int MAX_CYCLES = 100;

    // real production objects
    private final ExecutorService executorService;
    private final ExecutionEventMessageHandler executionEventMessageHandler;
    private final ExecutionCommandMessageHandler executionCommandMessageHandler;
    private final WorkerTaskResultMessageHandler workerTaskResultMessageHandler;
    private final ExecutionKilledExecutionMessageHandler executionKilledExecutionMessageHandler;
    private final SubflowExecutionResultMessageHandler subflowExecutionResultMessageHandler;
    private final SubflowExecutionEndMessageHandler subflowExecutionEndMessageHandler;
    private final LoopExecutionEventMessageHandler loopExecutionEventMessageHandler;
    private final MultipleConditionEventMessageHandler multipleConditionEventMessageHandler;
    private final ExecutionDelayProcessor executionDelayProcessor;
    private final List<Runnable> loops = new ArrayList<>();
    private final List<Trace.Emission> journal = new ArrayList<>();
    private int workerJobsAnswered = 0;

    // in-memory fakes
    private final InMemoryFlowMetaStore flowMetaStore;
    private final InMemoryExecutionStateStore executionStateStore;
    private final InMemoryExecutionDelayStateStore executionDelayStateStore;
    private final InMemoryTaskOutputRepository taskOutputRepository;
    private final InMemoryExecutionOutputRepository executionOutputRepository;
    private final ExecutionOutputService executionOutputService;
    private final RecordingBroadcastQueue<ExecutionKilled> killQueue;
    private final RecordingDispatchQueue<LoopExecutionEvent> loopExecutionEventQueue;
    private final RecordingKeyedDispatchQueue<WorkerJobEvent> workerJobEventQueue;
    private final RecordingDispatchQueue<SubflowExecutionResult> subflowExecutionResultQueue;
    private final RecordingDispatchQueue<Execution> executionQueue;
    private final RecordingBroadcastQueue<FollowExecutionEvent> followExecutionEventQueue;
    private final RecordingDispatchQueue<ExecutionCommand> executionCommandQueue;
    private final RecordingDispatchQueue<ExecutionEvent> executionEventQueue;
    private final RecordingDispatchQueue<WorkerTaskResult> workerTaskResultQueue;
    private final RecordingDispatchQueue<SubflowExecutionEnd> subflowExecutionEndQueue;
    private final RecordingDispatchQueue<MultipleConditionEvent> multipleConditionEventQueue;
    private final List<RecordingQueue<?>> queues;
    private final RecordingLogEntryEmitter logEmitter;

    // mocks exposed for per-test stubbing
    private final KillSwitchService killSwitchService;
    private final KillSwitchActionService killSwitchActionService;
    private final WorkerTaskResultListener workerTaskResultListener;
    private final WorkerJobRunningStateStore workerJobRunningStateStore;
    private final QuotaService quotaService;
    private final AsyncOperationService asyncOperationService;
    private final FlowTriggerService flowTriggerService;
    private final MultipleConditionStateStore multipleConditionStateStore;
    private final ExecutionService executionService;
    private final PausedTaskNotifier pausedTaskNotifier;
    private final KitRunContextFactory runContextFactory;
    private final MutableClock clock;

    public static ExecutorTestHarness create() {
        return new ExecutorTestHarness();
    }

    /** 装配同步执行器测试环境；原生执行服务使用流程服务与基础设施测试替身。 */
    private ExecutorTestHarness() {
        this.clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        this.flowMetaStore = new InMemoryFlowMetaStore();
        this.executionStateStore = new InMemoryExecutionStateStore();
        this.executionDelayStateStore = new InMemoryExecutionDelayStateStore();
        this.taskOutputRepository = new InMemoryTaskOutputRepository();
        this.executionOutputRepository = new InMemoryExecutionOutputRepository();
        this.killQueue = new RecordingBroadcastQueue<>("kill", journal);
        this.loopExecutionEventQueue = new RecordingDispatchQueue<>("loopExecutionEvent", journal);
        this.workerJobEventQueue = new RecordingKeyedDispatchQueue<>("workerJobEvent", journal);
        this.subflowExecutionResultQueue = new RecordingDispatchQueue<>("subflowExecutionResult", journal);
        this.executionQueue = new RecordingDispatchQueue<>("execution", journal);
        this.followExecutionEventQueue = new RecordingBroadcastQueue<>("followExecutionEvent", journal);
        this.executionCommandQueue = new RecordingDispatchQueue<>("executionCommand", journal);
        this.executionEventQueue = new RecordingDispatchQueue<>("executionEvent", journal);
        this.workerTaskResultQueue = new RecordingDispatchQueue<>("workerTaskResult", journal);
        this.subflowExecutionEndQueue = new RecordingDispatchQueue<>("subflowExecutionEnd", journal);
        this.multipleConditionEventQueue = new RecordingDispatchQueue<>("multipleConditionEvent", journal);
        TriggerEventQueue triggerEventQueue = Mockito.mock(TriggerEventQueue.class);
        Mockito.doAnswer(invocation -> journal.add(new Trace.Emission(journal.size(), "triggerEvent", invocation.getArgument(0)))).when(triggerEventQueue).send(Mockito.any());
        this.queues = List.of(
            executionQueue, executionEventQueue, workerTaskResultQueue, executionCommandQueue, subflowExecutionResultQueue,
            subflowExecutionEndQueue, multipleConditionEventQueue, loopExecutionEventQueue, killQueue
        );
        this.logEmitter = new RecordingLogEntryEmitter();

        MetricRegistry metricRegistry = new MetricRegistry(new SimpleMeterRegistry(), new MetricConfig(null, null, null, Map.of()));
        RunContextLoggerFactory runContextLoggerFactory = new RunContextLoggerFactory(logEmitter, new LoggingConfiguration(null));
        TaskOutputService taskOutputService = new TaskOutputService(
            taskOutputRepository,
            Mockito.mock(StorageInterface.class),
            new TaskOutputConfiguration(-1)
        );
        this.executionOutputService = new ExecutionOutputService(
            executionOutputRepository,
            Mockito.mock(StorageInterface.class),
            new ExecutionOutputConfiguration(-1)
        );
        // Real Pebble engine without Micronaut: the mocked ApplicationContext returns no Extension
        // beans, so only Pebble built-ins are available (same pattern as RunVariablesTest).
        VariableConfiguration variableConfiguration = new VariableConfiguration();
        VariableRenderer renderer = new VariableRenderer(
            new PebbleEngineFactory(Mockito.mock(ApplicationContext.class), variableConfiguration, new SimpleMeterRegistry()),
            variableConfiguration
        );
        TracerFactory tracerFactory = Mockito.mock(
            TracerFactory.class,
            invocation -> "getTracer".equals(invocation.getMethod().getName()) ? new PassthroughTracer() : Mockito.RETURNS_DEFAULTS.answer(invocation)
        );
        // Task-bean validation after Property rendering is a no-op in the unit lane: a Mockito
        // Validator returns no violations (empty-set default), so RunContextProperty#as never NPEs.
        Validator validator = Mockito.mock(Validator.class);
        ModelValidator modelValidator = Mockito.mock(ModelValidator.class);
        Mockito.when(modelValidator.getValidator()).thenReturn(validator);
        // DefaultRunContext.services(), validate() and inputAndOutput() resolve beans through the
        // run context's ApplicationContext; this mocked locator answers only those lookups
        // (Optional-returning methods like getProperty/findBean fall back to Mockito's empty
        // defaults, so Services.isWorker resolves to false and additionalService() stays allowed).
        KitRunContextFactory[] runContextFactoryRef = new KitRunContextFactory[1];
        FlowInputOutput flowInputOutput = new FlowInputOutput(
            Mockito.mock(StorageInterface.class),
            () -> runContextFactoryRef[0],
            new EncryptionConfig(null),
            new DisabledReusableInputsExpander(),
            new LocalPathFactory(new LocalFilesConfiguration(List.of(), false, false))
        );
        ApplicationContext runContextBeanLocator = Mockito.mock(ApplicationContext.class, invocation ->
        {
            if ("getBean".equals(invocation.getMethod().getName()) && invocation.getArguments().length == 1) {
                Object beanType = invocation.getArgument(0);
                if (TracerFactory.class.equals(beanType)) {
                    return tracerFactory;
                }
                if (FlowInputOutput.class.equals(beanType)) {
                    return flowInputOutput;
                }
                if (ExecutionDepthConfiguration.class.equals(beanType)) {
                    return new ExecutionDepthConfiguration(100);
                }
                if (ModelValidator.class.equals(beanType)) {
                    return modelValidator;
                }
                if (Validator.class.equals(beanType)) {
                    return validator;
                }
            }
            return Mockito.RETURNS_DEFAULTS.answer(invocation);
        });
        this.runContextFactory = new KitRunContextFactory(renderer, runContextLoggerFactory, metricRegistry, taskOutputService, runContextBeanLocator);
        runContextFactoryRef[0] = runContextFactory;
        WorkerQueueService workerQueueService = new WorkerQueueService.Default();

        var executionRepository = Mockito.mock(ExecutionRepositoryInterface.class);
        Mockito.when(executionRepository.findById(Mockito.anyString(), Mockito.anyString())).thenAnswer(invocation -> {
            String tenantId = invocation.getArgument(0);
            String executionId = invocation.getArgument(1);
            return Optional.ofNullable(executionStateStore.findByIdWithoutAcl(executionId))
                .filter(execution -> tenantId.equals(execution.getTenantId()));
        });
        Mockito.when(executionRepository.findAllByTriggerExecutionId(Mockito.any(), Mockito.anyString()))
            .thenAnswer(invocation -> {
                String tenantId = invocation.getArgument(0);
                String triggerExecutionId = invocation.getArgument(1);
                List<Execution> matched = executionStateStore.all().stream()
                    .filter(execution -> tenantId == null || tenantId.equals(execution.getTenantId()))
                    .filter(execution -> execution.getTrigger() != null
                        && execution.getTrigger().getVariables() != null
                        && triggerExecutionId.equals(execution.getTrigger().getVariables().get("executionId")))
                    .toList();
                return reactor.core.publisher.Flux.fromIterable(matched);
            });
        Mockito.when(executionRepository.findLoopSubExecutions(Mockito.any(), Mockito.anyString(), Mockito.any()))
            .thenAnswer(invocation -> {
                String tenantId = invocation.getArgument(0);
                String parentExecutionId = invocation.getArgument(1);
                String taskId = invocation.getArgument(2);
                return executionStateStore.all().stream()
                    .filter(execution -> tenantId == null || tenantId.equals(execution.getTenantId()))
                    .filter(execution -> execution.getKind() == org.flow.core.models.executions.ExecutionKind.LOOP
                        && parentExecutionId.equals(execution.getParentId())
                        && (taskId == null || (execution.getLoopRun() != null && taskId.equals(execution.getLoopRun().taskId()))))
                    .toList();
            });
        // a spy so tests can stub the methods that reach for other services while the rest stays real
        this.executionService = Mockito.spy(
            new ExecutionService(
                Mockito.mock(org.flow.core.services.FlowService.class),
                Mockito.mock(StorageInterface.class),
                executionRepository,
                Mockito.mock(LogDataStoreInterface.class),
                Mockito.mock(FlowInputOutput.class),
                Mockito.mock(ApplicationEventPublisher.class),
                Mockito.mock(FlowParsingService.class),
                taskOutputService,
                executionOutputService,
                executionCommandQueue,
                killQueue,
                loopExecutionEventQueue,
                Mockito.mock(AsyncOperationWaiter.class),
                Mockito.mock(AsyncOperationsConfiguration.class),
                Optional.empty()
            )
        );
        // every evaluate overload defaults to PASS; tests re-stub the overload they exercise
        this.killSwitchService = Mockito.mock(
            KillSwitchService.class,
            invocation -> "evaluate".equals(invocation.getMethod().getName()) ? EvaluationType.PASS : Mockito.RETURNS_DEFAULTS.answer(invocation)
        );
        this.killSwitchActionService = Mockito.mock(KillSwitchActionService.class);
        this.workerTaskResultListener = Mockito.mock(WorkerTaskResultListener.class);
        this.workerJobRunningStateStore = Mockito.mock(WorkerJobRunningStateStore.class);
        this.quotaService = Mockito.mock(QuotaService.class);
        this.asyncOperationService = Mockito.mock(AsyncOperationService.class);
        this.flowTriggerService = Mockito.mock(FlowTriggerService.class);
        this.multipleConditionStateStore = Mockito.mock(MultipleConditionStateStore.class);

        this.pausedTaskNotifier = Mockito.spy(new PausedTaskNotifier.NoopPausedTaskNotifier());
        this.executorService = new ExecutorService(
            runContextFactory,
            metricRegistry,
            flowMetaStore,
            executionService,
            workerQueueService,
            Optional.empty(),
            killQueue,
            loopExecutionEventQueue,
            runContextLoggerFactory,
            new AssetService.NoopAssetService(),
            Mockito.mock(RunContextInitializer.class),
            taskOutputService,
            executionOutputService,
            pausedTaskNotifier
        );

        this.executionEventMessageHandler = new ExecutionEventMessageHandler(
            executionStateStore,
            executionDelayStateStore,
            executorService,
            workerQueueService,
            quotaService,
            flowMetaStore,
            workerJobEventQueue,
            subflowExecutionResultQueue,
            executionQueue,
            runContextLoggerFactory,
            killSwitchService,
            killSwitchActionService,
            metricRegistry,
            tracerFactory,
            clock
        );
        this.executionCommandMessageHandler = new ExecutionCommandMessageHandler(
            executionService,
            executionStateStore,
            flowMetaStore,
            taskOutputService,
            executionOutputService,
            asyncOperationService,
            executionEventMessageHandler,
            killSwitchService,
            killSwitchActionService
        );
        this.workerTaskResultMessageHandler = new WorkerTaskResultMessageHandler(
            executionStateStore,
            executorService,
            flowMetaStore,
            killSwitchService,
            killSwitchActionService,
            List.of(workerTaskResultListener)
        );
        this.executionKilledExecutionMessageHandler = new ExecutionKilledExecutionMessageHandler(
            executorService,
            executionService,
            executionStateStore,
            metricRegistry,
            flowMetaStore,
            killQueue,
            asyncOperationService,
            killSwitchService
        );
        this.subflowExecutionResultMessageHandler = new SubflowExecutionResultMessageHandler(
            executorService,
            metricRegistry,
            executionService,
            executionStateStore,
            taskOutputService,
            killSwitchService
        );
        this.subflowExecutionEndMessageHandler = new SubflowExecutionEndMessageHandler(
            executorService,
            executionStateStore,
            flowMetaStore,
            runContextFactory,
            subflowExecutionResultQueue,
            killSwitchService
        );
        this.loopExecutionEventMessageHandler = new LoopExecutionEventMessageHandler(
            executorService,
            executionService,
            taskOutputService,
            executionStateStore,
            runContextFactory,
            flowMetaStore,
            executionQueue,
            followExecutionEventQueue,
            killSwitchService,
            runContextLoggerFactory
        );
        this.multipleConditionEventMessageHandler = new MultipleConditionEventMessageHandler(
            flowTriggerService,
            multipleConditionStateStore,
            executionCommandQueue
        );
        this.executionDelayProcessor = new ExecutionDelayProcessor(
            executionDelayStateStore,
            executionStateStore,
            flowMetaStore,
            executionService,
            executorService,
            metricRegistry,
            loopExecutionEventQueue
        );

        ExecutorCore executorCore = new ExecutorCore(
            executorService,
            executionService,
            flowTriggerService,
            flowMetaStore,
            executionStateStore,
            executionDelayProcessor,
            runContextFactory,
            killSwitchService,
            killSwitchActionService,
            metricRegistry,
            clock,
            executionQueue,
            executionEventQueue,
            followExecutionEventQueue,
            subflowExecutionEndQueue,
            multipleConditionEventQueue,
            loopExecutionEventQueue,
            triggerEventQueue,
            execution -> journal.add(new Trace.Emission(journal.size(), "executionTerminated", execution)),
            workerJobRunningStateStore,
            executionCommandMessageHandler,
            executionEventMessageHandler,
            workerTaskResultMessageHandler,
            executionKilledExecutionMessageHandler,
            subflowExecutionResultMessageHandler,
            subflowExecutionEndMessageHandler,
            multipleConditionEventMessageHandler,
            loopExecutionEventMessageHandler
        );

        // the production DefaultExecutor over same-thread pools and hand-ticked loops
        ScheduledExecutorService scheduledExecutorService = Mockito.mock(ScheduledExecutorService.class);
        Mockito.when(scheduledExecutorService.scheduleAtFixedRate(Mockito.any(), Mockito.anyLong(), Mockito.anyLong(), Mockito.any())).thenAnswer(invocation -> {
            loops.add(invocation.getArgument(0));
            return Mockito.mock(ScheduledFuture.class);
        });
        ExecutorsUtils executorsUtils = Mockito.mock(ExecutorsUtils.class);
        Mockito.when(executorsUtils.maxCachedThreadPool(Mockito.anyInt(), Mockito.anyString())).thenAnswer(invocation -> MoreExecutors.newDirectExecutorService());
        Mockito.when(executorsUtils.singleThreadScheduledExecutor(Mockito.anyString())).thenReturn(scheduledExecutorService);
        FlowContext flowContext = Mockito.mock(FlowContext.class);
        Mockito.when(flowContext.getAllocatedCpuCores()).thenReturn(1);
        @SuppressWarnings("unchecked")
        ApplicationEventPublisher<ServiceStateChangeEvent> eventPublisher = Mockito.mock(ApplicationEventPublisher.class);
        DefaultExecutor executor = new DefaultExecutor(
            eventPublisher,
            executorsUtils,
            clock,
            new ExecutorConfiguration(1),
            flowContext,
            executionQueue,
            executionCommandQueue,
            executionEventQueue,
            workerTaskResultQueue,
            killQueue,
            subflowExecutionResultQueue,
            subflowExecutionEndQueue,
            multipleConditionEventQueue,
            loopExecutionEventQueue,
            executorCore,
            new MaintenanceService.NoopMaintenanceService(),
            metricRegistry
        );
        executor.initMetrics();
        executor.run();
    }

    /**
     * Register a flow so the executor can resolve it (event handling, subflow lookups, restarts).
     */
    public ExecutorTestHarness registerFlow(FlowWithSource flow) {
        flowMetaStore.register(flow);
        return this;
    }

    /**
     * Run execution-event cycles until the executor asks for external work (worker tasks,
     * delays, subflow or loop executions), the execution reaches a terminal or paused state,
     * or nothing changes anymore. Returns the {@link ExecutorContext} of the last cycle.
     */
    public ExecutorContext process(FlowWithSource flow, Execution execution) {
        Execution current = execution;

        for (int i = 0; i < MAX_CYCLES; i++) {
            ExecutorContext context = cycle(flow, current);

            boolean asksForExternalWork = !context.getWorkerTasks().isEmpty()
                || !context.getExecutionDelays().isEmpty()
                || !context.getSubflowExecutions().isEmpty()
                || !context.getLoopExecutions().isEmpty()
                || context.getException() != null;
            boolean settled = context.getExecution().getState().getCurrent().isTerminated()
                || context.getExecution().getState().isPaused()
                || !context.isExecutionUpdated();

            if (asksForExternalWork || settled) {
                return context;
            }
            current = context.getExecution();
        }

        throw new IllegalStateException("Executor did not quiesce after " + MAX_CYCLES + " cycles — possible execution loop");
    }

    /**
     * Merge a {@link WorkerTaskResult} into the previous cycle's execution (mirroring
     * {@code WorkerTaskResultMessageHandler}) then run the follow-up execution-event cycles.
     */
    public ExecutorContext processResult(FlowWithSource flow, ExecutorContext previous, WorkerTaskResult result) throws Exception {
        Execution execution = previous.getExecution();
        if (!execution.hasTaskRunJoinable(result.getTaskRun())) {
            throw new IllegalStateException("WorkerTaskResult for taskrun " + result.getTaskRun().getId() + " is not joinable");
        }

        ExecutorContext merge = new ExecutorContext(execution, flow);
        executorService.addWorkerTaskResult(merge, () -> flow, result);

        return process(flow, merge.getExecution());
    }

    /**
     * One production message cycle: fresh context, {@code process()}, then {@code onNext()}.
     */
    private ExecutorContext cycle(FlowWithSource flow, Execution execution) {
        ExecutorContext context = new ExecutorContext(execution, flow);
        context = executorService.process(context);

        if (context.getNextCount() > 0) {
            context.withExecution(
                executorService.onNext(context.getExecution(), context.getNextCount()),
                "onNext"
            );
        }

        return context;
    }

    // --- the whole machine: the real DefaultExecutor, one delivery at a time

    /** Puts {@code message} on its queue and delivers it to the executor; returns what the executor emitted in return. */
    public List<Trace.Emission> step(Object message) {
        RecordingQueue<?> queue = enqueue(message);
        int from = journal.size();
        queue.deliverNext();
        return emittedSince(from);
    }

    /** Fires the execution-delay loop at {@code now}. */
    public List<Trace.Emission> tickExecutionDelays(Instant now) {
        clock.set(now);
        int from = journal.size();
        loops.getFirst().run();
        return emittedSince(from);
    }

    public Trace run(Execution execution, ScriptedWorker worker) {
        return run(List.of(execution), worker);
    }

    /**
     * Drains every queue the executor subscribed to, one delivery at a time in subscription order,
     * while {@code worker} answers each dispatched task. Stops when nothing is pending.
     */
    public Trace run(List<?> messages, ScriptedWorker worker) {
        messages.forEach(this::enqueue);
        List<Trace.Step> steps = new ArrayList<>();
        for (int i = 0; i < MAX_STEPS; i++) {
            answerWorkerJobs(worker);
            RecordingQueue<?> queue = queues.stream().filter(RecordingQueue::isSubscribed).filter(RecordingQueue::hasPending).findFirst().orElse(null);
            if (queue == null) {
                return new Trace(steps);
            }
            Object message = queue.peekPending();
            int from = journal.size();
            queue.deliverNext();
            steps.add(new Trace.Step(queue.queueName(), message, emittedSince(from)));
        }
        throw new IllegalStateException("Executor did not quiesce after " + MAX_STEPS + " deliveries — possible execution loop");
    }

    private List<Trace.Emission> emittedSince(int from) {
        return List.copyOf(journal.subList(from, journal.size()));
    }

    private void answerWorkerJobs(ScriptedWorker worker) {
        List<WorkerJobEvent> jobs = workerJobEventQueue.emittedMessages();
        for (; workerJobsAnswered < jobs.size(); workerJobsAnswered++) {
            workerTaskResultQueue.emit(worker.run((WorkerTask) jobs.get(workerJobsAnswered).job()));
        }
    }

    private RecordingQueue<?> enqueue(Object message) {
        return switch (message) {
            case Execution e -> put(executionQueue, e);
            case ExecutionEvent e -> put(executionEventQueue, e);
            case WorkerTaskResult r -> put(workerTaskResultQueue, r);
            case ExecutionKilled k -> put(killQueue, k);
            case SubflowExecutionResult r -> put(subflowExecutionResultQueue, r);
            case SubflowExecutionEnd e -> put(subflowExecutionEndQueue, e);
            case LoopExecutionEvent e -> put(loopExecutionEventQueue, e);
            case MultipleConditionEvent e -> put(multipleConditionEventQueue, e);
            case ExecutionCommand c -> put(executionCommandQueue, c);
            default -> throw new IllegalArgumentException("Not an executor message: " + message.getClass().getName());
        };
    }

    private static <T extends Event> RecordingQueue<T> put(RecordingQueue<T> queue, T message) {
        queue.emit(message);
        return queue;
    }

    // --- saga verbs

    /**
     * Creates and persists a fresh execution of {@code flow} and runs its CREATED event through the
     * real {@code ExecutionEventMessageHandler} — the exact path a webserver or scheduler submission takes.
     */
    public ExecutorContext start(FlowWithSource flow) {
        return handle(Executions.created(flow));
    }

    /**
     * Persists {@code execution} if the store does not know it yet and runs its CREATED event through
     * the real handler. Returns the cycle's decision.
     */
    public ExecutorContext handle(Execution execution) {
        if (executionStateStore.findByIdWithoutAcl(execution.getId()) == null) {
            executionStateStore.save(execution);
        }
        return executionEventMessageHandler.handle(new ExecutionEvent(execution, ExecutionEventType.CREATED)).orElseThrow();
    }

    /** The persisted state of {@code execution}, as the store has it now. */
    public State.Type stateOf(Execution execution) {
        return executionStateStore.findByIdWithoutAcl(execution.getId()).getState().getCurrent();
    }

    // --- real production objects

    public ExecutorService executorService() {
        return executorService;
    }

    public ExecutionEventMessageHandler executionEventMessageHandler() {
        return executionEventMessageHandler;
    }

    public ExecutionCommandMessageHandler executionCommandMessageHandler() {
        return executionCommandMessageHandler;
    }

    public WorkerTaskResultMessageHandler workerTaskResultMessageHandler() {
        return workerTaskResultMessageHandler;
    }

    public ExecutionKilledExecutionMessageHandler executionKilledExecutionMessageHandler() {
        return executionKilledExecutionMessageHandler;
    }

    public SubflowExecutionResultMessageHandler subflowExecutionResultMessageHandler() {
        return subflowExecutionResultMessageHandler;
    }

    public SubflowExecutionEndMessageHandler subflowExecutionEndMessageHandler() {
        return subflowExecutionEndMessageHandler;
    }

    public LoopExecutionEventMessageHandler loopExecutionEventMessageHandler() {
        return loopExecutionEventMessageHandler;
    }

    public MultipleConditionEventMessageHandler multipleConditionEventMessageHandler() {
        return multipleConditionEventMessageHandler;
    }

    public ExecutionDelayProcessor executionDelayProcessor() {
        return executionDelayProcessor;
    }

    // --- in-memory fakes (state seeding + assertion channels)

    public InMemoryExecutionStateStore executionStateStore() {
        return executionStateStore;
    }

    public InMemoryExecutionDelayStateStore executionDelayStateStore() {
        return executionDelayStateStore;
    }

    public InMemoryFlowMetaStore flowMetaStore() {
        return flowMetaStore;
    }

    public InMemoryExecutionOutputRepository executionOutputRepository() {
        return executionOutputRepository;
    }

    public ExecutionOutputService executionOutputService() {
        return executionOutputService;
    }

    public InMemoryTaskOutputRepository taskOutputRepository() {
        return taskOutputRepository;
    }

    public List<ExecutionKilled> kills() {
        return killQueue.emitted();
    }

    public List<LoopExecutionEvent> loopEvents() {
        return loopExecutionEventQueue.emitted();
    }

    public RecordingKeyedDispatchQueue<WorkerJobEvent> workerJobEventQueue() {
        return workerJobEventQueue;
    }

    public RecordingDispatchQueue<SubflowExecutionResult> subflowExecutionResultQueue() {
        return subflowExecutionResultQueue;
    }

    public RecordingDispatchQueue<Execution> executionQueue() {
        return executionQueue;
    }

    public RecordingBroadcastQueue<FollowExecutionEvent> followExecutionEventQueue() {
        return followExecutionEventQueue;
    }

    public RecordingDispatchQueue<ExecutionCommand> executionCommandQueue() {
        return executionCommandQueue;
    }

    public List<LogEntry> logs() {
        return logEmitter.emitted();
    }

    // --- mocks exposed for per-test stubbing (Mockito)

    public KillSwitchService killSwitchService() {
        return killSwitchService;
    }

    public KillSwitchActionService killSwitchActionService() {
        return killSwitchActionService;
    }

    public WorkerTaskResultListener workerTaskResultListener() {
        return workerTaskResultListener;
    }

    public WorkerJobRunningStateStore workerJobRunningStateStore() {
        return workerJobRunningStateStore;
    }

    public QuotaService quotaService() {
        return quotaService;
    }

    public AsyncOperationService asyncOperationService() {
        return asyncOperationService;
    }

    public FlowTriggerService flowTriggerService() {
        return flowTriggerService;
    }

    public MultipleConditionStateStore multipleConditionStateStore() {
        return multipleConditionStateStore;
    }

    public ExecutionService executionService() {
        return executionService;
    }

    /**
     * 返回测试环境中用于监听任务进入 {@link State.Type#PAUSED} 的通知器替身。
     *
     * @return 被 {@link Mockito#spy} 包装的 {@link PausedTaskNotifier}
     */
    public PausedTaskNotifier pausedTaskNotifier() {
        return pausedTaskNotifier;
    }

    /**
     * 投递执行事件队列中的下一条待处理消息，用于在测试中精确步进状态机窗口。
     *
     * @return 若成功投递一条消息返回 {@code true}，队列为空时返回 {@code false}
     */
    public boolean deliverNextExecutionEvent() {
        if (!executionEventQueue.hasPending()) {
            return false;
        }
        executionEventQueue.deliverNext();
        return true;
    }

    /**
     * 投递终止广播队列中的下一条待处理消息，用于在测试中模拟指定时序的终止事件到达。
     *
     * @return 若成功投递一条消息返回 {@code true}，队列为空时返回 {@code false}
     */
    public boolean deliverNextKill() {
        if (!killQueue.hasPending()) {
            return false;
        }
        killQueue.deliverNext();
        return true;
    }

    /**
     * 投递子流程结束队列中的下一条待处理消息，用于控制子流程终态回传顺序。
     *
     * @return 若成功投递一条消息返回 {@code true}，队列为空时返回 {@code false}
     */
    public boolean deliverNextSubflowEnd() {
        if (!subflowExecutionEndQueue.hasPending()) {
            return false;
        }
        subflowExecutionEndQueue.deliverNext();
        return true;
    }

    /**
     * 投递子流程结果队列中的下一条待处理消息，用于控制父执行合并子流程结果的时机。
     *
     * @return 若成功投递一条消息返回 {@code true}，队列为空时返回 {@code false}
     */
    public boolean deliverNextSubflowResult() {
        if (!subflowExecutionResultQueue.hasPending()) {
            return false;
        }
        subflowExecutionResultQueue.deliverNext();
        return true;
    }

    /**
     * The kit's {@link KitRunContextFactory} — for hand-wiring executor collaborators
     * (e.g. {@code FlowTriggerService}) outside the harness in service-level tests.
     */
    public MutableClock clock() {
        return clock;
    }

    public KitRunContextFactory runContextFactory() {
        return runContextFactory;
    }
}
