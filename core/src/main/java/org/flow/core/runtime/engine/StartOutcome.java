package org.flow.core.runtime.engine;

import java.util.Objects;

import org.flow.core.models.executions.Execution;

/**
 * {@link ExecutionStartCoordinator#startSync(StartRequest)} 的同步启动结果。
 *
 * @param execution 创建或命中的领域执行实例对象；不能为 {@code null}
 * @param duplicatedIgnored 为 {@code true} 表示幂等触发编号已存在且本次重复触发被静默吸收；
 *                          为 {@code false} 表示本次新建实例落库成功
 */
public record StartOutcome(Execution execution, boolean duplicatedIgnored) {
    /**
     * 紧凑构造方法，校验领域执行对象非空。
     *
     * @param execution 领域执行对象；不能为 {@code null}
     * @param duplicatedIgnored 是否为幂等吸收的重复请求
     * @throws NullPointerException 当 {@code execution} 为 {@code null} 时抛出
     */
    public StartOutcome {
        Objects.requireNonNull(execution, "execution must not be null");
    }

    /**
     * 创建启动结果实例。外部调用方必须通过本工厂或语义工厂构造，不得直接调用构造方法。
     *
     * @param execution 领域执行对象；不能为 {@code null}
     * @param duplicatedIgnored 是否为幂等吸收的重复请求
     * @return 不可变的 {@link StartOutcome} 实例
     */
    public static StartOutcome from(Execution execution, boolean duplicatedIgnored) {
        return new StartOutcome(execution, duplicatedIgnored);
    }

    /**
     * 创建新建成功结果（{@code duplicatedIgnored = false}）。
     *
     * @param execution 新建落库的领域执行对象；不能为 {@code null}
     * @return 不可变的 {@link StartOutcome} 实例
     */
    public static StartOutcome created(Execution execution) {
        return from(execution, false);
    }

    /**
     * 创建幂等重复吸收结果（{@code duplicatedIgnored = true}）。
     *
     * @param existing 已存在的领域执行对象；不能为 {@code null}
     * @return 不可变的 {@link StartOutcome} 实例
     */
    public static StartOutcome duplicated(Execution existing) {
        return from(existing, true);
    }
}
