package org.flow.core.queues;

import org.flow.core.models.HasUID;

import jakarta.inject.Singleton;

@Singleton
public class QueueService {

    /**
     * 读取队列消息的业务键，用于路由和去重。
     *
     * @param object 待投递的队列消息；必须实现 {@link HasUID}
     * @return 消息的业务键
     * @throws IllegalArgumentException 消息未实现 {@link HasUID} 时抛出
     */
    public String key(Object object) {
        if (object instanceof HasUID hasUID) {
            return hasUID.uid();
        }
        throw new IllegalArgumentException("Unknown type '" + object.getClass().getName() + "'");
    }
}
