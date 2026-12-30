package org.flow.core.models.tasks;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.flow.core.validations.DurationMin;
import org.slf4j.event.Level;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import org.flow.core.exceptions.IllegalVariableEvaluationException;
import org.flow.plugin.api.annotations.Plugin;
import org.flow.plugin.api.annotations.PluginProperty;
import org.flow.core.models.assets.AssetsDeclaration;
import org.flow.core.models.executions.TaskRun;
import org.flow.core.models.property.Property;
import org.flow.core.models.tasks.retrys.AbstractRetry;
import org.flow.core.runners.RunContext;
import org.flow.plugin.core.flow.WorkingDirectory;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.annotation.Nullable;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import static org.flow.core.utils.Rethrow.throwFunction;

@SuperBuilder(toBuilder = true)
@Getter
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_DEFAULT)
@Plugin
abstract public class Task implements TaskInterface {
    /**
     * Maximum length of a task id. Enforced for flow-authored tasks by the {@code @Size} constraint
     * below, and used to truncate runtime-generated task ids (e.g. dbt node ids) before they are
     * persisted as {@code task_id} in the log store.
     */
    public static final int ID_MAX_LENGTH = 256;

    /** 插件声明默认允许失败语义的标准标签名（未显式指定 {@code allowFailure} 时默认生效）。 */
    public static final String TAG_ALLOW_FAILURE_DEFAULT = "allow-failure-default";

    private static final ClassValue<Boolean> ALLOW_FAILURE_DEFAULT_CACHE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            Plugin plugin = type.getAnnotation(Plugin.class);
            if (plugin == null || plugin.tags() == null) {
                return Boolean.FALSE;
            }
            for (String tag : plugin.tags()) {
                if (TAG_ALLOW_FAILURE_DEFAULT.equals(tag)) {
                    return Boolean.TRUE;
                }
            }
            return Boolean.FALSE;
        }
    };

    @Size(max = ID_MAX_LENGTH, message = "Task id must be at most " + ID_MAX_LENGTH + " characters")
    protected String id;

    protected String type;

    @PluginProperty(hidden = true, group = "advanced")
    protected String version;

    @PluginProperty(hidden = true, group = "advanced")
    private String description;

    // implementation = Object.class prevents the Micronaut OpenAPI annotation processor from following
    // the @JsonSubTypes on AbstractRetry, which causes a PostponeToNextRoundException at compile time
    // due to the Micronaut constraint validators on the concrete retry subtypes (Constant, Exponential, Random).
    @Schema(title = "Retry", description = "Retry policy applied when the task fails.", implementation = Object.class)
    @Valid
    @PluginProperty(hidden = true, group = "reliability")
    protected AbstractRetry retry;

    @PluginProperty(hidden = true, group = "execution")
    protected Property<@DurationMin(min = "PT0.001S", message = "must be a positive duration") Duration> timeout;

    @Builder.Default
    @PluginProperty(hidden = true, group = "execution")
    protected Boolean disabled = false;

    @Valid
    @PluginProperty(hidden = true, group = "execution")
    @Schema(description = "Routing requirements (tags + fallback) for this task.")
    private WorkerSelector workerSelector;

    @PluginProperty(hidden = true, group = "advanced")
    @Schema(
        description = "Identifiers of `enforcement: REFERENCE` governance policies to attach to this task and everything nested under it (Enterprise Edition; ignored in the open-source edition)."
    )
    private List<String> policyRefs;

    @PluginProperty(hidden = true, group = "logging")
    private Level logLevel;

    @PluginProperty(hidden = true, group = "reliability")
    @Getter(AccessLevel.NONE)
    private Boolean allowFailure;

    @Builder.Default
    @PluginProperty(hidden = true, group = "logging")
    private boolean logToFile = false;

    @Builder.Default
    @PluginProperty(hidden = true, group = "reliability", dynamic = true)
    private String runIf = "true";

    @Builder.Default
    @PluginProperty(hidden = true, group = "reliability")
    private boolean allowWarning = false;

    @PluginProperty(hidden = true, group = "advanced")
    @Valid
    private Cache taskCache;

    @PluginProperty(group = "advanced")
    @Valid
    @Nullable
    @Schema(
        description = "Assets this task consumes as inputs or produces as outputs, for lineage tracking and the asset graph (Enterprise Edition). A flow declaring this property on a task is rejected in the open-source edition."
    )
    private AssetsDeclaration assets;

    public Optional<Task> findById(String id) {
        if (this.getId().equals(id)) {
            return Optional.of(this);
        }

        if (this.isFlowable()) {
            Optional<Task> childs = ((FlowableTask<?>) this).allChildTasks()
                .stream()
                .map(t -> t.findById(id))
                .filter(Optional::isPresent)
                .map(Optional::get)
                .findFirst();

            if (childs.isPresent()) {
                return childs;
            }
        }

        return Optional.empty();
    }

    public Optional<Task> findById(String id, RunContext runContext, TaskRun taskRun) throws IllegalVariableEvaluationException {
        if (this.getId().equals(id)) {
            return Optional.of(this);
        }

        if (this.isFlowable()) {
            Optional<Task> childs = ((FlowableTask<?>) this).childTasks(runContext, taskRun)
                .stream()
                .map(throwFunction(resolvedTask -> resolvedTask.getTask().findById(id, runContext, taskRun)))
                .filter(Optional::isPresent)
                .map(Optional::get)
                .findFirst();

            if (childs.isPresent()) {
                return childs;
            }
        }

        if (this.isFlowable() && ((FlowableTask<?>) this).getErrors() != null) {
            Optional<Task> errorChilds = ((FlowableTask<?>) this).getErrors()
                .stream()
                .map(throwFunction(task -> task.findById(id, runContext, taskRun)))
                .filter(Optional::isPresent)
                .map(Optional::get)
                .findFirst();

            if (errorChilds.isPresent()) {
                return errorChilds;
            }
        }

        return Optional.empty();
    }

    /**
     * 判断当前步骤是否允许失败：显式配置（含显式 {@code false}）优先；未显式配置时，
     * 若插件类声明了 {@link #TAG_ALLOW_FAILURE_DEFAULT} 标签则默认返回 {@code true}，否则返回 {@code false}。
     *
     * @return 允许失败返回 {@code true}
     */
    public boolean isAllowFailure() {
        if (this.allowFailure != null) {
            return this.allowFailure.booleanValue();
        }
        return ALLOW_FAILURE_DEFAULT_CACHE.get(this.getClass()).booleanValue();
    }

    @JsonIgnore
    public boolean isFlowable() {
        return this instanceof FlowableTask;
    }

    @JsonIgnore
    public boolean isSendToWorkerTask() {
        return !(this instanceof FlowableTask) || this instanceof WorkingDirectory;
    }

}
