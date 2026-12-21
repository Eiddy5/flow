package org.flow.queue;

import io.micronaut.context.annotation.ConfigurationProperties;
import jakarta.annotation.Nullable;
import lombok.Getter;

@Getter
@ConfigurationProperties(value = "flow.queue")
public class QueueConfiguration {

    @Nullable
    MessageProtection messageProtection;

    @Nullable
    String prefix;

    Boolean failFast = true;

    @Getter
    @ConfigurationProperties("message-protection")
    public static class MessageProtection {
        Boolean enabled = false;
        Integer limit;
    }
}
