package org.flow.plugin.core.trigger;

import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.flow.core.http.HttpRequest;
import org.flow.core.http.HttpResponse;
import org.flow.plugin.api.annotations.Example;
import org.flow.plugin.api.annotations.Plugin;
import org.flow.plugin.api.annotations.PluginProperty;
import org.flow.core.models.property.Property;
import org.flow.core.models.triggers.TriggerOutput;
import org.flow.core.serializers.JacksonMapper;
import org.flow.core.validations.WebhookValidation;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;
import reactor.core.publisher.Mono;

@SuperBuilder
@ToString
@EqualsAndHashCode(callSuper = true)
@Getter
@NoArgsConstructor
@Schema(
    title = "Trigger a Flow via an authenticated webhook URL.",
    description = """
        Exposes a signed endpoint `.../executions/webhook/{Namespace}/{flowId}/{key}` that accepts GET/POST/PUT to start a Flow. Secured by the required `key`; keep it secret.

        Request data is available as `trigger.body`, `trigger.headers`, and `trigger.parameters`. A binary body is base64-encoded on `trigger.body`, unless `fetchType` is set to `STORE` to stream it into Flow's internal storage and expose it as `trigger.uri` instead. A `multipart/form-data` body is available as `trigger.parts` (files, always stored in Flow's internal storage) and `trigger.formFields`. Supports `wait`/`returnOutputs` to block and return Flow outputs, and optional `responseContentType`. Conditions are allowed except `MultipleCondition`.

        Responses: 404 (not found), 200 (triggered), 204 (conditions not met), 422 (inputs could not be rendered)."""
)
@Plugin(
    examples = {
        @Example(
            title = "Add a webhook trigger to the current flow with the key `4wjtkzwVGBM9yKnjm3yv8r`; the webhook will be available at the URI `/api/v1/{tenant}/executions/webhook/{namespace}/{flowId}/4wjtkzwVGBM9yKnjm3yv8r`.",
            code = """
                id: webhook_flow
                namespace: company.team

                tasks:
                  - id: log_hello_world
                    type: org.flow.plugin.core.log.Log
                    message: Hello World! 🚀

                triggers:
                  - id: webhook
                    type: org.flow.plugin.core.trigger.Webhook
                    key: 4wjtkzwVGBM9yKnjm3yv8r
                """,
            full = true
        ),
        @Example(
            title = """
                Add a trigger matching specific webhook event condition. The flow will be executed only if the condition is met.
                """,
            code = """
                id: condition_based_webhook_flow
                namespace: company.team

                tasks:
                  - id: log_hello_world
                    type: org.flow.plugin.core.log.Log
                    message: Hello World! 🚀

                triggers:
                  - id: webhook
                    type: org.flow.plugin.core.trigger.Webhook
                    key: 4wjtkzwVGBM9yKnjm3yv8r
                    when: "{{ trigger.body.hello == 'world' }}"
                """,
            full = true
        ),
        @Example(
            title = """
                Webhook with text/plain response for Microsoft Graph validation handshakes.
                When a service like Microsoft Graph validates the webhook endpoint, it sends a validationToken that must be echoed back as plain text.
                """,
            code = """
                id: microsoft_graph_webhook
                namespace: company.team

                tasks:
                  - id: handle_request
                    type: org.flow.plugin.core.debug.Return
                    format: "{{ trigger.parameters.validationToken[0] ?? 'notification processed' }}"

                outputs:
                  - id: response
                    type: STRING
                    value: "{{ outputs.handle_request.value }}"

                triggers:
                  - id: webhook
                    type: org.flow.plugin.core.trigger.Webhook
                    key: 4wjtkzwVGBM9yKnjm3yv8r
                    wait: true
                    returnOutputs: true
                    responseContentType: "text/plain"
                """,
            full = true
        ),
        @Example(
            title = """
                Receive a file uploaded as `multipart/form-data`. Each file part is available under `trigger.parts`,
                its content stored in Flow's internal storage and reachable through its `uri`, and the parts that are
                not files under `trigger.formFields`.
                """,
            code = """
                id: upload_webhook
                namespace: company.team

                tasks:
                  - id: log_upload
                    type: org.flow.plugin.core.log.Log
                    message: "Received {{ trigger.parts[0].filename }} ({{ trigger.parts[0].size }} bytes, {{ trigger.parts[0].contentType }}), note: {{ trigger.formFields.note[0] }}"

                  - id: measure_upload
                    type: org.flow.plugin.core.storage.Size
                    uri: "{{ trigger.parts[0].uri }}"

                triggers:
                  - id: webhook
                    type: org.flow.plugin.core.trigger.Webhook
                    key: 4wjtkzwVGBM9yKnjm3yv8r
                """,
            full = true
        ),
        @Example(
            title = """
                Receive a payload that is not a form - a large JSON export, or a binary file sent as the request body -
                without carrying it through the execution. `fetchType: STORE` streams the body into Flow's internal
                storage and exposes its URI as `trigger.uri` instead of its content as `trigger.body`. Note that a
                condition on the trigger can no longer read the body.
                """,
            code = """
                id: stored_body_webhook
                namespace: company.team

                tasks:
                  - id: measure_body
                    type: org.flow.plugin.core.storage.Size
                    uri: "{{ trigger.uri }}"

                triggers:
                  - id: webhook
                    type: org.flow.plugin.core.trigger.Webhook
                    key: 4wjtkzwVGBM9yKnjm3yv8r
                    fetchType: STORE
                """,
            full = true
        )
    }
)
@WebhookValidation
public class Webhook extends AbstractWebhookTrigger implements TriggerOutput<Webhook.Output> {
    private static final ObjectMapper MAPPER = JacksonMapper.ofJson().copy()
        .setDefaultPropertyInclusion(JsonInclude.Include.USE_DEFAULTS);

    private static final Base64.Encoder BASE64_ENCODER = Base64.getEncoder();

    @PluginProperty
    @Builder.Default
    @Schema(
        title = "Wait for the flow to finish.",
        description = """
             If set to `true` the webhook call will wait for the flow to finish and return the flow outputs as response.
             If set to `false` the webhook call will return immediately after the execution is created.
            """
    )
    private Boolean wait = false;

    @PluginProperty
    @Builder.Default
    @Schema(
        title = "Send outputs of the flows as response for webhook caller.",
        description = "Requires `wait` to be `true`."
    )
    private Boolean returnOutputs = false;

    @PluginProperty
    @Schema(
        title = "Custom response content type.",
        description = """
            If set, the webhook response will use this content type instead of the default `application/json`.
            Requires `wait` and `returnOutputs` to be `true`.
            This is useful for webhook validation handshakes that require specific content types (e.g., Microsoft Graph Change Notifications require `text/plain` responses).
            """,
        allowableValues = { "application/json", "text/plain" }
    )
    private String responseContentType;

    @PluginProperty
    @Schema(
        title = "Custom response code.",
        description = """
            If set, the webhook response code will use this response code instead of the default `200`.
            Requires `wait` and `returnOutputs` to be `true`.
            """
    )
    private Property<Integer> responseCode;

    @Override
    public Mono<HttpResponse<?>> evaluate(WebhookContext context) {
        return Mono.error(new UnsupportedOperationException(
            "Webhook evaluation is handled synchronously by FlowWebhookService.handle(...)"
        ));
    }

    @Builder
    @ToString
    @EqualsAndHashCode
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Output implements org.flow.core.models.tasks.Output {
        @Schema(
            title = "The full body for the webhook request",
            description = "We try to deserialize the incoming request as JSON (array or object).\n" +
                "If we can't deserialize, the full body will be available as a string.\n" +
                "A binary body - one whose content type is neither text, JSON, XML, form-urlencoded, YAML nor CSV - is " +
                "base64-encoded, as base64 is how bytes travel through the text-based trigger variables. Use the " +
                "`content-type` request header to tell a base64-encoded body apart from a plain text one.\n" +
                "Only set for a trigger whose `fetchType` is `FETCH`, and not for a `multipart/form-data` request, " +
                "which is available as `parts` and `formFields`."
        )
        @NotNull
        private Object body;

        @Schema(
            title = "The URI of the body of the webhook request in Flow's internal storage",
            description = "Only set for a trigger whose `fetchType` is `STORE`. The body is streamed to the " +
                "internal storage as it is received, so that a payload of any size reaches the flow intact and " +
                "without travelling through the execution. It is stored under the execution the webhook call " +
                "creates, and purged with it."
        )
        private String uri;

        @Schema(
            title = "The file parts of a `multipart/form-data` webhook request",
            description = "Only set for a `multipart/form-data` request. The content of each part is stored in " +
                "Flow's internal storage, and the part carries its URI."
        )
        private List<Part> parts;

        @Schema(
            title = "The form fields of a `multipart/form-data` webhook request",
            description = "Only set for a `multipart/form-data` request; holds the parts that are not files."
        )
        private Map<String, List<String>> formFields;

        @Schema(title = "The headers for the webhook request")
        @NotNull
        private Map<String, List<String>> headers;

        @Schema(title = "The parameters for the webhook request")
        @NotNull
        private Map<String, List<String>> parameters;

        /**
         * A file part of a {@code multipart/form-data} webhook request.
         */
        @Builder
        @ToString
        @EqualsAndHashCode
        @Getter
        @NoArgsConstructor
        @AllArgsConstructor
        @Schema(title = "A file part of a `multipart/form-data` webhook request")
        public static class Part {
            @Schema(title = "The form field name of the part")
            @NotNull
            private String name;

            @Schema(title = "The name of the uploaded file")
            @NotNull
            private String filename;

            @Schema(
                title = "The content type of the part",
                description = "Not set if the caller did not send one for this part."
            )
            private String contentType;

            @Schema(title = "The size of the part content in bytes")
            @NotNull
            private Long size;

            @Schema(
                title = "The URI of the part content in Flow's internal storage",
                description = "The content of the part is streamed to the internal storage as it is received, so " +
                    "that a file of any size reaches the flow intact and without travelling through the execution. " +
                    "It is stored under the execution the webhook call creates, and purged with it."
            )
            @NotNull
            private String uri;
        }
    }
}
