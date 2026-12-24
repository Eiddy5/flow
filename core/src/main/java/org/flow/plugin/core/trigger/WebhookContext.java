package org.flow.plugin.core.trigger;

import java.net.URI;

import org.flow.core.http.HttpRequest;
import org.flow.core.models.flows.Flow;

import lombok.Builder;

/**
 * The context of a webhook call.
 *
 * @param request       the incoming request
 * @param path          the optional additional path segments of the webhook URL
 * @param flow          the flow the webhook trigger belongs to
 * @param trigger       the webhook trigger the call matched
 * @param executionId   the identifier the execution created from this call will be given
 * @param storedBodyUri the URI the body of the request was stored under
 */
@Builder
public record WebhookContext(
    HttpRequest request,
    String path,
    Flow flow,
    AbstractWebhookTrigger trigger,
    String executionId,
    URI storedBodyUri) {

}
