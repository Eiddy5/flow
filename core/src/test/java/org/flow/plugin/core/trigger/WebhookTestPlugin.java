package org.flow.plugin.core.trigger;

import java.util.Optional;

import org.flow.core.http.HttpResponse;
import org.flow.plugin.api.annotations.Plugin;
import org.flow.core.models.executions.Execution;
import org.flow.core.models.tasks.common.EncryptedString;
import org.flow.core.models.triggers.TriggerOutput;
import org.flow.core.serializers.JacksonMapper;

import io.micronaut.http.HttpStatus;
import lombok.*;
import lombok.experimental.SuperBuilder;
import reactor.core.publisher.Mono;

@SuperBuilder
@ToString
@EqualsAndHashCode(callSuper = true)
@Getter
@NoArgsConstructor
@Plugin
public class WebhookTestPlugin extends AbstractWebhookTrigger implements TriggerOutput<WebhookTestPlugin.WebhookTestOutput> {
    @Builder.Default
    private Boolean failed = false;

    @Override
    public Mono<HttpResponse<?>> evaluate(WebhookContext context) {
        return Mono.error(new UnsupportedOperationException("Use FlowWebhookService.handle(...) instead"));
    }

    @Builder
    @ToString
    @EqualsAndHashCode
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class WebhookTestOutput implements org.flow.core.models.tasks.Output {
        private Object body;
        private EncryptedString encryptedString;
    }
}