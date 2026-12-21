package org.flow.core.server;

import java.util.EnumSet;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;

class ServiceTypeTest {

    private static final Set<ServiceType> WORKER_TYPES = EnumSet.of(ServiceType.WORKER);

    @ParameterizedTest
    @EnumSource(ServiceType.class)
    void shouldBeWorkerOnlyForWorkerTypes(final ServiceType type) {
        assertThat(type.isWorker()).isEqualTo(WORKER_TYPES.contains(type));
    }

    @Test
    void shouldParseWorkerIgnoringCase() {
        assertThat(ServiceType.fromString("worker")).isEqualTo(ServiceType.WORKER);
    }

    @Test
    void shouldReturnInvalidWhenParsingUnknownType() {
        assertThat(ServiceType.fromString("NOT_A_SERVICE")).isEqualTo(ServiceType.INVALID);
    }
}
