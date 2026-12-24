package org.flow.core.models.tasks;

import java.time.Duration;

import org.flow.core.validations.DurationMin;

import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
public class Cache {
    @NotNull
    private Boolean enabled;

    @DurationMin(min = "PT0.001S", message = "must be a positive duration")
    private Duration ttl;
}
