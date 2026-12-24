package org.flow.core.runtime.model;

/**
 * 持久化并发凭据，承载 PostgreSQL 系统隐藏列 {@code xmin::text}。
 * 本类型仅用于仓储层与协调器执行无锁 CAS 校验，不得进入业务领域对象或对外 API 契约。
 *
 * @param xmin PostgreSQL 行版本标识文本；不能为 {@code null} 或空白
 */
public record Snapshot(String xmin) {
    /**
     * 紧凑构造方法，校验 {@code xmin} 非空且非空白。
     *
     * @param xmin PostgreSQL {@code xmin::text} 值；不能为 {@code null} 或空白
     * @throws IllegalArgumentException 当 {@code xmin} 为 {@code null} 或空白时抛出
     */
    public Snapshot {
        if (xmin == null || xmin.isBlank()) {
            throw new IllegalArgumentException("xmin must not be blank");
        }
    }

    /**
     * 根据 PostgreSQL {@code xmin::text} 值创建持久化并发快照凭据。
     *
     * @param xmin PostgreSQL {@code xmin::text} 值；不能为 {@code null} 或空白
     * @return 不可变的 {@link Snapshot} 实例
     * @throws IllegalArgumentException 当 {@code xmin} 为 {@code null} 或空白时抛出
     */
    public static Snapshot from(String xmin) {
        return new Snapshot(xmin);
    }
}
