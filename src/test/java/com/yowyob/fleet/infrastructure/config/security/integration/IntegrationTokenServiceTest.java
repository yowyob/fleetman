package com.yowyob.fleet.infrastructure.config.security.integration;

import com.yowyob.fleet.domain.exception.IntegrationException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IntegrationTokenServiceTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final Instant NOW = Instant.parse("2026-11-24T08:00:00Z");

    private IntegrationTokenService at(Instant instant) {
        return new IntegrationTokenService(SECRET, 3600, Clock.fixed(instant, ZoneOffset.UTC));
    }

    @Test
    void issuedTokenVerifiesWithItsClaims() {
        UUID id = UUID.randomUUID();
        var token = at(NOW).issue(id, "fmc_abc", new LinkedHashSet<>(List.of("fleet.read", "mission.read")));

        var claims = at(NOW.plusSeconds(3599)).verify(token.value());

        assertThat(claims.clientUuid()).isEqualTo(id);
        assertThat(claims.clientId()).isEqualTo("fmc_abc");
        assertThat(claims.scopes()).containsExactlyInAnyOrder("fleet.read", "mission.read");
        assertThat(token.expiresIn()).isEqualTo(3600);
    }

    @Test
    void expiredTokenIsRefused() {
        var token = at(NOW).issue(UUID.randomUUID(), "fmc_abc", new LinkedHashSet<>(List.of("fleet.read")));

        assertThatThrownBy(() -> at(NOW.plusSeconds(3600)).verify(token.value()))
                .isInstanceOf(IntegrationException.class)
                .extracting(e -> ((IntegrationException) e).getBusinessCode()).isEqualTo("INT_001");
    }

    @Test
    void tamperedPayloadIsRefused() {
        String[] parts = at(NOW).issue(UUID.randomUUID(), "fmc_abc", new LinkedHashSet<>(List.of("fleet.read")))
                .value().split("\\.");
        String forged = new String(Base64.getUrlDecoder().decode(parts[1])).replace("fleet.read", "incident.write");
        String token = parts[0] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(forged.getBytes()) + "." + parts[2];

        assertThatThrownBy(() -> at(NOW).verify(token)).isInstanceOf(IntegrationException.class);
    }

    @Test
    void tokenSignedWithAnotherKeyIsRefused() {
        var other = new IntegrationTokenService("another-secret-another-secret-123", 3600, Clock.fixed(NOW, ZoneOffset.UTC));
        String token = other.issue(UUID.randomUUID(), "fmc_abc", new LinkedHashSet<>(List.of("fleet.read"))).value();

        assertThatThrownBy(() -> at(NOW).verify(token)).isInstanceOf(IntegrationException.class);
    }

    @Test
    void garbageIsRefusedWithTheTokenCode() {
        for (String token : List.of("", "abc", "a.b.c", "eyJhbGciOiJub25lIn0.e30.")) {
            assertThatThrownBy(() -> at(NOW).verify(token))
                    .isInstanceOf(IntegrationException.class)
                    .extracting(e -> ((IntegrationException) e).getBusinessCode()).isEqualTo("INT_001");
        }
    }

    @Test
    void shortSecretIsRejectedAtStartup() {
        assertThatThrownBy(() -> new IntegrationTokenService("too-short", 3600, Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void missingSecretFallsBackToARandomKey() {
        var a = new IntegrationTokenService("", 3600, Clock.fixed(NOW, ZoneOffset.UTC));
        var b = new IntegrationTokenService("", 3600, Clock.fixed(NOW, ZoneOffset.UTC));
        String token = a.issue(UUID.randomUUID(), "fmc_abc", new LinkedHashSet<>(List.of("fleet.read"))).value();

        assertThat(a.verify(token).clientId()).isEqualTo("fmc_abc");
        assertThatThrownBy(() -> b.verify(token)).isInstanceOf(IntegrationException.class);
    }
}
