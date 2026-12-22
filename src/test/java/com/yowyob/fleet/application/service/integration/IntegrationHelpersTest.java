package com.yowyob.fleet.application.service.integration;

import com.yowyob.fleet.domain.exception.IntegrationException;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IntegrationHelpersTest {

    @Test
    void displayNameKeepsFirstNameAndLastInitialOnly() {
        assertThat(IntegrationApiService.displayName("Claire", "Bella")).isEqualTo("Claire B.");
        assertThat(IntegrationApiService.displayName("Claire", null)).isEqualTo("Claire");
        assertThat(IntegrationApiService.displayName(null, "bella")).isEqualTo("B.");
        assertThat(IntegrationApiService.displayName(" ", "")).isEqualTo("Chauffeur");
    }

    @Test
    void licenceCategoriesAreSplit() {
        assertThat(IntegrationApiService.categories("A, B,C")).containsExactly("A", "B", "C");
        assertThat(IntegrationApiService.categories(null)).isEmpty();
    }

    @Test
    void slotTimesAreConvertedToCameroonTime() {
        OffsetDateTime utc = OffsetDateTime.parse("2026-11-25T07:00:00Z");
        assertThat(IntegrationApiService.local(utc)).isEqualTo(LocalDateTime.parse("2026-11-25T08:00:00"));
        assertThat(IntegrationApiService.offset(LocalDateTime.parse("2026-11-25T08:00:00")).toString())
                .isEqualTo("2026-11-25T08:00+01:00");
        assertThat(IntegrationApiService.instant(LocalDateTime.parse("2026-11-25T08:00:00")).toString())
                .isEqualTo("2026-11-25T07:00:00Z");
    }

    @Test
    void scopesAreValidatedAgainstTheContract() {
        assertThat(IntegrationClientService.validScopes(List.of("fleet.read", " mission.read ", "fleet.read")))
                .containsExactly("fleet.read", "mission.read");
        assertThatThrownBy(() -> IntegrationClientService.validScopes(List.of("admin")))
                .isInstanceOf(IntegrationException.class).hasMessageContaining("admin");
        assertThatThrownBy(() -> IntegrationClientService.validScopes(List.of()))
                .isInstanceOf(IntegrationException.class);
    }

    @Test
    void secretHashIsStableSha256() {
        assertThat(IntegrationClientService.hash("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }
}
