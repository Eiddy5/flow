package org.flow.http.plugins.fixture;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import org.flow.core.models.tasks.RunnableTask;
import org.flow.core.models.tasks.Task;
import org.flow.core.models.tasks.VoidOutput;
import org.flow.core.runners.RunContext;
import org.flow.plugin.api.annotations.Plugin;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
@Schema(
    title = "Hidden Tagged Task",
    description = "Test task with tags but default exposed=false."
)
@Plugin(
    tags = { "internal-only", "Action" }
)
public class HiddenTaggedTask extends Task implements RunnableTask<VoidOutput> {

    /**
     * 测试任务空执行入口，仅用于插件目录过滤验证。
     *
     * @param runContext Flow 运行上下文
     * @return 固定返回 {@code null}
     */
    @Override
    public VoidOutput run(RunContext runContext) {
        return null;
    }
}
