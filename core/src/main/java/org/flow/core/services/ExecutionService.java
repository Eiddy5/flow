package org.flow.core.services;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.reactivestreams.Publisher;

import org.flow.core.async.AsyncOperationsConfiguration;
import org.flow.core.debug.Breakpoint;
import org.flow.core.events.CrudEvent;
import org.flow.core.exceptions.FlowProcessingException;
import org.flow.core.exceptions.InternalException;
import org.flow.core.executor.command.Create;
import org.flow.core.executor.command.ExecutionCommand;
import org.flow.core.executor.command.Replay;
import org.flow.core.executor.command.Restart;
import org.flow.core.executor.command.Resume;
import org.flow.core.executor.command.SessionCommand;
import org.flow.core.models.Label;
import org.flow.core.models.executions.*;
import org.flow.core.models.flows.Flow;
import org.flow.core.models.flows.FlowInterface;
import org.flow.core.models.flows.FlowWithSource;
import org.flow.core.models.flows.State;
import org.flow.core.models.flows.input.InputAndValue;
import org.flow.core.models.hierarchies.AbstractGraphTask;
import org.flow.core.models.hierarchies.GraphCluster;
import org.flow.core.models.tasks.FlowableTask;
import org.flow.core.models.tasks.ResolvedTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.models.tasks.retrys.AbstractRetry;
import org.flow.core.queues.BroadcastQueueInterface;
import org.flow.core.queues.DispatchQueueInterface;
import org.flow.core.queues.QueueException;
import org.flow.core.repositories.ArrayListTotal;
import org.flow.core.repositories.ExecutionRepositoryInterface;
import org.flow.core.repositories.LogDataStoreInterface;
import org.flow.core.runners.FlowInputOutput;
import org.flow.core.runners.ProcessedFlow;
import org.flow.core.storages.StorageContext;
import org.flow.core.storages.StorageInterface;
import org.flow.core.utils.Await;
import org.flow.core.utils.GraphUtils;
import org.flow.core.utils.IdUtils;
import org.flow.core.utils.ListUtils;
import org.flow.core.utils.SessionUtil;
import org.flow.plugin.core.flow.Loop;
import org.flow.plugin.core.flow.LoopUntil;
import org.flow.plugin.core.flow.Pause;
import org.flow.plugin.core.flow.WorkingDirectory;
import org.paas.session.Session;
import org.paas.session.SessionUser;

import io.micronaut.context.event.ApplicationEventPublisher;
import io.micronaut.data.model.Pageable;
import io.micronaut.http.multipart.CompletedPart;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.context.propagation.ContextPropagators;
import jakarta.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import lombok.Builder;
import lombok.Getter;
import lombok.experimental.SuperBuilder;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.flow.core.utils.Rethrow.*;

/** 执行服务；宿主业务直接传入 Session，执行器使用已解析的流程、执行和命令推进状态。 */
@Singleton
@Slf4j
public class ExecutionService {
    private FlowService flowService;
    private StorageInterface storageInterface;
    private ExecutionRepositoryInterface executionRepository;
    private LogDataStoreInterface logRepository;
    private FlowInputOutput flowInputOutput;
    private ApplicationEventPublisher<CrudEvent<Execution>> eventPublisher;
    private FlowParsingService flowParsingService;
    private TaskOutputService taskOutputService;
    private ExecutionOutputService executionOutputService;
    private DispatchQueueInterface<ExecutionCommand> executionCommandQueue;
    private BroadcastQueueInterface<ExecutionKilled> killQueue;
    private DispatchQueueInterface<LoopExecutionEvent> loopExecutionEventQueue;
    private AsyncOperationWaiter asyncOperationWaiter;
    private AsyncOperationsConfiguration asyncOperationsConfiguration;
    private Optional<OpenTelemetry> openTelemetry;

    /**
     * 使用宿主提供的存储及运行组件创建执行服务；构造时保留组件引用，不启动执行或发送命令。
     *
     * @param flowService 按会话租户读取并校验流程的服务，不能为 null
     * @param storageInterface 读取和清理执行文件的宿主存储，不能为 null
     * @param executionRepository 查询、写入及清理执行的仓储，不能为 null
     * @param logRepository 清理执行日志的仓储，不能为 null
     * @param flowInputOutput 解析和校验执行输入输出的组件，不能为 null
     * @param eventPublisher 发布执行变更事件的发布器，不能为 null
     * @param flowParsingService 解析运行时流程的服务，不能为 null
     * @param taskOutputService 读取、复制及清理任务输出的服务，不能为 null
     * @param executionOutputService 读取及清理执行输出的服务，不能为 null
     * @param executionCommandQueue 持久化执行命令的队列，不能为 null
     * @param killQueue 发布执行终止事件的广播队列，不能为 null
     * @param loopExecutionEventQueue 发布循环执行事件的队列，不能为 null
     * @param asyncOperationWaiter 等待异步执行操作完成的组件，不能为 null
     * @param asyncOperationsConfiguration 异步操作的等待配置，不能为 null
     * @param openTelemetry 运行链路追踪组件；不能为 null，空 Optional 表示不启用链路追踪
     * @throws NullPointerException 任一组件参数为 null 时抛出；宿主应补齐对应组件
     */
    @Inject
    public ExecutionService(
        FlowService flowService,
        StorageInterface storageInterface,
        ExecutionRepositoryInterface executionRepository,
        LogDataStoreInterface logRepository,
        FlowInputOutput flowInputOutput,
        ApplicationEventPublisher<CrudEvent<Execution>> eventPublisher,
        FlowParsingService flowParsingService,
        TaskOutputService taskOutputService,
        ExecutionOutputService executionOutputService,
        DispatchQueueInterface<ExecutionCommand> executionCommandQueue,
        BroadcastQueueInterface<ExecutionKilled> killQueue,
        DispatchQueueInterface<LoopExecutionEvent> loopExecutionEventQueue,
        AsyncOperationWaiter asyncOperationWaiter,
        AsyncOperationsConfiguration asyncOperationsConfiguration,
        Optional<OpenTelemetry> openTelemetry) {
        this.flowService = Objects.requireNonNull(flowService);
        this.storageInterface = Objects.requireNonNull(storageInterface);
        this.executionRepository = Objects.requireNonNull(executionRepository);
        this.logRepository = Objects.requireNonNull(logRepository);
        this.flowInputOutput = Objects.requireNonNull(flowInputOutput);
        this.eventPublisher = Objects.requireNonNull(eventPublisher);
        this.flowParsingService = Objects.requireNonNull(flowParsingService);
        this.taskOutputService = Objects.requireNonNull(taskOutputService);
        this.executionOutputService = Objects.requireNonNull(executionOutputService);
        this.executionCommandQueue = Objects.requireNonNull(executionCommandQueue);
        this.killQueue = Objects.requireNonNull(killQueue);
        this.loopExecutionEventQueue = Objects.requireNonNull(loopExecutionEventQueue);
        this.asyncOperationWaiter = Objects.requireNonNull(asyncOperationWaiter);
        this.asyncOperationsConfiguration = Objects.requireNonNull(asyncOperationsConfiguration);
        this.openTelemetry = Objects.requireNonNull(openTelemetry);
    }

    /**
     * 校验当前租户流程可执行后异步创建实例；返回值表示命令已入队，不表示实例已运行成功。
     * revision 为 null 时采用最新可执行版本，inputs 使用原生执行输入解析链路。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param flowId 当前租户内的流程标识，不能为 null
     * @param revision 指定流程版本；null 表示选择最新非草稿版本
     * @param inputs 执行输入；允许 null，不修改或复制该映射，返回命令沿用该引用
     * @return 已提交的创建命令，包含新执行标识和异步操作标识；执行结果需另行查询
     * @throws NullPointerException 会话或会话用户为 null 时抛出；调用方应提供完整会话
     * @throws IllegalArgumentException 企业或操作者标识为空时抛出，命令不会入队
     * @throws NoSuchElementException 当前租户内流程或指定版本不存在、已删除时抛出
     * @throws IllegalStateException 流程已禁用或无法解析时抛出；调用方应先修正流程
     * @throws jakarta.validation.ConstraintViolationException 流程不满足运行约束时抛出
     * @throws QueueException 命令持久化失败时抛出；调用方应检查队列状态
     */
    public <S extends Session<U>, U extends SessionUser> Create create(
        S session, String flowId, Integer revision, Map<String, Object> inputs) throws QueueException {
        return create(session, flowId, revision, null, inputs);
    }

    /**
     * 校验当前租户流程可执行后异步创建实例，允许调用方预分配 executionId 以实现幂等启动。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param flowId 当前租户内的流程标识，不能为 null
     * @param revision 指定流程版本；null 表示选择最新非草稿版本
     * @param executionId 可选的预分配执行标识；为 null 或空白时由引擎自动生成
     * @param inputs 执行输入；允许 null，不修改或复制该映射，返回命令沿用该引用
     * @return 已提交的创建命令，包含执行标识和异步操作标识；执行结果需另行查询
     * @throws QueueException 命令持久化失败时抛出；调用方应检查队列状态
     */
    public <S extends Session<U>, U extends SessionUser> Create create(
        S session, String flowId, Integer revision, @Nullable String executionId, Map<String, Object> inputs) throws QueueException {
        SessionUtil.user(session);
        var flow = flowService.getFlowIfExecutableOrThrow(session, flowId, Optional.ofNullable(revision));
        flowService.validateForExecution(flow).ifPresent(error -> { throw error; });
        Create command = (executionId == null || executionId.isBlank())
            ? Create.of(flow)
            : Create.of(new ExecutionId(flow, executionId.trim()));
        command = command.withInputs(inputs).withOperationId(IdUtils.create());
        emit(session, command);
        return command;
    }

    /**
     * 使用会话企业查询执行；其他租户的执行与不存在的执行都返回空 Optional，不修改查询结果。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param executionId 执行标识，不能为 null 或空白；查询前去除两端空白
     * @return 仓储返回的执行，不复制该对象；未找到本企业执行时返回空 Optional
     * @throws NullPointerException 会话或会话用户为 null 时抛出；调用方应提供完整会话
     * @throws IllegalArgumentException 企业、操作者或执行标识为空时抛出，不访问仓储
     */
    public <S extends Session<U>, U extends SessionUser> Optional<Execution> findById(S session, String executionId) {
        SessionUtil.user(session);
        return executionRepository.findById(SessionUtil.company(session), SessionUtil.required(executionId, "executionId"));
    }

    /**
     * 分页查询当前租户指定流程的执行，直接返回仓储提供的分页结果，不修改结果集合。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param flowId 当前租户内的流程标识，不能为 null
     * @param pageable 分页及排序条件，不能为 null；只读取，不修改
     * @return 执行列表及匹配总数；没有匹配项时列表为空，集合和元素不额外复制
     * @throws NullPointerException 会话或会话用户为 null 时抛出；调用方应提供完整会话
     * @throws IllegalArgumentException 企业或操作者标识为空时抛出，不访问仓储
     */
    public <S extends Session<U>, U extends SessionUser> ArrayListTotal<Execution> findByFlowId(
        S session, String flowId, Pageable pageable) {
        SessionUtil.user(session);
        return executionRepository.findByFlowId(SessionUtil.company(session), flowId, pageable);
    }

    /**
     * 查找当前租户的执行并提交暂停命令；执行器消费时在锁内校验状态，不保证提交时立即暂停。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param executionId 待暂停的执行标识，不能为 null 或空白
     * @return 已提交的暂停命令，包含目标执行及异步操作标识，不共享会话对象
     * @throws NullPointerException 会话或会话用户为 null 时抛出；调用方应提供完整会话
     * @throws IllegalArgumentException 企业、操作者或执行标识为空时抛出
     * @throws NoSuchElementException 当前租户中没有目标执行时抛出，不发送命令
     * @throws QueueException 命令持久化失败时抛出；调用方应检查队列状态
     */
    public <S extends Session<U>, U extends SessionUser> org.flow.core.executor.command.Pause pause(
        S session, String executionId) throws QueueException {
        var command = org.flow.core.executor.command.Pause.from(getExecution(session, executionId)).withOperationId(IdUtils.create());
        emit(session, command);
        return command;
    }

    /**
     * 查找当前租户的执行并提交恢复命令，将会话操作者写入 Pause 恢复信息；恢复结果由执行器异步处理。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param executionId 待恢复的执行标识，不能为 null 或空白
     * @param inputs 恢复时提交的输入；允许 null，不修改或复制该映射，返回命令沿用该引用
     * @return 已提交的恢复命令，包含操作者和异步操作标识，不共享会话对象
     * @throws NullPointerException 会话或会话用户为 null 时抛出；调用方应提供完整会话
     * @throws IllegalArgumentException 企业、操作者或执行标识为空时抛出
     * @throws NoSuchElementException 当前租户中没有目标执行时抛出，不发送命令
     * @throws QueueException 命令持久化失败时抛出；调用方应检查队列状态
     */
    public <S extends Session<U>, U extends SessionUser> Resume resume(
        S session, String executionId, Map<String, Object> inputs) throws QueueException {
        return resume(session, executionId, null, inputs);
    }

    /**
     * 查找当前租户的执行并提交恢复命令；指定 taskRunId 时仅恢复该并行或指定暂停任务。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param executionId 待恢复的执行标识，不能为 null 或空白
     * @param taskRunId 可选的目标暂停任务运行标识；为 null 或空白时按默认顺序恢复首个暂停任务
     * @param inputs 恢复时提交的输入；允许 null，不修改或复制该映射，返回命令沿用该引用
     * @return 已提交的恢复命令，包含操作者和异步操作标识，不共享会话对象
     * @throws QueueException 命令持久化失败时抛出；调用方应检查队列状态
     */
    public <S extends Session<U>, U extends SessionUser> Resume resume(
        S session, String executionId, @Nullable String taskRunId, Map<String, Object> inputs) throws QueueException {
        var execution = getExecution(session, executionId);
        var resumed = Pause.Resumed.now(SessionUtil.user(session).id());
        String normalizedTaskRunId = (taskRunId == null || taskRunId.isBlank()) ? null : taskRunId.trim();
        var command = Resume.from(execution, normalizedTaskRunId, resumed, inputs).withOperationId(IdUtils.create());
        emit(session, command);
        return command;
    }

    /**
     * 查找当前租户的执行并异步广播终止事件（级联终止子执行）；若执行已处于终态则幂等返回不重复广播。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param executionId 待终止的执行标识，不能为 null 或空白
     * @return 终止事件载荷（含异步操作标识）
     * @throws QueueException 广播终止事件入队失败时抛出
     */
    public <S extends Session<U>, U extends SessionUser> ExecutionKilledExecution kill(
        S session, String executionId) throws QueueException {
        SessionUtil.user(session);
        Execution execution = getExecution(session, executionId);
        ExecutionKilledExecution killed = ExecutionKilledExecution.builder()
            .tenantId(execution.getTenantId())
            .executionId(execution.getId())
            .isOnKillCascade(true)
            .state(ExecutionKilled.State.REQUESTED)
            .operationId(IdUtils.create())
            .build();
        if (!execution.getState().isTerminated()) {
            killQueue.emit(killed);
        }
        return killed;
    }

    /**
     * 查找当前租户的执行并提交重启命令，重启同一执行的状态由执行器异步校验和推进。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param executionId 待重启的执行标识，不能为 null 或空白
     * @param revision 重启使用的流程版本；null 表示沿用执行中的流程版本
     * @return 已提交的重启命令，包含目标执行及异步操作标识，不共享会话对象
     * @throws NullPointerException 会话或会话用户为 null 时抛出；调用方应提供完整会话
     * @throws IllegalArgumentException 企业、操作者或执行标识为空时抛出
     * @throws NoSuchElementException 当前租户中没有目标执行时抛出，不发送命令
     * @throws QueueException 命令持久化失败时抛出；调用方应检查队列状态
     */
    public <S extends Session<U>, U extends SessionUser> Restart restart(
        S session, String executionId, Integer revision) throws QueueException {
        var command = Restart.from(getExecution(session, executionId), revision).withOperationId(IdUtils.create());
        emit(session, command);
        return command;
    }

    /**
     * 从当前租户已有执行提交重放命令，预先生成新实例标识；执行器异步校验来源并创建新实例。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param executionId 来源执行标识，不能为 null 或空白
     * @param taskRunId 重放起点的任务运行标识；null 表示从流程开头重放
     * @param revision 重放使用的流程版本；null 表示沿用来源执行中的版本
     * @return 已提交的重放命令；executionId 是新实例标识，输入映射沿用来源执行中的引用
     * @throws NullPointerException 会话或会话用户为 null 时抛出；调用方应提供完整会话
     * @throws IllegalArgumentException 企业、操作者或来源执行标识为空时抛出
     * @throws NoSuchElementException 当前租户中没有来源执行时抛出，不发送命令
     * @throws QueueException 命令持久化失败时抛出；调用方应检查队列状态
     */
    public <S extends Session<U>, U extends SessionUser> Replay replay(
        S session, String executionId, String taskRunId, Integer revision) throws QueueException {
        var command = Replay.from(getExecution(session, executionId), IdUtils.create(), taskRunId, revision, null)
            .withOperationId(IdUtils.create());
        emit(session, command);
        return command;
    }

    /**
     * 校验命令与会话属于同一租户后持久化身份信封；只保存操作者标识，不保存会话或凭证。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param command 待发送的原生命令，不能为 null 或已有身份信封；不修改该命令
     * @throws NullPointerException 会话、会话用户或命令为 null 时抛出
     * @throws IllegalArgumentException 身份缺失、命令租户不匹配或信封嵌套时抛出，不发送消息
     * @throws QueueException 命令持久化失败时抛出；调用方应检查队列状态
     */
    private <S extends Session<U>, U extends SessionUser> void emit(S session, ExecutionCommand command) throws QueueException {
        executionCommandQueue.emit(SessionCommand.from(session, command));
    }

    /**
     * 查询当前租户的执行并要求其处于暂停状态；不修改执行，也不发送恢复命令。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param executionId 执行标识，不能为 null 或空白
     * @return 仓储读取的暂停执行，不额外复制该对象
     * @throws NullPointerException 会话或会话用户为 null 时抛出；调用方应提供完整会话
     * @throws IllegalArgumentException 企业、操作者或执行标识为空时抛出
     * @throws NoSuchElementException 当前租户中没有目标执行时抛出
     * @throws IllegalStateException 目标执行未暂停时抛出；调用方应重新确认执行状态
     */
    public <S extends Session<U>, U extends SessionUser> Execution getExecutionIfPause(S session, String executionId) {
        Execution execution = getExecution(session, executionId);

        if (!execution.getState().isPaused()) {
            throw new IllegalStateException("Execution '" + executionId + "' is not paused, can't resume it");
        }

        return execution;
    }

    /**
     * 查询当前租户的执行；不存在或属于其他租户时统一抛出异常，不修改执行。
     *
     * @param <S> 宿主的具体会话类型
     * @param <U> 会话绑定的用户类型
     * @param session 提供企业及操作者身份的宿主会话，不能为 null；只读取，不修改
     * @param executionId 执行标识，不能为 null 或空白
     * @return 仓储读取的执行，不额外复制该对象
     * @throws NullPointerException 会话或会话用户为 null 时抛出；调用方应提供完整会话
     * @throws IllegalArgumentException 企业、操作者或执行标识为空时抛出
     * @throws NoSuchElementException 当前租户中没有目标执行时抛出
     */
    public <S extends Session<U>, U extends SessionUser> Execution getExecution(S session, String executionId) {
        return findById(session, executionId)
            .orElseThrow(() -> new NoSuchElementException("Execution '" + executionId + "' not found."));
    }

    /**
     * 将指定任务运行记录重置为 {@link State.Type#CREATED} 以进行重试；当执行当前处于任务级暂停且仍存在其他
     * {@link State.Type#PAUSED} 任务时保留外层 {@link State.Type#PAUSED} 状态，否则将外层置为 {@link State.Type#RUNNING}。
     *
     * @param execution 当前执行实例，不能为 {@code null}
     * @param flow 所属流程定义，不能为 {@code null}
     * @param taskRunId 待重试的任务运行标识，不能为 {@code null}
     * @return 更新后的执行实例副本
     * @throws InternalException 找不到对应任务或任务运行记录时抛出
     */
    public Execution retryTask(Execution execution, Flow flow, String taskRunId) throws InternalException {
        TaskRun taskRun = execution.findTaskRunByTaskRunId(taskRunId).withState(State.Type.CREATED);
        List<TaskRun> taskRunList = new ArrayList<>(execution.getTaskRunList());

        if (flow.findTaskByTaskId(taskRun.getTaskId()) instanceof WorkingDirectory) {
            // a retried WorkingDirectory runs all its children again, under new task runs
            taskRunList.removeIf(child -> taskRun.getId().equals(child.getParentTaskRunId()));
        }

        if (taskRun.getParentTaskRunId() != null) {
            // we need to find the parent to remove any errors or finally tasks already executed
            // When the task run belongs to a Loop sub-execution its logical
            // parent (the Loop task run) lives in the parent execution, not this one.
            Optional<TaskRun> maybeParentTaskRun = ListUtils.emptyOnNull(execution.getTaskRunList()).stream()
                .filter(t -> t.getId().equals(taskRun.getParentTaskRunId()))
                .findFirst();
            if (maybeParentTaskRun.isPresent()) {
                TaskRun parentTaskRun = maybeParentTaskRun.get();
                Task parentTask = flow.findTaskByTaskId(parentTaskRun.getTaskId());
                if (parentTask instanceof FlowableTask<?> flowableTask) {
                    if (flowableTask.getErrors() != null) {
                        List<Task> allErrors = Stream.concat(
                            flowableTask.getErrors().stream()
                                .filter(task -> task.isFlowable() && ((FlowableTask<?>) task).getErrors() != null)
                                .flatMap(task -> ((FlowableTask<?>) task).getErrors().stream()),
                            flowableTask.getErrors().stream()
                        )
                            .toList();
                        allErrors.forEach(error -> taskRunList.removeIf(t -> t.getTaskId().equals(error.getId())));
                    }

                    if (flowableTask.getFinally() != null) {
                        List<Task> allFinally = Stream.concat(
                            flowableTask.getFinally().stream()
                                .filter(task -> task.isFlowable() && ((FlowableTask<?>) task).getFinally() != null)
                                .flatMap(task -> ((FlowableTask<?>) task).getFinally().stream()),
                            flowableTask.getFinally().stream()
                        )
                            .toList();
                        allFinally.forEach(error -> taskRunList.removeIf(t -> t.getTaskId().equals(error.getId())));
                    }
                }
            }
        }

        Execution updated = execution.withTaskRunList(taskRunList).withTaskRun(taskRun);
        if (execution.getState().isPaused() && hasPausedTaskRun(updated)) {
            return updated;
        }
        return updated.withState(State.Type.RUNNING);
    }

    /**
     * 推进 {@link LoopUntil} 进入下一次迭代并清理上一轮后代任务；若执行当前处于任务级暂停且仍有其他
     * {@link State.Type#PAUSED} 兄弟任务，则保留外层 {@link State.Type#PAUSED} 状态，否则置为 {@link State.Type#RUNNING}。
     *
     * @param execution 当前执行实例，不能为 {@code null}
     * @param flowableTaskRunId 目标 {@link LoopUntil} 任务运行标识，不能为 {@code null}
     * @return 更新后的执行实例副本
     */
    public Execution retryWaitFor(Execution execution, String flowableTaskRunId) {
        if (execution.getTaskRunList() == null) {
            return execution.withState(State.Type.RUNNING);
        }

        // Pre-build an id→TaskRun map, so ancestor-chain walks are O(1) per step.
        Map<String, TaskRun> byId = execution.getTaskRunList().stream()
            .collect(Collectors.toMap(TaskRun::getId, t -> t));

        // Remove all descendants (not just direct children) of the iterating LoopUntil so that nested
        // LoopUntil tasks start the next iteration with a clean state and don't inherit stale outputs.
        List<TaskRun> newTaskRuns = execution
            .getTaskRunList()
            .stream()
            .map(taskRun ->
            {
                if (taskRun.getId().equals(flowableTaskRunId)) {
                    return taskRun.resetAttempts().incrementIteration();
                }
                if (isDescendantOf(taskRun, flowableTaskRunId, byId)) {
                    return null;
                }
                return taskRun;
            })
            .filter(Objects::nonNull)
            .toList();

        Execution updated = execution.withTaskRunList(newTaskRuns);
        if (execution.getState().isPaused() && hasPausedTaskRun(updated)) {
            return updated;
        }
        return updated.withState(State.Type.RUNNING);
    }

    private boolean isDescendantOf(TaskRun taskRun, String ancestorId, Map<String, TaskRun> byId) {
        String parentId = taskRun.getParentTaskRunId();
        while (parentId != null) {
            if (ancestorId.equals(parentId))
                return true;
            TaskRun parent = byId.get(parentId);
            parentId = parent != null ? parent.getParentTaskRunId() : null;
        }
        return false;
    }

    /**
     * Pause a flowable task: set both the taskrun and the execution to {@link State.Type#PAUSED}.
     */
    public Execution pauseFlowable(Execution execution, TaskRun updateFlowableTaskRun) throws InternalException {
        return execution.withTaskRun(updateFlowableTaskRun.withStateAndAttempt(State.Type.PAUSED)).withState(State.Type.PAUSED);
    }

    /**
     * 恢复指定的 Flowable 任务为 {@link State.Type#RUNNING}；若执行中仍存在其他处于 {@link State.Type#PAUSED}
     * 的兄弟任务则保留外层 {@link State.Type#PAUSED} 状态，否则将外层同步切回 {@link State.Type#RUNNING}。
     *
     * @param execution 当前执行实例，不能为 {@code null}
     * @param updateFlowableTaskRun 待恢复的 Flowable 任务运行记录，不能为 {@code null}
     * @return 更新后的执行实例副本
     * @throws InternalException 执行实例中不存在该任务运行记录时抛出
     */
    public Execution resumeFlowable(Execution execution, TaskRun updateFlowableTaskRun) throws InternalException {
        Execution updated = execution.withTaskRun(updateFlowableTaskRun.withStateAndAttempt(State.Type.RUNNING));
        if (execution.getState().isPaused() && hasPausedTaskRun(updated)) {
            return updated;
        }
        return updated.withState(State.Type.RUNNING);
    }

    public Execution create(Create createCommand, ProcessedFlow processedFlow) {
        // Governance outranks whoever starts the execution, so a key an overriding policy rule force-set is
        // dropped here and taken from the flow by the merge below.
        List<Label> supplied = ListUtils.emptyOnNull(createCommand.labels());
        List<Label> contributed = LabelService.withoutPinned(supplied, processedFlow.pinnedLabelKeys());

        Set<String> overridden = LabelService.overriddenPinnedKeys(processedFlow.flow(), supplied, processedFlow.pinnedLabelKeys());
        if (!overridden.isEmpty()) {
            log.warn(
                "Execution {} was started with label(s) {} that a governance policy pins on this flow. The flow's values are used instead.",
                createCommand.executionId(),
                overridden
            );
        }

        // Pre-seed CORRELATION_ID so Execution.newExecution() doesn't assign the auto-generated ID to it.
        // Without this, newExecution() sets correlationId = auto-id, and then toBuilder().id() overrides
        // the execution ID while leaving correlationId pointing to the discarded auto-id.
        List<Label> labels = LabelService.withCorrelationId(contributed, createCommand.executionId());

        var newExecution = Execution.newExecution(
            processedFlow.flow(),
            (x, y) -> createCommand.inputs(),
            labels,
            Optional.empty(),
            createCommand.kind()
        ).toBuilder()
            .id(createCommand.executionId())
            .originalId(createCommand.executionId())
            .build()
            .withScheduleDate(createCommand.scheduleDate())
            .withBreakpoints(createCommand.breakpoints())
            .withTrigger(createCommand.trigger());

        if (createCommand.flowRevision() != null) {
            newExecution = newExecution.withFlowRevision(createCommand.flowRevision());
        }

        if (createCommand.stateType() != null) {
            newExecution = newExecution.withState(createCommand.stateType());
        }

        if (createCommand.traceParent() != null) {
            newExecution.setTraceParent(createCommand.traceParent());
        }

        if (createCommand.fixtures() != null) {
            newExecution = newExecution.toBuilder().fixtures(createCommand.fixtures()).build();
        }

        // Carries the depth a Flow trigger's evaluate() computed before the dependsOn route rebuilt this
        // execution from the Create command; Execution.newExecution() above reset it via prebuild().
        if (createCommand.executionDepth() != null) {
            newExecution = newExecution.withMetadata(newExecution.getMetadata().withExecutionDepth(createCommand.executionDepth()));
        }

        if (createCommand.variables() != null) {
            newExecution = newExecution.withVariables(createCommand.variables());
        }

        /*
         * if (emitEvent) {
         * eventPublisher.publishEvent(CrudEvent.create(newExecution));
         * }
         */
        return newExecution;
    }

    public Execution restart(final Execution execution, Flow flow, @Nullable Integer revision) throws Exception {
        return restart(execution, flow, revision, false);
    }

    public Execution restart(final Execution execution, Flow flow, @Nullable Integer revision, boolean emitEvent) throws Exception {
        if (!execution.getState().canBeRestarted()) {
            throw new IllegalStateException(
                "Execution must be terminated and not killed to be restarted, " +
                    "current state is '" + execution.getState().getCurrent() + "' ! " +
                    "A paused execution can only be resumed or killed."
            );
        }

        final String newExecutionId = revision != null ? IdUtils.create() : null;

        // When an execution has no task runs (e.g., failed due to concurrency limit exceeded
        // before any task ran), restart it as a fresh child execution with an empty task-run list.
        if (ListUtils.isEmpty(execution.getTaskRunList())) {
            List<Label> newLabels = new ArrayList<>(ListUtils.emptyOnNull(execution.getLabels()));
            if (!newLabels.contains(new Label(Label.RESTARTED, "true"))) {
                newLabels.add(new Label(Label.RESTARTED, "true"));
            }
            Execution newExecution = execution
                .childExecution(newExecutionId, Collections.emptyList(), execution.withState(State.Type.RESTARTED).getState())
                .withMetadata(execution.getMetadata().nextAttempt())
                .withLabels(newLabels);
            if (revision != null) {
                newExecution = newExecution.withFlowRevision(revision);
            }
            if (emitEvent) {
                eventPublisher.publishEvent(CrudEvent.create(newExecution));
            }
            return newExecution;
        }

        Set<String> taskRunToRestart = this.taskRunToRestart(
            execution,
            taskRun -> taskRun.getState().canBeRestarted()
        );

        Map<String, String> mappingTaskRunId = this.mapTaskRunId(execution, revision == null);

        List<TaskRun> newTaskRuns = execution
            .getTaskRunList()
            .stream()
            .map(
                throwFunction(
                    originalTaskRun -> this.mapTaskRun(
                        flow,
                        originalTaskRun,
                        mappingTaskRunId,
                        newExecutionId,
                        State.Type.RESTARTED,
                        taskRunToRestart.contains(originalTaskRun.getId())
                    )
                )
            )
            .collect(Collectors.toCollection(ArrayList::new));

        this.restartNonTerminatedTaskRuns(flow, execution, newTaskRuns, taskRunToRestart, mappingTaskRunId, newExecutionId);

        // Worker task, we need to remove all child in order to be restarted
        this.removeWorkerTask(flow, execution, taskRunToRestart, mappingTaskRunId)
            .forEach(r -> newTaskRuns.removeIf(taskRun -> taskRun.getId().equals(r)));

        // We need to remove global error tasks and flowable error tasks if any
        flow
            .allErrorsWithChildren()
            .forEach(task -> newTaskRuns.removeIf(taskRun -> taskRun.getTaskId().equals(task.getId())));

        // We need to remove global finally tasks and flowable error tasks if any
        flow
            .allFinallyWithChildren()
            .forEach(task -> newTaskRuns.removeIf(taskRun -> taskRun.getTaskId().equals(task.getId())));

        // We need to remove afterExecution tasks
        ListUtils.emptyOnNull(flow.getAfterExecution())
            .forEach(task -> newTaskRuns.removeIf(taskRun -> taskRun.getTaskId().equals(task.getId())));

        // Build and launch new execution
        Execution newExecution = execution
            .childExecution(
                newExecutionId,
                newTaskRuns,
                execution.withState(State.Type.RESTARTED).getState()
            );

        List<Label> newLabels = new ArrayList<>(ListUtils.emptyOnNull(execution.getLabels()));
        if (!newLabels.contains(new Label(Label.RESTARTED, "true"))) {
            newLabels.add(new Label(Label.RESTARTED, "true"));
        }
        newExecution = newExecution.withMetadata(execution.getMetadata().nextAttempt()).withLabels(newLabels);

        newExecution = revision != null ? newExecution.withFlowRevision(revision) : newExecution;

        if (emitEvent) {
            eventPublisher.publishEvent(CrudEvent.create(newExecution));
        }
        return newExecution;
    }

    // Non-terminated task runs (e.g., running in parallel) will never complete in the source execution, so they must be
    // restarted rather than inherited; remap from the original task runs to keep the id/parent mapping consistent.
    private void restartNonTerminatedTaskRuns(
        Flow flow,
        Execution execution,
        List<TaskRun> newTaskRuns,
        Set<String> untouchedTaskRunIds,
        Map<String, String> mappingTaskRunId,
        String newExecutionId) throws InternalException {
        List<TaskRun> tasksToRestart = execution.getTaskRunList()
            .stream()
            .filter(taskRun -> !untouchedTaskRunIds.contains(taskRun.getId()))
            .filter(taskRun -> !taskRun.getState().isTerminated())
            .toList();

        Set<String> taskRunToRestartMapped = tasksToRestart
            .stream()
            .map(TaskRun::getId)
            .map(mappingTaskRunId::get)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());

        newTaskRuns.removeIf(taskRun -> taskRunToRestartMapped.contains(taskRun.getId()));

        for (TaskRun originalTaskRun : tasksToRestart) {
            newTaskRuns.add(
                this.mapTaskRun(
                    flow,
                    originalTaskRun.onRunningResend(),
                    mappingTaskRunId,
                    newExecutionId,
                    State.Type.RESTARTED,
                    true
                )
            );
        }
    }

    private Set<String> taskRunToRestart(Execution execution, Predicate<TaskRun> predicate) {
        // Original tasks to be restarted
        Set<String> finalTaskRunToRestart = this
            .taskRunWithAncestors(
                execution,
                execution.getTaskRunList()
                    .stream()
                    .filter(predicate)
                    .toList()
            );

        if (finalTaskRunToRestart.isEmpty()) {
            throw new IllegalArgumentException("No task found to restart execution from!");
        }

        return finalTaskRunToRestart;
    }

    public Execution replay(final Execution execution, Flow flow, @Nullable String taskRunId, @Nullable Integer revision, Optional<String> breakpoints) throws Exception {
        if (taskRunId != null) {
            // The task run may live in a loop sub-execution (possibly nested); find the right execution to operate on
            Execution targetExecution = findExecutionWithTaskRun(execution, taskRunId)
                .map(ExecutionWithTaskRun::execution)
                .orElse(execution);
            return replay(targetExecution, flow, taskRunId, revision, breakpoints, false);
        }
        return replay(execution, flow, taskRunId, revision, breakpoints, false);
    }

    public Execution replay(final Execution execution, Flow flow, @Nullable String taskRunId, @Nullable Integer revision, Optional<String> breakpoints, boolean emitEvent) throws Exception {
        return replay(execution, flow, taskRunId, revision, breakpoints, emitEvent, IdUtils.create());
    }

    public Execution replay(final Execution execution, Flow flow, @Nullable String taskRunId, @Nullable Integer revision, Optional<String> breakpoints, boolean emitEvent,
        String newExecutionId) throws Exception {
        List<TaskRun> newTaskRuns = new ArrayList<>();
        if (taskRunId != null) {
            Set<String> taskRunToRestart = this.taskRunToRestart(
                execution,
                taskRun -> taskRun.getId().equals(taskRunId)
            );

            GraphCluster graphCluster = GraphUtils.of(flow, execution);
            if (!GraphUtils.hasTaskRun(graphCluster, taskRunId)) {
                TaskRun replayedTaskRun = execution.findTaskRunByTaskRunId(taskRunId);
                throw new IllegalArgumentException(
                    "Cannot replay execution '%s' from task run '%s': task '%s' does not exist at the same position in revision %s of flow '%s'."
                        .formatted(execution.getId(), taskRunId, replayedTaskRun.getTaskId(), flow.getRevision(), flow.getId())
                );
            }

            Map<String, String> mappingTaskRunId = this.mapTaskRunId(execution, false);

            newTaskRuns.addAll(
                execution.getTaskRunList()
                    .stream()
                    .map(throwFunction(originalTaskRun ->
                    {
                        TaskRun newTaskRun = this.mapTaskRun(
                            flow,
                            originalTaskRun,
                            mappingTaskRunId,
                            newExecutionId,
                            State.Type.RESTARTED,
                            taskRunToRestart.contains(originalTaskRun.getId())
                        );
                        taskOutputService.copyOutputs(originalTaskRun, newTaskRun);
                        return newTaskRun;
                    }))
                    .toList()
            );

            // remove all child for replay task id
            Set<String> originalTaskRunToRemove = GraphUtils.successors(graphCluster, Set.of(taskRunId))
                .stream()
                .filter(task -> task instanceof AbstractGraphTask)
                .map(task -> ((AbstractGraphTask) task))
                .filter(task -> task.getTaskRun() != null)
                .filter(task -> !task.getTaskRun().getId().equals(taskRunId))
                .filter(task -> !taskRunToRestart.contains(task.getTaskRun().getId()))
                .map(s -> s.getTaskRun().getId())
                .collect(Collectors.toSet());

            Set<String> taskRunToRemove = originalTaskRunToRemove
                .stream()
                .map(mappingTaskRunId::get)
                .collect(Collectors.toSet());

            taskRunToRemove
                .forEach(r -> newTaskRuns.removeIf(taskRun -> taskRun.getId().equals(r)));

            Set<String> untouchedTaskRunIds = new HashSet<>(taskRunToRestart);
            untouchedTaskRunIds.addAll(originalTaskRunToRemove);
            this.restartNonTerminatedTaskRuns(flow, execution, newTaskRuns, untouchedTaskRunIds, mappingTaskRunId, newExecutionId);

            // Worker task, we need to remove all child in order to be restarted
            this.removeWorkerTask(flow, execution, taskRunToRestart, mappingTaskRunId)
                .forEach(r -> newTaskRuns.removeIf(taskRun -> taskRun.getId().equals(r)));
        }

        // Build and launch new execution
        Execution newExecution = execution.childExecution(
            newExecutionId,
            newTaskRuns,
            taskRunId == null ? new State() : execution.withState(State.Type.RESTARTED).getState()
        );

        List<Label> newLabels = new ArrayList<>(ListUtils.emptyOnNull(execution.getLabels()));
        if (!newLabels.contains(new Label(Label.REPLAY, "true"))) {
            newLabels.add(new Label(Label.REPLAY, "true"));
        }
        newExecution = newExecution.withMetadata(execution.getMetadata().nextAttempt()).withLabels(newLabels)
            .withBreakpoints(breakpoints.map(s -> Arrays.stream(s.split(",")).map(Breakpoint::of).toList()).orElse(null));

        newExecution = revision != null ? applyNewRevision(flow, newExecution) : newExecution;
        if (emitEvent) {
            eventPublisher.publishEvent(CrudEvent.create(newExecution));
        }
        return newExecution;
    }

    private Execution applyNewRevision(Flow flow, Execution newExecution) {
        return newExecution.withFlowRevision(flow.getRevision())
            .withVariables(flow.getVariables());
    }

    public Execution changeTaskRunState(final Execution execution, Flow flow, String taskRunId, State.Type newState) throws Exception {
        // Resolve the actual execution containing the task run — may be a loop sub-execution
        Execution targetExecution = findExecutionWithTaskRun(execution, taskRunId)
            .map(ExecutionWithTaskRun::execution)
            .orElse(execution);

        Execution newExecution = markAs(targetExecution, flow, taskRunId, newState);

        List<Label> newLabels = new ArrayList<>(ListUtils.emptyOnNull(newExecution.getLabels()));
        if (!newLabels.contains(new Label(Label.RESTARTED, "true"))) {
            newLabels.add(new Label(Label.RESTARTED, "true"));
        }
        newExecution = newExecution.withLabels(newLabels);

        // if the execution was terminated, it could have executed errors/finally/afterExecutions, we must remove them as the execution will be restarted
        if (targetExecution.getState().canChangeStatus()) {
            List<TaskRun> newTaskRuns = newExecution.getTaskRunList();
            // We need to remove global error tasks and flowable error tasks if any
            flow
                .allErrorsWithChildren()
                .forEach(task -> newTaskRuns.removeIf(taskRun -> taskRun.getTaskId().equals(task.getId())));

            // We need to remove global finally tasks and flowable error tasks if any
            flow
                .allFinallyWithChildren()
                .forEach(task -> newTaskRuns.removeIf(taskRun -> taskRun.getTaskId().equals(task.getId())));

            // We need to remove afterExecution tasks
            ListUtils.emptyOnNull(flow.getAfterExecution())
                .forEach(task -> newTaskRuns.removeIf(taskRun -> taskRun.getTaskId().equals(task.getId())));

            newExecution = newExecution.withTaskRunList(newTaskRuns);
        } else {
            throw new IllegalArgumentException("You can only change the state of a task run for a terminated non killed execution.");
        }

        eventPublisher.publishEvent(CrudEvent.of(targetExecution, newExecution));
        return newExecution;
    }

    /**
     * Find the execution (main or loop sub-execution) that contains the given task run.
     * Searches the given execution first; if not found, searches loop sub-executions.
     *
     * @param execution the parent execution to search first
     * @param taskRunId the task run ID to find
     * @return the execution and task run pair, or empty if not found in any execution
     */
    public Optional<ExecutionWithTaskRun> findExecutionWithTaskRun(Execution execution, String taskRunId) {
        Optional<TaskRun> maybeTaskRun = ListUtils.emptyOnNull(execution.getTaskRunList()).stream()
            .filter(tr -> tr.getId().equals(taskRunId))
            .findFirst();
        if (maybeTaskRun.isPresent()) {
            return Optional.of(new ExecutionWithTaskRun(execution, maybeTaskRun.get()));
        }

        // Recursively search loop sub-executions to support nested loops; span every loop task, we don't
        // know upfront which one the taskRunId belongs to
        return executionRepository.findLoopSubExecutions(execution.getTenantId(), execution.getId(), null).stream()
            .map(sub -> findExecutionWithTaskRun(sub, taskRunId))
            .filter(Optional::isPresent)
            .map(Optional::get)
            .findFirst();
    }

    public Execution markAs(final Execution execution, FlowInterface flow, String taskRunId, State.Type newState) throws Exception {
        // The task run may live in a loop sub-execution; find the right execution to operate on
        Execution targetExecution = findExecutionWithTaskRun(execution, taskRunId)
            .map(ExecutionWithTaskRun::execution)
            .orElse(execution);
        return this.markAs(targetExecution, flow, taskRunId, newState, null, null);
    }

    /**
     * Holds an execution alongside the specific task run found within it.
     *
     * @param execution the execution (main or sub-execution) that contains the task run
     * @param taskRun the task run found in that execution
     */
    public record ExecutionWithTaskRun(Execution execution, TaskRun taskRun) {
    }

    /**
     * 将指定任务运行记录及其祖先容器推进到目标状态；针对 {@link Pause} 任务写入恢复输出，
     * 在 {@link State.Type#KILLING} 路径下直接终结为 {@link State.Type#KILLED}，并在仍存在并行暂停任务时保持外层暂停态。
     *
     * @param execution 当前执行实例，不能为 {@code null}
     * @param flow 所属流程定义，不能为 {@code null}
     * @param taskRunId 目标任务运行标识，不能为 {@code null}
     * @param newState 目标迁移状态，不能为 {@code null}
     * @param onResumeInputs 恢复输入参数，可为 {@code null}
     * @param resumed 恢复审计信息，可为 {@code null}
     * @return 更新后的执行实例副本
     * @throws Exception 解析流程、定位任务或保存输出失败时抛出
     */
    private Execution markAs(final Execution execution, FlowInterface flow, String taskRunId, State.Type newState, @Nullable Map<String, Object> onResumeInputs,
        @Nullable Pause.Resumed resumed) throws Exception {
        Set<String> taskRunToRestart = this.taskRunToRestart(
            execution,
            taskRun -> taskRun.getId().equals(taskRunId)
        );

        Execution newExecution = execution.withMetadata(execution.getMetadata().nextAttempt());

        final FlowWithSource flowWithSource = flow instanceof FlowWithSource fws ? fws : flowParsingService.parse(flow, false);

        for (String s : taskRunToRestart) {
            TaskRun originalTaskRun = newExecution.findTaskRunByTaskRunId(s);
            Task task = flowWithSource.findTaskByTaskId(originalTaskRun.getTaskId());
            boolean isFlowable = task.isFlowable();

            if (!isFlowable || s.equals(taskRunId)) {
                TaskRun newTaskRun;

                State.Type targetState = newState;
                if (task instanceof Pause pauseTask) {
                    boolean isKilling = newState == State.Type.KILLING;
                    State.Type terminalState = newState == State.Type.RUNNING ? State.Type.SUCCESS : (isKilling ? State.Type.KILLED : newState);
                    Pause.Resumed _resumed = resumed != null ? resumed : Pause.Resumed.now(terminalState);
                    Map<String, Object> outputs = pauseTask.generateOutputs(onResumeInputs, _resumed);
                    taskOutputService.saveOutputs(originalTaskRun, outputs);

                    // KILLING 路径不再执行 errors/finally 子任务，直接终结为 KILLED；普通恢复时无子任务则进入终态
                    if (isKilling) {
                        targetState = State.Type.KILLED;
                    } else if (ListUtils.isEmpty(pauseTask.getErrors()) && ListUtils.isEmpty(pauseTask.getFinally())) {
                        if (newState == State.Type.RUNNING) {
                            targetState = State.Type.SUCCESS;
                        }
                    } else {
                        // we should set the state to RUNNING so that subtasks are executed
                        targetState = State.Type.RUNNING;
                    }
                }
                newTaskRun = originalTaskRun.withState(targetState);

                if (!ListUtils.isEmpty(originalTaskRun.getAttempts())) {
                    List<TaskRunAttempt> attempts = new ArrayList<>(originalTaskRun.getAttempts());
                    attempts.set(attempts.size() - 1, attempts.getLast().withState(targetState));
                    newTaskRun = newTaskRun.withAttempts(attempts);
                }

                newExecution = newExecution.withTaskRun(newTaskRun);
            } else {
                newExecution = newExecution.withTaskRun(originalTaskRun.withState(State.Type.RUNNING));
            }
        }

        if (hasPausedTaskRun(newExecution)) {
            // there are still some tasks paused, this can occur with parallel pause
            return newExecution;
        }

        // 顶层无父容器且无未终态兄弟时可直接取消外层；位于容器内或存在在途兄弟时交由容器按正常流程收敛
        if (newState == State.Type.CANCELLED) {
            TaskRun targetRun = newExecution.findTaskRunByTaskRunId(taskRunId);
            boolean hasParentOrInFlightSibling = targetRun.getParentTaskRunId() != null
                || ListUtils.emptyOnNull(newExecution.getTaskRunList()).stream()
                    .anyMatch(t -> !t.getId().equals(taskRunId) && !t.getState().isTerminated());
            if (!hasParentOrInFlightSibling) {
                return newExecution.withState(State.Type.CANCELLED);
            }
        }

        return newExecution.withState(State.Type.RESTARTED);
    }

    /**
     * 更新指定任务运行记录（以及可选的祖先任务）的状态；当标记为 {@link State.Type#RETRYING} 且执行当前因其他并行任务
     * 处于 {@link State.Type#PAUSED} 时，保留外层 {@link State.Type#PAUSED} 状态不被覆写。
     *
     * @param execution 当前执行实例，不能为 {@code null}
     * @param taskRunId 目标任务运行标识，不能为 {@code null}
     * @param newState 目标状态，不能为 {@code null}
     * @param markParents 为 {@code true} 时同步向上递归更新所有祖先任务，为 {@code false} 时仅更新目标任务
     * @return 更新后的执行实例副本
     * @throws Exception 找不到对应任务运行记录时抛出
     */
    public Execution markWithTaskRunAs(final Execution execution, String taskRunId, State.Type newState, Boolean markParents) throws Exception {
        TaskRun taskRun = execution.findTaskRunByTaskRunId(taskRunId);
        Execution updatedExecution = execution.withTaskRun(taskRun.withState(newState));

        if (markParents && taskRun.getParentTaskRunId() != null) {
            return this.markWithTaskRunAs(updatedExecution, taskRun.getParentTaskRunId(), newState, true);
        }

        if (newState == State.Type.RETRYING && execution.getState().isPaused() && hasPausedTaskRun(updatedExecution)) {
            return updatedExecution;
        }

        return updatedExecution.withState(newState);
    }

    public PurgeResult purge(
        Boolean purgeExecution,
        Boolean purgeLog,
        Boolean purgeStorage,
        @Nullable String tenantId,
        @Nullable String flowId,
        @Nullable ZonedDateTime startDate,
        @Nullable ZonedDateTime endDate,
        @Nullable List<State.Type> state,
        int batchSize) throws IOException {
        PurgeResult purgeResult = this.executionRepository
            .find(
                null,
                tenantId,
                null,
                flowId,
                startDate,
                endDate,
                state,
                null,
                null,
                true
            )
            .buffer(batchSize)
            .map(throwFunction(executions ->
            {
                PurgeResult.PurgeResultBuilder<?, ?> builder = PurgeResult.builder();

                if (purgeExecution) {
                    builder.executionsCount(this.executionRepository.purge(executions));
                    builder.taskOutputsCount(this.taskOutputService.purge(executions));
                    builder.executionOutputsCount(this.executionOutputService.purge(executions));
                }

                if (purgeLog) {
                    builder.logsCount(this.logRepository.purge(executions));
                }

                if (purgeStorage) {
                    executions.forEach(throwConsumer(execution ->
                    {
                        URI uri = StorageContext.forExecution(execution).getExecutionStorageURI(StorageContext.FLOW_SCHEME);
                        builder.storagesCount(storageInterface.deleteByPrefix(execution.getTenantId(), uri).size());
                    }));
                }

                return (PurgeResult) builder.build();
            }))
            .reduce(
                (a, b) -> a
                    .toBuilder()
                    .executionsCount(a.getExecutionsCount() + b.getExecutionsCount())
                    .logsCount(a.getLogsCount() + b.getLogsCount())
                    .storagesCount(a.getStoragesCount() + b.getStoragesCount())
                    .executionOutputsCount(a.getExecutionOutputsCount() + b.getExecutionOutputsCount())
                    .taskOutputsCount(a.getTaskOutputsCount() + b.getTaskOutputsCount())
                    .build()
            )
            .block();

        if (purgeResult != null) {
            return purgeResult;
        }

        return PurgeResult.builder().build();
    }

    public void delete(
        Execution execution,
        boolean deleteLogs,
        boolean deleteMetrics,
        boolean deleteStorage) throws IOException {
        this.executionRepository.purge(execution);

        if (deleteLogs) {
            this.logRepository.purge(execution);
        }

        if (deleteMetrics) {
        }

        if (deleteStorage) {
            URI uri = StorageContext.forExecution(execution).getExecutionStorageURI(StorageContext.FLOW_SCHEME);
            storageInterface.deleteByPrefix(execution.getTenantId(), uri);
        }
    }

    /**
     * Resume a paused execution to a new state.
     * The execution must be paused or this call will be a no-op.
     *
     * @param execution the execution to resume
     * @param newState should be RUNNING or KILLING, other states may lead to undefined behavior
     * @param flow the flow of the execution
     * @return the execution in the new state.
     * @throws Exception if the state of the execution cannot be updated
     */
    public Execution resume(Execution execution, FlowInterface flow, State.Type newState, Pause.Resumed resumed) throws Exception {
        return this.resume(execution, flow, newState, null, resumed);
    }

    /**
     * Validates the inputs for an execution to be resumed.
     * <p>
     * The execution must be paused or this call will be a no-op.
     *
     * @param execution the execution to resume
     * @param flow the flow of the execution
     * @return the execution in the new state.
     */
    public Mono<List<InputAndValue>> validateForResume(final Execution execution, FlowInterface flow) {
        return getFirstPausedTaskOr(execution, flow)
            .flatMap(task ->
            {
                if (task.isPresent() && task.get() instanceof Pause pauseTask) {
                    return Mono.just(flowInputOutput.resolveInputs(pauseTask.getOnResume(), flow, execution, Map.of()));
                } else {
                    return Mono.just(Collections.emptyList());
                }
            });
    }

    /**
     * Resume a paused execution to a new state.
     * <p>
     * The execution must be paused or this call will be a no-op.
     *
     * @param execution the execution to resume
     * @param flow the flow of the execution
     * @param inputs the onResume inputs
     * @return the execution in the new state.
     */
    public Mono<List<InputAndValue>> validateForResume(final Execution execution, Flow flow, @Nullable Publisher<CompletedPart> inputs) {
        return getFirstPausedTaskOr(execution, flow)
            .flatMap(task ->
            {
                if (task.isPresent() && task.get() instanceof Pause pauseTask) {
                    return flowInputOutput.validateExecutionInputs(pauseTask.getOnResume(), flow, execution, inputs);
                } else {
                    return Mono.just(Collections.emptyList());
                }
            });
    }

    /**
     * Resume a paused execution to a new state.
     * The execution must be paused or this call will be a no-op.
     *
     * @param execution the execution to resume
     * @param flow the flow of the execution
     * @param inputs the onResume inputs
     * @return the execution in the new state.
     */
    public Mono<Map<String, Object>> readInputs(final Execution execution, FlowInterface flow, @Nullable Publisher<CompletedPart> inputs) {
        return getFirstPausedTaskOr(execution, flow)
            .flatMap(task ->
            {
                if (task.isPresent() && task.get() instanceof Pause pauseTask) {
                    return flowInputOutput.readExecutionInputs(pauseTask.getOnResume(), flow, execution, inputs);
                } else {
                    return Mono.just(Collections.<String, Object> emptyMap());
                }
            })
            .handle((resumeInputs, sink) ->
            {
                try {
                    sink.next(resumeInputs);
                } catch (Exception e) {
                    sink.error(e);
                }
            });
    }

    private Mono<Optional<Task>> getFirstPausedTaskOr(Execution execution, FlowInterface flow) {
        return Mono.create(sink ->
        {
            try {
                final FlowWithSource flowWithSource = flow instanceof FlowWithSource fws ? fws : flowParsingService.parse(flow, false);
                var runningTaskRun = execution
                    .findFirstByState(State.Type.PAUSED)
                    .map(throwFunction(task -> flowWithSource.findTaskByTaskId(task.getTaskId())));
                sink.success(runningTaskRun);
            } catch (InternalException | FlowProcessingException e) {
                sink.error(e);
            }
        });
    }

    /**
     * Resume a paused execution to a new state.
     * The execution must be paused or this call will throw an IllegalArgumentException.
     *
     * @param execution the execution to resume
     * @param newState should be RUNNING or KILLING, other states may lead to undefined behavior
     * @param flow the flow of the execution
     * @param inputs the onResume inputs
     * @return the execution in the new state.
     * @throws Exception if the state of the execution cannot be updated
     */
    public Execution resume(final Execution execution, FlowInterface flow, State.Type newState, @Nullable Map<String, Object> inputs, @Nullable Pause.Resumed resumed) throws Exception {
        return resume(execution, flow, newState, null, inputs, resumed);
    }

    public Execution resume(
        final Execution execution,
        FlowInterface flow,
        State.Type newState,
        @Nullable String taskRunId,
        @Nullable Map<String, Object> inputs,
        @Nullable Pause.Resumed resumed) throws Exception {
        Optional<TaskRun> pausedTaskRun;
        if (taskRunId != null && !taskRunId.isBlank()) {
            TaskRun target = execution.findTaskRunByTaskRunIdIfPresent(taskRunId.trim())
                .orElseThrow(() -> new IllegalArgumentException("TaskRun '" + taskRunId + "' not found in execution '" + execution.getId() + "'"));
            if (!target.getState().isPaused()) {
                throw new IllegalArgumentException("TaskRun '" + taskRunId + "' is not paused (current state: " + target.getState().getCurrent() + ")");
            }
            pausedTaskRun = Optional.of(target);
        } else {
            pausedTaskRun = execution.findFirstByState(State.Type.PAUSED);
        }

        Execution unpausedExecution;
        if (pausedTaskRun.isPresent()) {
            final FlowWithSource flowWithSource = flow instanceof FlowWithSource fws ? fws : flowParsingService.parse(flow, false);
            Task task = flowWithSource.findTaskByTaskId(pausedTaskRun.get().getTaskId());
            if (task instanceof Loop) {
                // find the first loop sub-execution that is paused and its corresponding taskrun
                var subExecution = executionRepository.findLoopSubExecutions(execution.getTenantId(), execution.getId(), task.getId())
                    .stream()
                    .filter(e -> e.getState().isPaused())
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("No paused loop sub-execution found"));
                return resume(subExecution, flow, newState, null, inputs, resumed);
            } else {
                unpausedExecution = this.markAs(execution, flow, pausedTaskRun.get().getId(), newState, inputs, resumed);
            }
        } else {
            // we are in a manual execution pause, not triggered by the Pause task, so we just switch the execution to the new state.
            if (!execution.getState().isPaused()) {
                throw new IllegalArgumentException("The execution is not paused");
            }
            unpausedExecution = execution.withState(newState);
        }

        this.eventPublisher.publishEvent(CrudEvent.of(execution, unpausedExecution));
        if (execution.getKind() == ExecutionKind.LOOP) {
            // notify the parent execution
            loopExecutionEventQueue.emit(new LoopExecutionEvent(unpausedExecution.getLoopRun(), unpausedExecution.getId(), unpausedExecution.getState().getCurrent(), null));
        }
        return unpausedExecution;
    }

    /**
     * Pause a running execution.
     * The execution must be running or this call will throw an IllegalArgumentException.
     *
     * @param execution the execution to resume
     * @return the execution in the new state.
     * @throws Exception if the state of the execution cannot be updated
     */
    public Execution pause(final Execution execution) throws Exception {
        if (!execution.getState().isRunning()) {
            throw new IllegalArgumentException("The execution is not running");
        }

        var pausedExecution = execution.withState(State.Type.PAUSED);

        this.eventPublisher.publishEvent(CrudEvent.of(execution, pausedExecution));
        return pausedExecution;
    }

    /**
     * Lookup for all executions triggered by given execution id, and returns all the relevant
     * {@link ExecutionKilled events} that should be requested. This method is not responsible for executing the events.
     *
     * @param tenantId of the parent execution.
     * @param executionId of the parent execution.
     * @return a {@link Flux} of zero or more {@link ExecutionKilled}.
     */
    public Flux<ExecutionKilledExecution> killSubflowExecutions(final String tenantId, final String executionId) {
        // Lookup for all executions triggered by the current execution being killed.
        Flux<Execution> executions = executionRepository.findAllByTriggerExecutionId(
            tenantId,
            executionId
        );

        // For each child execution not already KILLED, send
        // subsequent kill events (that will be re-handled by the Executor).

        return executions
            .filter(childExecution ->
            {
                State state = childExecution.getState();
                return state.getCurrent() != State.Type.KILLING && state.getCurrent() != State.Type.KILLED;
            })
            .map(
                childExecution -> ExecutionKilledExecution
                    .builder()
                    .executionId(childExecution.getId())
                    .isOnKillCascade(true)
                    .state(ExecutionKilled.State.REQUESTED) // Event will be reentrant in the Executor.
                    .tenantId(tenantId)
                    .build()
            );
    }

    /**
     * Lookup for all loop sub-executions created by the given execution that are still running or paused,
     * and returns the relevant {@link ExecutionKilledExecution} events that should be requested.
     * This method is not responsible for executing the events.
     *
     * @param tenantId of the parent execution.
     * @param executionId of the parent execution.
     * @return a list of zero or more {@link ExecutionKilledExecution}.
     */
    public List<ExecutionKilledExecution> killLoopSubExecutions(final String tenantId, final String executionId) {
        return executionRepository.findLoopSubExecutions(tenantId, executionId, null)
            .stream()
            .filter(subExecution -> subExecution.getState().isRunning() || subExecution.getState().isPaused())
            .map(
                subExecution -> (ExecutionKilledExecution) ExecutionKilledExecution.builder()
                    .executionId(subExecution.getId())
                    .isOnKillCascade(true)
                    .state(ExecutionKilled.State.REQUESTED)
                    .tenantId(tenantId)
                    .build()
            )
            .toList();
    }

    /**
     * Finds the last failing loop sub-execution associated with the given loop task run.
     * Used when restarting an execution to identify which sub-execution needs to be restarted.
     *
     * @param execution the parent execution
     * @param loopTaskRun the Loop task run in the parent execution
     * @return the last restartable sub-execution for that loop task run, if any
     */
    public Optional<Execution> findLastFailingLoopSubExecution(Execution execution, TaskRun loopTaskRun) {
        return executionRepository.findLoopSubExecutions(execution.getTenantId(), execution.getId(), loopTaskRun.getTaskId())
            .stream()
            .filter(sub -> sub.getLoopRun() != null && sub.getLoopRun().taskRunId().equals(loopTaskRun.getId()))
            .filter(sub -> sub.getState().canBeRestarted())
            .max(Comparator.comparingInt(sub -> sub.getLoopRun().index()));
    }

    /**
     * Kill an execution.
     *
     * @return the execution in a KILLING state if not already terminated
     */
    public Execution kill(Execution execution, FlowInterface flow, Optional<State.Type> afterKillState) {
        // We afford the double kill potential (KILLING & afterKillState != null) to ensure we put the afterKillState
        if ((execution.getState().getCurrent() == State.Type.KILLING && afterKillState.isEmpty()) || execution.getState().isTerminated()) {
            return execution;
        }

        Execution newExecution;
        State.Type killingOrAfterKillState = afterKillState.orElse(State.Type.KILLING);
        boolean hasPausedTaskRun = ListUtils.emptyOnNull(execution.getTaskRunList())
            .stream()
            .anyMatch(t -> t.getState().isPaused());
        if (execution.getState().isPaused() || hasPausedTaskRun) {
            // Must be resumed and killed, no need to send killing event to the worker as the execution is not executing anything in it.
            // An edge case can exist where the execution is resumed automatically before we resume it with a killing.
            try {
                newExecution = this.resumeAllPausedForKill(execution, flow);
                newExecution = newExecution.withState(killingOrAfterKillState);
            } catch (Exception e) {
                // if we cannot resume, we set it anyway to killing, so we don't throw
                log.warn("Unable to resume a paused execution before killing it", e);
                newExecution = execution.withState(killingOrAfterKillState);
            }
        } else if (execution.getState().isBreakpoint()) {
            // Taskruns waiting at a breakpoint are never sent to a worker, so back to CREATED they are killed as never-run taskruns by the executor.
            newExecution = execution
                .withTaskRunList(breakpointTaskRunsToCreated(execution))
                .withState(killingOrAfterKillState);
        } else {
            newExecution = execution.withState(killingOrAfterKillState);
        }

        // Because this method is expected to be called by the Executor we can return the Execution
        // immediately without publishing a CrudEvent like it's done on pause/resume method.
        return newExecution;
    }

    /**
     * 在执行终止路径下恢复并终止全部非 {@link Loop} 的 {@link State.Type#PAUSED} 任务运行记录；
     * 若仅存在 {@link Loop} 暂停任务则直接返回父执行本身，交由级联终止逻辑停止对应子执行，且不向父执行发送 {@code RESTARTED} 循环事件。
     *
     * @param execution 待终止的执行实例，不能为 {@code null}
     * @param flow 所属流程定义，不能为 {@code null}
     * @return 更新暂停任务状态后的执行实例副本
     * @throws Exception 流程解析或标记任务状态失败时抛出
     */
    private Execution resumeAllPausedForKill(Execution execution, FlowInterface flow) throws Exception {
        List<TaskRun> pausedTaskRuns = ListUtils.emptyOnNull(execution.getTaskRunList())
            .stream()
            .filter(t -> t.getState().isPaused())
            .toList();

        if (pausedTaskRuns.isEmpty()) {
            return this.resume(execution, flow, State.Type.KILLING, null);
        }

        FlowWithSource flowWithSource = flow instanceof FlowWithSource fws ? fws : flowParsingService.parse(flow, false);
        Execution current = execution;
        boolean resumedNonLoop = false;
        for (TaskRun pausedTaskRun : pausedTaskRuns) {
            Task task = flowWithSource.findTaskByTaskId(pausedTaskRun.getTaskId());
            if (task instanceof Loop) {
                // Loop sub-executions are cascaded separately by ExecutionKilledExecutionMessageHandler#killLoopSubExecutions.
                continue;
            }
            current = this.markAs(current, flowWithSource, pausedTaskRun.getId(), State.Type.KILLING, null, null);
            resumedNonLoop = true;
        }

        if (resumedNonLoop) {
            this.eventPublisher.publishEvent(CrudEvent.of(execution, current));
        }
        return current;
    }

    /**
     * 判断执行实例中是否仍存在处于 {@link State.Type#PAUSED} 状态的任务运行记录。
     *
     * @param execution 待检查的执行实例，不能为 {@code null}
     * @return 至少存在一个 {@link State.Type#PAUSED} 任务时返回 {@code true}，否则返回 {@code false}
     */
    private static boolean hasPausedTaskRun(Execution execution) {
        return ListUtils.emptyOnNull(execution.getTaskRunList())
            .stream()
            .anyMatch(t -> t.getState().isPaused());
    }

    public Execution kill(Execution execution, FlowInterface flow) {
        return this.kill(execution, flow, Optional.empty());
    }

    /**
     * Start the given execution and block the calling thread until it reaches a terminal state, then
     * return the terminal {@link Execution} (with computed flow-level outputs).
     * <p>
     * MUST only be called from a blocking-friendly thread (e.g. {@code TaskExecutors.IO}), never from a
     * worker thread or a Netty event loop: a bounded worker pool blocking on a child execution can
     * deadlock once slots are exhausted.
     * <p>
     * Polls the execution repository rather than the streaming service: a fast execution can terminate
     * before any streaming subscriber is registered for its id. If the timeout elapses (or the calling
     * thread is interrupted) the still-running orphan execution is asked to stop, to avoid a resource leak.
     *
     * @param execution the execution to start
     * @param flow the flow associated with the execution
     * @param timeout the maximum time to wait for the execution to terminate
     * @return the terminal execution
     */
    public Execution runAndWait(Execution execution, Flow flow, Duration timeout) {
        try {
            // wait for the executor to confirm the Create command, then poll until a terminal state
            emitCreateAndAwait(execution);

            return Await.await()
                .atMost(timeout)
                .pollInterval(Duration.ofMillis(100))
                .until(
                    () -> executionRepository.findById(execution.getTenantId(), execution.getId()).orElse(null),
                    terminal -> terminal != null && isFullyTerminated(flow, terminal)
                );
        } catch (RuntimeException e) {
            // timeout, failed confirmation, or interruption: the child execution may still be running on
            // the executor, request its kill so we don't leak a runaway execution.
            requestKill(execution);
            throw e;
        }
    }

    /**
     * Emit a {@link Create} command for the execution and block until the executor confirms it processed
     * the command. Mirrors the start path used by webhook executions but kept here so blocking, repository
     * -polling callers (e.g. the {@code subflow()} function) don't depend on the WebhookService.
     */
    private void emitCreateAndAwait(Execution execution) {
        Optional<String> traceParent = openTelemetry
            .map(OpenTelemetry::getPropagators)
            .map(ContextPropagators::getTextMapPropagator)
            .map(propagator ->
            {
                Map<String, String> carrier = new HashMap<>();
                propagator.inject(io.opentelemetry.context.Context.current(), carrier, Map::put);
                return carrier.get("traceparent");
            });

        Create command = Create.of(new ExecutionId(execution.getTenantId(), execution.getFlowId(), execution.getId(), execution.getFlowRevision()))
            .withKind(execution.getKind())
            .withTrigger(execution.getTrigger())
            .withLabels(execution.getLabels())
            .withInputs(execution.getInputs())
            .withTraceParent(traceParent.orElse(null));

        asyncOperationWaiter.submit(
            execution.getId(),
            operationId ->
            {
                try {
                    executionCommandQueue.emit(command.withOperationId(operationId));
                    eventPublisher.publishEvent(CrudEvent.create(execution));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            },
            asyncOperationsConfiguration.waitTimeout()
        ).block(asyncOperationsConfiguration.waitTimeout());
    }

    private boolean isFullyTerminated(Flow flow, Execution execution) {
        return isTerminated(flow, execution)
            && ListUtils.emptyOnNull(execution.getTaskRunList()).stream().allMatch(taskRun -> taskRun.getState().isTerminated());
    }

    private void requestKill(Execution execution) {
        try {
            killQueue.emit(
                ExecutionKilledExecution.builder()
                    .executionId(execution.getId())
                    .state(ExecutionKilled.State.REQUESTED)
                    .tenantId(execution.getTenantId())
                    .build()
            );
        } catch (Exception e) {
            log.warn("Unable to request kill of orphan execution '{}'", execution.getId(), e);
        }
    }

    /**
     * 按自底向上规则传播终止状态到父容器：仅当父容器下全部已创建的直接子任务均已终态时才将其标为
     * {@link State.Type#KILLED} 并继续向上递归；若仍存在未终态兄弟任务，则最多将父容器标为 {@link State.Type#KILLING}。
     *
     * @param taskRun 已终止的子任务运行记录，不能为 {@code null}
     * @param execution 当前执行实例，不能为 {@code null}
     * @return 更新父容器状态后的执行实例副本
     * @throws InternalException 更新任务运行记录失败时抛出
     */
    public Execution killParentTaskruns(TaskRun taskRun, Execution execution) throws InternalException {
        if (execution.getTaskRunList() == null) {
            return execution;
        }

        Optional<TaskRun> maybeParent = execution.getTaskRunList().stream()
            .filter(tr -> tr.getId().equals(taskRun.getParentTaskRunId()))
            .findFirst();
        // Parent may live in a different execution (e.g., a Loop task run in the parent execution when this is a Loop sub-execution).
        // Skip kill propagation in that case, this is handled directly by killExecution.
        if (maybeParent.isEmpty()) {
            return execution;
        }
        var parentTaskRun = maybeParent.get();
        if (parentTaskRun.getState().isTerminated()) {
            return execution;
        }

        boolean allChildrenTerminated = execution.findChildren(parentTaskRun).stream()
            .allMatch(child -> child.getState().isTerminated());
        Execution newExecution = execution;
        if (allChildrenTerminated) {
            newExecution = newExecution.withTaskRun(parentTaskRun.withStateAndAttempt(State.Type.KILLED));
            if (parentTaskRun.getParentTaskRunId() != null) {
                return killParentTaskruns(parentTaskRun, newExecution);
            }
            return newExecution;
        }

        if (parentTaskRun.getState().getCurrent() != State.Type.KILLING) {
            newExecution = newExecution.withTaskRun(parentTaskRun.withState(State.Type.KILLING));
        }
        return newExecution;
    }

    /**
     * Update the labels of an execution.
     */
    public Execution updateLabels(Execution execution, List<Label> labels) {
        Execution newExecution = execution.withLabels(labels);
        eventPublisher.publishEvent(CrudEvent.of(execution, newExecution));
        return newExecution;
    }

    @Getter
    @SuperBuilder(toBuilder = true)
    public static class PurgeResult {
        @Builder.Default
        private int executionsCount = 0;

        @Builder.Default
        private int taskOutputsCount = 0;

        @Builder.Default
        private int executionOutputsCount = 0;

        @Builder.Default
        private int logsCount = 0;

        @Builder.Default
        private int storagesCount = 0;
    }

    private Set<String> removeWorkerTask(Flow flow, Execution execution, Set<String> taskRunToRestart, Map<String, String> mappingTaskRunId) throws InternalException {
        Set<String> workerTaskRunId = taskRunToRestart
            .stream()
            .filter(throwPredicate(s ->
            {
                TaskRun taskRun = execution.findTaskRunByTaskRunId(s);
                Task task = flow.findTaskByTaskId(taskRun.getTaskId());
                return (task instanceof WorkingDirectory);
            }))
            .collect(Collectors.toSet());

        GraphCluster graphCluster = GraphUtils.of(flow, execution);

        return GraphUtils.successors(graphCluster, workerTaskRunId)
            .stream()
            .filter(task -> task instanceof AbstractGraphTask)
            .map(task -> (AbstractGraphTask) task)
            .filter(task -> task.getTaskRun() != null)
            .filter(s -> !workerTaskRunId.contains(s.getTaskRun().getId()))
            .map(s -> mappingTaskRunId.get(s.getTaskRun().getId()))
            .collect(Collectors.toSet());
    }

    private Set<String> getAncestors(Execution execution, TaskRun taskRun) {
        return Stream
            .concat(
                execution
                    .findParents(taskRun)
                    .stream(),
                Stream.of(taskRun)
            )
            .map(TaskRun::getId)
            .collect(Collectors.toSet());
    }

    private Map<String, String> mapTaskRunId(Execution execution, boolean keep) {
        return execution
            .getTaskRunList()
            .stream()
            .map(
                t -> new AbstractMap.SimpleEntry<>(
                    t.getId(),
                    keep ? t.getId() : IdUtils.create()
                )
            )
            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private TaskRun mapTaskRun(
        Flow flow,
        TaskRun originalTaskRun,
        Map<String, String> mappingTaskRunId,
        String newExecutionId,
        State.Type newStateType,
        Boolean toRestart) throws InternalException {
        State alterState;
        if (Boolean.TRUE.equals(originalTaskRun.getDynamic())) {
            // dynamic task runs (task runs from dynamic worker task results) are fake task runs,
            // we cannot get their corresponding task so we blidinly translate them to the new state.
            alterState = originalTaskRun.withState(newStateType).getState();
        } else {
            Task task = flow.findTaskByTaskId(originalTaskRun.getTaskId());
            if (!task.isFlowable() || task instanceof WorkingDirectory || task instanceof LoopUntil || task instanceof Loop) {
                // The current task run is the reference task run, its default state will be newState.
                alterState = originalTaskRun.withState(newStateType).getState();
            } else {
                // The current task run is an ascendant of the reference task run
                alterState = originalTaskRun.withState(State.Type.RUNNING).getState();
            }
        }

        return originalTaskRun
            .forChildExecution(
                mappingTaskRunId,
                newExecutionId,
                toRestart ? alterState : null
            );
    }

    private Set<String> taskRunWithAncestors(Execution execution, List<TaskRun> taskRuns) {
        return taskRuns
            .stream()
            .flatMap(throwFunction(taskRun -> this.getAncestors(execution, taskRun).stream()))
            .collect(Collectors.toSet());
    }

    /**
     * This method is used to retrieve previous existing execution
     *
     * @param retry The retry define in the flow of the failed execution
     * @param execution The failed execution
     * @return The next retry date, null if maxAttempt || maxDuration is reached
     */
    public Instant nextRetryDate(AbstractRetry retry, Execution execution) {
        if (retry.getMaxAttempts() != null && execution.getMetadata().getAttemptNumber() >= retry.getMaxAttempts()) {

            return null;
        }

        Instant base = execution.getState().maxDate();
        Instant originalCreatedDate = execution.getMetadata().getOriginalCreatedDate();
        Instant nextDate = retry.nextRetryDate(execution.getMetadata().getAttemptNumber(), base);

        if (retry.getMaxDuration() != null && nextDate.isAfter(originalCreatedDate.plus(retry.getMaxDuration()))) {

            return null;
        }

        return nextDate;
    }

    /**
     * Force run the execution, it must be in a non-terminal state.
     * - CREATED executions will be moved to RUNNING
     * - PAUSED executions will be resumed
     * All other non-terminated states will be no-op.
     */
    public Execution forceRun(Execution execution, Flow flow) throws Exception {
        if (execution.getState().isTerminated()) {
            throw new IllegalArgumentException("Only non terminated executions can be forced run.");
        }

        Execution newExecution = execution;
        if (execution.getState().isCreated()) {
            newExecution = execution.withState(State.Type.RUNNING);
        }


        if (execution.getState().getCurrent() == State.Type.PAUSED) {
            // we return directly as resume already send an UPDATE event
            return resume(execution, flow, State.Type.RUNNING, null);
        }

        // for all other states, we just return the same execution,
        // it will be resent to the queue and forced re-processed.
        eventPublisher.publishEvent(CrudEvent.of(execution, newExecution));
        return newExecution;
    }

    /**
     * Remove true if the execution is terminated, including afterExecution tasks if it's not a loop execution.
     */
    public boolean isTerminated(Flow flow, Execution execution) {
        if (!execution.getState().isTerminated()) {
            return false;
        }

        // only process after execution tasks if not a loop execution
        if (execution.getKind() != ExecutionKind.LOOP) {
            List<ResolvedTask> afterExecution = resolveAfterExecutionTasks(flow);
            return execution.isTerminated(afterExecution);
        } else {
            // for loop executions, if the execution is terminated, there is nothing else to check
            return true;
        }
    }

    /**
     * Resolve afterExecution tasks from a flow definition.
     */
    public List<ResolvedTask> resolveAfterExecutionTasks(Flow flow) {
        if (flow == null || flow.getAfterExecution() == null) {
            return Collections.emptyList();
        }

        return flow.getAfterExecution().stream()
            .map(ResolvedTask::of)
            .toList();
    }

    /**
     * Resume an execution suspended at a breakpoint.
     *
     * @throws IllegalArgumentException if the execution is not suspended in a breakpoint
     */
    public Execution resumeFromBreakpoint(Execution execution, Optional<String> breakpoints) {
        if (!execution.getState().isBreakpoint()) {
            throw new IllegalArgumentException("Execution is not suspended");
        }
        if (ListUtils.isEmpty(execution.getBreakpoints())) {
            throw new IllegalArgumentException("Execution has no breakpoint");
        }

        // continue the execution: SUSPENDED taskrun will go back to CREATED, so the executor will send them to the WORKER
        Execution resumed = execution.withState(State.Type.RUNNING)
            .withTaskRunList(breakpointTaskRunsToCreated(execution))
            .withBreakpoints(breakpoints.map(s -> Arrays.stream(s.split(",")).map(Breakpoint::of).toList()).orElse(null));

        eventPublisher.publishEvent(CrudEvent.of(execution, resumed));
        return resumed;
    }

    private static List<TaskRun> breakpointTaskRunsToCreated(Execution execution) {
        return execution.getTaskRunList().stream()
            .map(taskRun -> taskRun.getState().isBreakpoint() ? taskRun.withState(State.Type.CREATED) : taskRun)
            .toList();
    }

    /**
     * Change the state of an execution.
     */
    public Execution changeState(Execution execution, State.Type newState) {
        Execution changed = execution.withState(newState);
        eventPublisher.publishEvent(CrudEvent.of(execution, changed));
        return changed;
    }

}
