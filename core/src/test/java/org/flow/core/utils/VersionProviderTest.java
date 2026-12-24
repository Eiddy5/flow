package org.flow.core.utils;

import org.junit.jupiter.api.Test;

import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;

import static org.assertj.core.api.Assertions.assertThat;

@MicronautTest
class VersionProviderTest {
    @Inject
    private VersionProvider versionProvider;

    @Test
    void shouldResolveVersion() {
        assertThat(versionProvider.getVersion()).isNotNull();
    }
}