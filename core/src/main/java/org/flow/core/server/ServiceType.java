package org.flow.core.server;

import com.fasterxml.jackson.annotation.JsonCreator;

import org.flow.core.utils.Enums;

/**
 * Supported Flow's service types.
 */
public enum ServiceType {
    EXECUTOR,
    SCHEDULER,
    WORKER,
    INVALID;

    /**
     * 判断当前角色类型是否为 Worker，用于失活检测时决定是否重投运行中任务。
     *
     * @return 为 {@link #WORKER} 时返回 {@code true}
     */
    public boolean isWorker() {
        return this == WORKER;
    }

    @JsonCreator
    public static ServiceType fromString(final String value) {
        try {
            return Enums.getForNameIgnoreCase(value, ServiceType.class, INVALID);
        } catch (IllegalArgumentException e) {
            return INVALID;
        }
    }
}
