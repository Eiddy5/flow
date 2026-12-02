package org.flow.core.models.assets;

import org.flow.core.utils.IdUtils;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.validation.constraints.NotBlank;

public record AssetIdentifier(@Hidden String tenantId, @NotBlank String id, String type) {

    public AssetIdentifier withTenantId(String tenantId) {
        return new AssetIdentifier(tenantId, this.id, this.type);
    }

    public String uid() {
        return IdUtils.fromParts(tenantId, id);
    }

    public static AssetIdentifier of(Asset asset) {
        return new AssetIdentifier(asset.getTenantId(), asset.getId(), asset.getType());
    }
}
