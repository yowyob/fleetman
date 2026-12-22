package com.yowyob.fleet.infrastructure.adapters.inbound.rest.integration;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

class IntegrationTokenControllerTest {

    private static String basic(String raw) {
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void basicHeaderGivesClientIdAndSecret() {
        assertThat(IntegrationTokenController.basic(basic("fmc_1:fms_s:with:colons")))
                .containsExactly("fmc_1", "fms_s:with:colons");
    }

    @Test
    void otherHeadersAreIgnored() {
        assertThat(IntegrationTokenController.basic(null)).isNull();
        assertThat(IntegrationTokenController.basic("Bearer x")).isNull();
        assertThat(IntegrationTokenController.basic("Basic !!!")).isNull();
        assertThat(IntegrationTokenController.basic(basic("no-colon"))).isNull();
    }
}
