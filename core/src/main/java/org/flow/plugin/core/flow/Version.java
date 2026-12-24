package org.flow.plugin.core.flow;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@Getter
@NoArgsConstructor
public class Version {
    @Schema(
        title = "The date before which revisions should be purged.",
        description = "Must be an ISO-8601 instant, for example `2026-01-01T00:00:00Z`. Using this filter will never delete the latest revision or the latest non-draft revision of a flow to avoid accidental flow deletion."
    )
    private String before;

    @Schema(
        title = "How many revisions should be kept for each matching flow.",
        description = "The latest revision and the latest non-draft revision are always kept."
    )
    @Min(1)
    private Integer keepAmount;

    @AssertTrue(message = "Cannot set both 'before' and 'keepAmount' properties")
    boolean isValidPurgeConfiguration() {
        return before == null || keepAmount == null;
    }
}
