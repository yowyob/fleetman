package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.TripCrewException;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TripCrewRulesTest {

    private final UUID trip = UUID.randomUUID();
    private final UUID principal = UUID.randomUUID();

    private TripCrewMember member(String role, UUID driverId) {
        return new TripCrewMember(UUID.randomUUID(), trip, role, driverId, "X", "699000000", null,
                LocalDateTime.now(), null, null, null);
    }

    private static String code(Throwable e) {
        return ((TripCrewException) e).getBusinessCode();
    }

    @Test
    void role_isNormalized_andUnknownRoleRefused() {
        assertThat(TripCrewRules.normalizeRole(" co_driver ")).isEqualTo("CO_DRIVER");
        assertThatThrownBy(() -> TripCrewRules.normalizeRole("PILOT")).satisfies(e -> assertThat(code(e)).isEqualTo("CRW_904"));
        assertThatThrownBy(() -> TripCrewRules.normalizeRole(null)).satisfies(e -> assertThat(code(e)).isEqualTo("CRW_904"));
    }

    @Test
    void coDriver_mustBeAFleetDriver() {
        assertThatThrownBy(() -> TripCrewRules.assertCanJoin(List.of(), "CO_DRIVER", null, principal))
                .satisfies(e -> assertThat(code(e)).isEqualTo("CRW_905"));
    }

    @Test
    void atMostOneCoDriver() {
        var current = List.of(member("CO_DRIVER", UUID.randomUUID()));
        assertThatThrownBy(() -> TripCrewRules.assertCanJoin(current, "CO_DRIVER", UUID.randomUUID(), principal))
                .satisfies(e -> assertThat(code(e)).isEqualTo("CRW_903"));
        assertThatCode(() -> TripCrewRules.assertCanJoin(current, "ASSISTANT", UUID.randomUUID(), principal)).doesNotThrowAnyException();
    }

    @Test
    void atMostThreeMembers_removedOnesDoNotCount() {
        var full = List.of(member("ASSISTANT", null), member("ASSISTANT", null), member("ASSISTANT", UUID.randomUUID()));
        assertThatThrownBy(() -> TripCrewRules.assertCanJoin(full, "ASSISTANT", null, principal))
                .satisfies(e -> assertThat(code(e)).isEqualTo("CRW_902"));
        TripCrewMember removed = new TripCrewMember(UUID.randomUUID(), trip, "ASSISTANT", null, "Y", "699", null,
                LocalDateTime.now(), LocalDateTime.now(), null, "motif");
        var withRemoved = List.of(full.get(0), full.get(1), removed);
        assertThatCode(() -> TripCrewRules.assertCanJoin(withRemoved, "ASSISTANT", null, principal)).doesNotThrowAnyException();
    }

    @Test
    void samePerson_onlyOnce_andNeverThePrincipal() {
        UUID d = UUID.randomUUID();
        assertThatThrownBy(() -> TripCrewRules.assertCanJoin(List.of(member("ASSISTANT", d)), "CO_DRIVER", d, principal))
                .satisfies(e -> assertThat(code(e)).isEqualTo("CRW_908"));
        assertThatThrownBy(() -> TripCrewRules.assertCanJoin(List.of(), "ASSISTANT", principal, principal))
                .satisfies(e -> assertThat(code(e)).isEqualTo("CRW_908"));
    }

    @Test
    void externalPerson_needsNameAndValidPhone() {
        assertThat(TripCrewRules.externalName("  Paul   Mbarga ")).isEqualTo("Paul Mbarga");
        assertThat(TripCrewRules.externalPhone("+237 699 00 11 22")).isEqualTo("+237 699 00 11 22");
        assertThatThrownBy(() -> TripCrewRules.externalName(" ")).satisfies(e -> assertThat(code(e)).isEqualTo("CRW_906"));
        assertThatThrownBy(() -> TripCrewRules.externalPhone("abc")).satisfies(e -> assertThat(code(e)).isEqualTo("CRW_906"));
        assertThatThrownBy(() -> TripCrewRules.externalPhone("12345")).satisfies(e -> assertThat(code(e)).isEqualTo("CRW_906"));
        assertThatThrownBy(() -> TripCrewRules.externalPhone(null)).satisfies(e -> assertThat(code(e)).isEqualTo("CRW_906"));
    }

    @Test
    void editableOnlyWhenScheduled_removalNeedsReasonDuringTrip() {
        assertThat(TripCrewRules.canAdd("SCHEDULED")).isTrue();
        assertThat(TripCrewRules.canAdd("DEPARTED")).isFalse();
        assertThatCode(() -> TripCrewRules.assertRemovable("SCHEDULED", null)).doesNotThrowAnyException();
        assertThatThrownBy(() -> TripCrewRules.assertRemovable("DEPARTED", " "))
                .satisfies(e -> assertThat(code(e)).isEqualTo("CRW_912"));
        assertThatCode(() -> TripCrewRules.assertRemovable("ARRIVED", "malade")).doesNotThrowAnyException();
        assertThatThrownBy(() -> TripCrewRules.assertRemovable("COMPLETED", "x"))
                .satisfies(e -> assertThat(code(e)).isEqualTo("CRW_913"));
        assertThatThrownBy(() -> TripCrewRules.assertRemovable("RETURN_DECLARED", "x"))
                .satisfies(e -> assertThat(code(e)).isEqualTo("CRW_913"));
    }

    @Test
    void seats_driverPlusCrewPlusPassengers_ignoredWhenUnknown() {
        assertThat(TripCrewRules.peopleOnBoard(2, 3)).isEqualTo(6);
        assertThatCode(() -> TripCrewRules.assertSeats(6, 2, 3)).doesNotThrowAnyException();
        assertThatThrownBy(() -> TripCrewRules.assertSeats(5, 2, 3)).satisfies(e -> assertThat(code(e)).isEqualTo("CRW_910"));
        assertThatCode(() -> TripCrewRules.assertSeats(null, 3, 50)).doesNotThrowAnyException();
        assertThatCode(() -> TripCrewRules.assertSeats(0, 3, 50)).doesNotThrowAnyException();
    }
}
