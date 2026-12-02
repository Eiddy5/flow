package org.flow.core.storages;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.common.annotations.VisibleForTesting;

import org.flow.core.models.executions.Execution;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.flows.FlowId;
import org.flow.core.utils.Hashing;
import org.flow.core.utils.Slugify;

import jakarta.annotation.Nullable;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;

/**
 * Context used for storing and retrieving data from Flow's internal storage.
 */
@Getter
public class StorageContext {

    public static final String FLOW_SCHEME = "flow";
    public static final String FLOW_PROTOCOL = FLOW_SCHEME + "://";
    public static final String PREFIX_MESSAGES = "/_messages";

    /** Per-flow subdir that holds execution storage. */
    public static final String EXECUTIONS_DIR_NAME = "executions";

    /** Prefix of flow-level metadata directories ({@code _trigger_state}, for example). */
    public static final String RESERVED_METADATA_DIR_PREFIX = "_";

    // /{flow-id}
    static final String PREFIX_FORMAT_FLOWS = "/%s";
    // /{flow-id}/executions/{execution-id}
    static final String PREFIX_FORMAT_EXECUTIONS = "/%s/executions/%s";
    // /{flow-id}/executions/{execution-id}/tasks/{task-id}/{task-run-id}
    static final String PREFIX_FORMAT_TASK = "/%s/executions/%s/tasks/%s/%s";
    // /{flow-id}/executions/{execution-id}/trigger/{trigger-id}
    static final String PREFIX_FORMAT_TRIGGER = "/%s/executions/%s/trigger/%s";
    // /{flow-id}/executions/{execution-id}/inputs/{input-name}/{file-name}
    static final String PREFIX_FORMAT_INPUTS = "/%s/executions/%s/inputs/%s/%s";
    // /{flow-id}/{cache-id}/cache/{object-id}/cache.zip
    static final String PREFIX_FORMAT_CACHE_OBJECT = "/%s/%s/cache/%s/cache.zip";
    // /{flow-id}/{cache-id}/cache/cache.zip
    static final String PREFIX_FORMAT_CACHE = "/%s/%s/cache/cache.zip";

    /**
     * {@code flow:///} — tenant storage root, flow dirs as direct children.
     */
    public static URI tenantRootUri() {
        return URI.create(FLOW_PROTOCOL + "/");
    }

    /**
     * {@code flow:///<flow-slug>/} — flow root directory.
     */
    public static URI flowRootUri(@NotNull String flowId) {
        Objects.requireNonNull(flowId, "flowId");
        return URI.create(FLOW_PROTOCOL + "/" + Slugify.of(flowId) + "/");
    }

    /**
     * {@code flow:///<flow-slug>/executions/} — a flow's executions subdir.
     */
    public static URI executionsRootUri(@NotNull String flowId) {
        Objects.requireNonNull(flowId, "flowId");
        return URI.create(FLOW_PROTOCOL + "/" + Slugify.of(flowId) + "/" + EXECUTIONS_DIR_NAME + "/");
    }

    /**
     * Factory method for constructing a new {@link StorageContext} scoped to a given {@link TaskRun}.
     */
    public static StorageContext forTask(TaskRun taskRun) {
        return new StorageContext.Task(
            taskRun.getTenantId(),
            taskRun.getFlowId(),
            taskRun.getExecutionId(),
            taskRun.getTaskId(),
            taskRun.getId(),
            taskRun.getValue()
        );
    }

    /**
     * Factory method for constructing a new {@link StorageContext} scoped to a given {@link FlowId}.
     */
    public static StorageContext forFlow(FlowId flow) {
        return new StorageContext(flow.getTenantId(), flow.getId());
    }

    /**
     * Factory method for constructing a new {@link StorageContext} scoped to a given {@link Execution}.
     */
    public static StorageContext forExecution(Execution execution) {
        return forExecution(execution.getTenantId(), execution.getFlowId(), execution.getId());
    }

    /**
     * Factory method for constructing a new {@link StorageContext} scoped to a given Execution.
     */
    public static StorageContext forExecution(@Nullable String tenantId,
        String flowId,
        String executionId) {
        return new StorageContext(tenantId, flowId, executionId);
    }

    /**
     * Factory method for constructing a new {@link StorageContext} scoped to a given {@link Execution} and input.
     */
    public static StorageContext.Input forInput(Execution execution,
        String inputName,
        String fileName) {
        return new StorageContext.Input(execution.getTenantId(), execution.getFlowId(), execution.getId(), inputName, fileName);
    }

    /**
     * Factory method for constructing a new {@link StorageContext} scoped to a given Task.
     */
    public static StorageContext.Task forTask(@Nullable String tenantId,
        String flowId,
        String executionId,
        String taskId,
        String taskRunId,
        @Nullable String taskRunValue) {
        return new StorageContext.Task(tenantId, flowId, executionId, taskId, taskRunId, taskRunValue);
    }

    /**
     * Factory method for constructing a new {@link StorageContext} scoped to a given Trigger.
     */
    public static StorageContext.Trigger forTrigger(@Nullable String tenantId,
        String flowId,
        String executionId,
        String triggerId) {
        return new StorageContext.Trigger(tenantId, flowId, executionId, triggerId);
    }

    private final String tenantId;
    private final String flowId;
    private final String executionId;

    @VisibleForTesting
    public StorageContext() {
        this.tenantId = null;
        this.flowId = null;
        this.executionId = null;
    }

    private StorageContext(final @Nullable String tenantId,
        final String flowId) {
        this.tenantId = tenantId;
        this.flowId = Objects.requireNonNull(flowId, "flowId cannot be null");
        this.executionId = null;
    }

    private StorageContext(final @Nullable String tenantId,
        final String flowId,
        final String executionId) {
        this.tenantId = tenantId;
        this.flowId = Objects.requireNonNull(flowId, "flowId cannot be null");
        this.executionId = Objects.requireNonNull(executionId, "executionId cannot be null");
    }

    public static Optional<String> extractExecutionId(URI path) {
        Pattern pattern = Pattern.compile("^/([^/]+)/executions/([^/]+)/", Pattern.CASE_INSENSITIVE);
        Matcher matcher = pattern.matcher(path.getPath());

        if (!matcher.find() || matcher.group(2).isEmpty()) {
            return Optional.empty();
        }

        return Optional.of(matcher.group(2));
    }

    /**
     * Gets the storage URI of the given cacheID, and optionally the given objectID.
     *
     * @param cacheId the ID of the cache.
     * @param objectId the ID object cached object (optional).
     * @return the URI
     */
    public URI getCacheURI(final String cacheId, @Nullable final String objectId) {
        Objects.requireNonNull(cacheId, "Cannot create URI with id null");

        final String prefix;
        if (objectId == null) {
            prefix = String.format(
                PREFIX_FORMAT_CACHE,
                Slugify.of(getFlowId()),
                Slugify.of(cacheId)
            );
        } else {
            String hashedObjectId = Hashing.hashToString(objectId);
            prefix = String.format(
                PREFIX_FORMAT_CACHE_OBJECT,
                Slugify.of(getFlowId()),
                Slugify.of(cacheId),
                hashedObjectId
            );
        }
        return URI.create(prefix);
    }

    /**
     * Gets the storage prefix for the given state store ID.
     *
     * @param id the primary ID of the state.
     * @param value the secondary ID (e.g., the runTaskValue).
     * @return the storage prefix.
     */
    public String getStateStorePrefix(String id, String value) {
        ArrayList<String> paths = new ArrayList<>(List.of(Slugify.of(getFlowId()), "states"));

        if (id != null) {
            paths.add(id);
        }

        if (value != null) {
            paths.add(Hashing.hashToString(value));
        }

        return "/" + String.join("/", paths);
    }

    /**
     * Gets the base storage URI for the current {@link FlowId}.
     *
     * @return the {@link URI}.
     */
    public URI getFlowStorageURI() {
        try {
            var prefix = String.format(PREFIX_FORMAT_FLOWS, Slugify.of(getFlowId()));
            return new URI("//" + prefix);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /**
     * Gets the base storage URI for the current {@link Execution}.
     *
     * @return the {@link URI}.
     */
    public URI getExecutionStorageURI() {
        return getExecutionStorageURI(null);
    }

    /**
     * Gets the base storage URI for the current {@link Execution}.
     *
     * @param scheme The scheme name.
     * @return the {@link URI}.
     */
    public URI getExecutionStorageURI(@Nullable String scheme) {
        try {
            var schemePrefix = Optional.ofNullable(scheme)
                .map(s -> s.endsWith("://") ? s : s + "://")
                .orElse("//");

            var prefix = String.format(
                PREFIX_FORMAT_EXECUTIONS,
                Slugify.of(flowId),
                executionId
            );
            return new URI(schemePrefix + prefix);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /**
     * Gets the base storage URI for this context.
     *
     * @return the {@link URI}.
     */
    public URI getContextStorageURI() {
        return getExecutionStorageURI();
    }

    /**
     * {@inheritDoc}
     **/
    @Override
    public String toString() {
        return "StorageContext::Execution";
    }

    /**
     * A storage context scoped to a Task.
     */
    @Getter
    public static class Task extends StorageContext {

        private final String taskId;
        private final String taskRunId;
        private final String taskRunValue;

        private Task(final String tenantId,
            final String flowId,
            final String executionId,
            final String taskId,
            final String taskRunId,
            @Nullable final String taskRunValue) {
            super(tenantId, flowId, executionId);
            this.taskId = Objects.requireNonNull(taskId, "taskID cannot be null");
            this.taskRunId = Objects.requireNonNull(taskRunId, "taskRunID cannot be null");
            this.taskRunValue = taskRunValue;
        }

        /**
         * {@inheritDoc}
         **/
        @Override
        public URI getContextStorageURI() {
            try {
                var prefix = String.format(
                    PREFIX_FORMAT_TASK,
                    Slugify.of(getFlowId()),
                    getExecutionId(),
                    Slugify.of(getTaskId()),
                    getTaskRunId()
                );
                return new URI("//" + prefix);
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException(e);
            }
        }

        /**
         * {@inheritDoc}
         **/
        @Override
        public String toString() {
            return "StorageContext::Task";
        }
    }

    /**
     * A storage context scoped to a Trigger.
     */
    @Getter
    public static class Trigger extends StorageContext {

        private final String triggerId;

        private Trigger(final String tenantId,
            final String flowId,
            final String executionId,
            final String triggerId) {
            super(tenantId, flowId, executionId);
            this.triggerId = Objects.requireNonNull(triggerId, "triggerId cannot be null");
        }

        /**
         * {@inheritDoc}
         **/
        @Override
        public URI getContextStorageURI() {
            try {
                String prefix = String.format(
                    PREFIX_FORMAT_TRIGGER,
                    Slugify.of(getFlowId()),
                    getExecutionId(),
                    Slugify.of(getTriggerId())
                );
                return new URI("//" + prefix);
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException(e);
            }
        }

        /**
         * {@inheritDoc}
         **/
        @Override
        public String toString() {
            return "StorageContext::Trigger";
        }
    }

    /**
     * A storage context scoped to an Execution Input.
     */
    @Getter
    public static class Input extends StorageContext {

        private final String inputName;
        private final String fileName;

        private Input(final String tenantId,
            final String flowId,
            final String executionId,
            final String inputName,
            final String fileName) {
            super(tenantId, flowId, executionId);
            this.inputName = Objects.requireNonNull(inputName, "inputName cannot be null");
            this.fileName = Objects.requireNonNull(fileName, "fileName cannot be null");
        }

        /**
         * {@inheritDoc}
         **/
        @Override
        public URI getContextStorageURI() {
            try {
                var prefix = String.format(
                    PREFIX_FORMAT_INPUTS,
                    Slugify.of(getFlowId()),
                    getExecutionId(),
                    inputName,
                    fileName
                );
                return new URI("//" + prefix);
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException(e);
            }
        }

        /**
         * {@inheritDoc}
         **/
        @Override
        public String toString() {
            return "StorageContext::Input";
        }
    }
}
