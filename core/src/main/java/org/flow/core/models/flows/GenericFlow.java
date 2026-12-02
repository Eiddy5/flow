package org.flow.core.models.flows;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import org.flow.core.exceptions.DeserializationException;
import org.flow.core.models.HasUID;
import org.flow.core.models.flows.quota.Quota;
import org.flow.core.models.tasks.GenericTask;
import org.flow.core.models.triggers.GenericTrigger;
import org.flow.core.serializers.YamlParser;

import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * Represents an un-typed {@link FlowInterface} implementation for which
 * most properties are backed by a {@link Map}.
 *
 * <p>
 * This implementation should be preferred over other implementations when
 * no direct access to tasks and triggers is required.
 */
@SuperBuilder(toBuilder = true)
@Getter
@NoArgsConstructor
@JsonDeserialize
public class GenericFlow extends AbstractFlow implements HasUID {
    private String source;

    private List<Quota> quotas;

    private List<GenericTask> tasks;

    private List<GenericTrigger> triggers;

    @JsonIgnore
    @Builder.Default
    private Map<String, Object> additionalProperties = new HashMap<>();

    /**
     * Static helper method for constructing a {@link GenericFlow} from {@link FlowInterface}.
     *
     * @param flow The flow.
     * @return a new {@link GenericFlow}
     * @throws DeserializationException if source cannot be deserialized.
     */
    public static GenericFlow of(final FlowInterface flow) throws DeserializationException {
        return fromYaml(flow.getTenantId(), flow.sourceOrGenerateIfNull());
    }

    /**
     * Static helper method for constructing a {@link GenericFlow} from a YAML source.
     *
     * @param source The flow YAML source.
     * @return a new {@link GenericFlow}
     * @throws DeserializationException if source cannot be deserialized.
     */
    public static GenericFlow fromYaml(final String source) throws DeserializationException {
        return fromYaml(null, source);
    }

    /**
     * Static helper method for constructing a {@link GenericFlow} from a YAML source.
     *
     * @param tenantId The tenant identifier.
     * @param source The flow YAML source.
     * @return a new {@link GenericFlow}
     * @throws DeserializationException if source cannot be deserialized.
     */
    public static GenericFlow fromYaml(final String tenantId, final String source) throws DeserializationException {
        GenericFlow parsed = YamlParser.parse(source, GenericFlow.class);
        return parsed.toBuilder()
            .tenantId(tenantId)
            .source(source)
            .build();
    }

    @JsonAnyGetter
    public Map<String, Object> getAdditionalProperties() {
        return this.additionalProperties;
    }

    @JsonAnySetter
    public void setAdditionalProperty(String name, Object value) {
        if ("namespace".equals(name)) {
            return;
        }
        this.additionalProperties.put(name, value);
    }

    public List<GenericTask> getTasks() {
        return Optional.ofNullable(tasks).orElse(List.of());
    }

    public List<GenericTrigger> getTriggers() {
        return Optional.ofNullable(triggers).orElse(List.of());
    }

    @Override
    public FlowInterface toDeleted() {
        throw new UnsupportedOperationException("Can't delete a GenericFlow");
    }
}
