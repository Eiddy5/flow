package org.flow.core.runtime.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 循环子执行元数据，携带当前循环帧及完整祖先栈，用于支撑多层嵌套 {@code Loop} 上下文穿透与 {@code Loop × Pause} 寻址。
 *
 * @param parentExecutionId 直接父执行实例编号；不能为 {@code null} 或空白
 * @param taskId 派生当前循环子执行的循环步骤标识；不能为 {@code null} 或空白
 * @param taskRunId 派生当前循环子执行的父步骤运行记录标识；不能为 {@code null} 或空白
 * @param index 当前迭代在集合中的 0 基下标；不能小于 0
 * @param key 当前迭代对应的键（Map 迭代时有值）；允许为 {@code null}
 * @param value 当前迭代元素序列化字符串；允许为 {@code null}
 * @param parents 从最外层到直接外层的祖先循环帧列表；防御性复制为不可变列表
 */
public record LoopRunMeta(
    String parentExecutionId,
    String taskId,
    String taskRunId,
    int index,
    String key,
    String value,
    List<Ancestor> parents
) {
    /**
     * 紧凑构造方法，校验必填标识与下标并将祖先栈防御性复制为不可变列表。
     *
     * @param parentExecutionId 直接父执行实例编号；不能为 {@code null} 或空白
     * @param taskId 循环步骤标识；不能为 {@code null} 或空白
     * @param taskRunId 父步骤运行记录标识；不能为 {@code null} 或空白
     * @param index 当前迭代 0 基下标；必须大于等于 0
     * @param key 当前迭代键；允许为 {@code null}
     * @param value 当前迭代值；允许为 {@code null}
     * @param parents 祖先帧列表；允许为 {@code null}，将被复制为不可变列表
     * @throws IllegalArgumentException 当必填标识为空白或 {@code index < 0} 时抛出
     */
    public LoopRunMeta {
        if (parentExecutionId == null || parentExecutionId.isBlank()) {
            throw new IllegalArgumentException("parentExecutionId must not be blank");
        }
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        if (taskRunId == null || taskRunId.isBlank()) {
            throw new IllegalArgumentException("taskRunId must not be blank");
        }
        if (index < 0) {
            throw new IllegalArgumentException("index must be >= 0");
        }
        parents = parents == null ? List.of() : List.copyOf(parents);
    }

    /**
     * 创建循环子执行元数据实例。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
     *
     * @param parentExecutionId 直接父执行实例编号；不能为 {@code null} 或空白
     * @param taskId 循环步骤标识；不能为 {@code null} 或空白
     * @param taskRunId 父步骤运行记录标识；不能为 {@code null} 或空白
     * @param index 当前迭代 0 基下标；必须大于等于 0
     * @param key 当前迭代键；允许为 {@code null}
     * @param value 当前迭代值；允许为 {@code null}
     * @param parents 祖先帧列表；允许为 {@code null}
     * @return 不可变的 {@link LoopRunMeta} 实例
     */
    public static LoopRunMeta from(
        String parentExecutionId,
        String taskId,
        String taskRunId,
        int index,
        String key,
        String value,
        List<Ancestor> parents
    ) {
        return new LoopRunMeta(parentExecutionId, taskId, taskRunId, index, key, value, parents);
    }

    /**
     * 返回当前循环嵌套深度（顶层循环为 1，每嵌套一层加 1）。
     *
     * @return 当前循环嵌套深度，始终大于等于 1
     */
    public int depth() {
        return parents.size() + 1;
    }

    /**
     * 在当前循环帧基础上压栈派生下一层嵌套循环元数据。
     *
     * @param childParentExecutionId 下一层循环的直接父执行实例编号；不能为 {@code null} 或空白
     * @param childTaskId 下一层循环步骤标识；不能为 {@code null} 或空白
     * @param childTaskRunId 下一层循环父步骤运行记录标识；不能为 {@code null} 或空白
     * @param childIndex 下一层迭代 0 基下标；必须大于等于 0
     * @param childKey 下一层迭代键；允许为 {@code null}
     * @param childValue 下一层迭代值；允许为 {@code null}
     * @return 包含当前帧作为最新祖先的下一层 {@link LoopRunMeta}
     */
    public LoopRunMeta pushChild(
        String childParentExecutionId,
        String childTaskId,
        String childTaskRunId,
        int childIndex,
        String childKey,
        String childValue
    ) {
        List<Ancestor> nextParents = new ArrayList<>(parents.size() + 1);
        nextParents.addAll(parents);
        nextParents.add(Ancestor.from(parentExecutionId, taskId, taskRunId, index, key, value));
        return from(
            childParentExecutionId,
            childTaskId,
            childTaskRunId,
            childIndex,
            childKey,
            childValue,
            nextParents
        );
    }

    /**
     * 祖先循环帧不可变描述，用于保留每一层外层循环的寻址与迭代变量。
     *
     * @param executionId 外层循环关联的父执行实例编号；不能为 {@code null} 或空白
     * @param taskId 外层循环步骤标识；不能为 {@code null} 或空白
     * @param taskRunId 外层循环父步骤运行记录标识；不能为 {@code null} 或空白
     * @param index 外层循环迭代 0 基下标；必须大于等于 0
     * @param key 外层循环迭代键；允许为 {@code null}
     * @param value 外层循环迭代值；允许为 {@code null}
     */
    public record Ancestor(
        String executionId,
        String taskId,
        String taskRunId,
        int index,
        String key,
        String value
    ) {
        /**
         * 紧凑构造方法，校验外层循环帧的必填字段与下标合法性。
         *
         * @param executionId 外层执行实例编号；不能为 {@code null} 或空白
         * @param taskId 外层循环步骤标识；不能为 {@code null} 或空白
         * @param taskRunId 外层步骤运行记录标识；不能为 {@code null} 或空白
         * @param index 迭代 0 基下标；必须大于等于 0
         * @param key 迭代键；允许为 {@code null}
         * @param value 迭代值；允许为 {@code null}
         * @throws IllegalArgumentException 当必填标识为空白或 {@code index < 0} 时抛出
         */
        public Ancestor {
            if (executionId == null || executionId.isBlank()) {
                throw new IllegalArgumentException("executionId must not be blank");
            }
            if (taskId == null || taskId.isBlank()) {
                throw new IllegalArgumentException("taskId must not be blank");
            }
            if (taskRunId == null || taskRunId.isBlank()) {
                throw new IllegalArgumentException("taskRunId must not be blank");
            }
            if (index < 0) {
                throw new IllegalArgumentException("index must be >= 0");
            }
        }

        /**
         * 创建祖先循环帧实例。外部调用方必须通过本工厂方法构造，不得直接调用构造方法。
         *
         * @param executionId 外层执行实例编号；不能为 {@code null} 或空白
         * @param taskId 外层循环步骤标识；不能为 {@code null} 或空白
         * @param taskRunId 外层步骤运行记录标识；不能为 {@code null} 或空白
         * @param index 迭代 0 基下标；必须大于等于 0
         * @param key 迭代键；允许为 {@code null}
         * @param value 迭代值；允许为 {@code null}
         * @return 不可变的 {@link Ancestor} 实例
         */
        public static Ancestor from(
            String executionId,
            String taskId,
            String taskRunId,
            int index,
            String key,
            String value
        ) {
            return new Ancestor(executionId, taskId, taskRunId, index, key, value);
        }
    }
}
