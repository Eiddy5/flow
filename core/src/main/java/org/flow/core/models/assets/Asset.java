package org.flow.core.models.assets;

import java.time.Instant;
import java.util.*;

import org.apache.commons.lang3.ObjectUtils;

import com.fasterxml.jackson.annotation.JsonAnySetter;

import org.flow.core.models.HasUID;
import org.flow.plugin.api.Plugin;
import org.flow.core.models.SoftDeletable;
import org.flow.core.utils.IdUtils;
import org.flow.core.utils.MapUtils;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.annotation.Nullable;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
public abstract class Asset implements HasUID, SoftDeletable<Asset>, Plugin {
    @Hidden
    protected String tenantId;

    @NotBlank
    @Pattern(regexp = "^[a-zA-Z0-9][a-zA-Z0-9._:-]*")
    @Size(min = 1, max = 150)
    protected String id;

    @NotBlank
    protected String type;

    protected String displayName;

    protected String description;

    protected Map<String, Object> metadata;

    @Nullable
    @Hidden
    private Instant created;

    @Nullable
    @Hidden
    private Instant updated;

    @Hidden
    private boolean deleted;

    public Asset(
        String tenantId,
        String id,
        String type,
        String displayName,
        String description,
        Map<String, Object> metadata,
        Instant created,
        Instant updated,
        boolean deleted) {
        this.tenantId = tenantId;
        this.id = id;
        this.type = type;
        this.displayName = displayName;
        this.description = description;
        this.metadata = Optional.ofNullable(metadata).map(HashMap::new).orElse(new HashMap<>());
        Instant now = Instant.now();
        this.created = Optional.ofNullable(created).orElse(now);
        this.updated = Optional.ofNullable(updated).orElse(now);
        this.deleted = deleted;
    }

    /**
     * Merges this asset over {@code previousAsset}, which is {@code null} on creation.
     */
    @SuppressWarnings("unchecked")
    public <T extends Asset> T toUpdated(T previousAsset) {
        this.created = Optional.ofNullable(previousAsset).map(Asset::getCreated).or(() -> Optional.ofNullable(this.created)).orElseGet(Instant::now);
        this.updated = Instant.now();

        String previousType = Optional.ofNullable(previousAsset).map(Asset::getType).orElse(null);
        this.type = (this.type != null && !External.ASSET_TYPE.equals(this.type))
            ? this.type
            : ObjectUtils.firstNonNull(previousType, this.type);

        this.displayName = Optional.ofNullable(this.displayName).or(() -> Optional.ofNullable(previousAsset).map(Asset::getDisplayName)).orElse(null);
        this.description = Optional.ofNullable(this.description).or(() -> Optional.ofNullable(previousAsset).map(Asset::getDescription)).orElse(null);
        this.metadata = Optional.ofNullable(previousAsset).map(Asset::getMetadata).orElse(null) == null
            ? this.metadata
            : MapUtils.mergeWithNullableValues(previousAsset.getMetadata(), Optional.ofNullable(this.metadata).orElse(Collections.emptyMap()));

        return (T) this;
    }

    @Override
    public Asset toDeleted() {
        this.deleted = true;
        return this;
    }

    @JsonAnySetter
    public void setMetadata(String name, Object value) {
        if ("metadataList".equals(name)) {
            return;
        }
        metadata.put(name, value);
    }

    @Override
    public String uid() {
        return Asset.uid(tenantId, id);
    }

    public static String uid(String tenantId, String id) {
        return IdUtils.fromParts(tenantId, id);
    }

    public Asset withTenantId(String tenantId) {
        this.tenantId = tenantId;
        return this;
    }
}
