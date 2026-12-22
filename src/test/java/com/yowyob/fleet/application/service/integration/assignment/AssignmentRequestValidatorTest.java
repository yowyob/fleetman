package com.yowyob.fleet.application.service.integration.assignment;

import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.AssignmentRequestInput;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.MissionInput;
import com.yowyob.fleet.application.service.integration.assignment.AssignmentRequestClientService.StopInput;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.ExternalReference;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Contrôle d'une demande d'affectation (createAssignmentRequest) avant tout accès à la base. */
class AssignmentRequestValidatorTest {

    static final LocalDateTime NOW = LocalDateTime.parse("2026-11-24T10:00:00");
    static final UUID FLEET = UUID.randomUUID();
    static final OffsetDateTime FROM = OffsetDateTime.parse("2026-11-25T07:00:00Z"); // 08:00 au Cameroun
    static final OffsetDateTime TO = OffsetDateTime.parse("2026-11-25T11:00:00Z");

    static StopInput stop(String type, String location) {
        return new StopInput(type, location, null, null, null, null, null, null, null);
    }

    static AssignmentRequestInput input(OffsetDateTime from, OffsetDateTime to, List<StopInput> stops,
                                        List<ExternalReference> refs, OffsetDateTime expiresAt) {
        return new AssignmentRequestInput(" ORD-1 ", FLEET, from, to, null, null,
                new MissionInput("Livraison de 12 colis", "Dépôt de Douala", stops), refs, expiresAt);
    }

    static AssignmentRequestInput valid() {
        return input(FROM, TO, List.of(stop("delivery", "Client Akwa")), null, null);
    }

    static void assertCode(Throwable e, String code) {
        assertThat(e).isInstanceOf(DomainException.class);
        assertThat(((DomainException) e).getBusinessCode()).isEqualTo(code);
    }

    @Test
    void validRequestIsNormalisedInCameroonTimeWithDefaultExpiry() {
        StopInput full = new StopInput("PICKUP", " Marché Mboppi ", 4.05, 9.7, OffsetDateTime.parse("2026-11-25T09:30:00+01:00"),
                "Awa", "+237 690 00 00 00", "Sonner deux fois", List.of(new ExternalReference("wms", "parcel", "P-1")));
        AssignmentRequestValidator.Validated v = AssignmentRequestValidator.validate(
                input(FROM, TO, List.of(full), List.of(new ExternalReference(" wms ", "order", "ORD-1")), null), NOW);

        assertThat(v.externalRef()).isEqualTo("ORD-1");
        assertThat(v.slotStart()).isEqualTo(LocalDateTime.parse("2026-11-25T08:00:00"));
        assertThat(v.slotEnd()).isEqualTo(LocalDateTime.parse("2026-11-25T12:00:00"));
        assertThat(v.expiresAt()).isEqualTo(LocalDateTime.parse("2026-11-25T06:00:00"));
        assertThat(v.missionReferences()).containsExactly(new ExternalReference("wms", "order", "ORD-1"));
        assertThat(v.mission()).containsEntry("object", "Livraison de 12 colis").containsEntry("departureLocation", "Dépôt de Douala");
        @SuppressWarnings("unchecked")
        Map<String, Object> s = ((List<Map<String, Object>>) v.mission().get("stops")).get(0);
        assertThat(s).containsEntry("type", "PICKUP").containsEntry("location", "Marché Mboppi")
                .containsEntry("plannedArrival", "2026-11-25T09:30+01:00").containsEntry("latitude", 4.05);
        assertThat(s.get("references")).isEqualTo(List.of(Map.of("system", "wms", "type", "parcel", "id", "P-1")));
    }

    @Test
    void defaultExpiryFallsBackToSlotStartWhenTwoHoursBeforeIsPast() {
        LocalDateTime start = NOW.plusHours(1);
        assertThat(AssignmentRequestValidator.expiry(null, start, NOW)).isEqualTo(start);
        assertThat(AssignmentRequestValidator.expiry(null, NOW.plusHours(3), NOW)).isEqualTo(NOW.plusHours(1));
    }

    @Test
    void explicitExpiryMustBeFutureAndNotAfterSlotStart() {
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(
                input(FROM, TO, List.of(stop("DELIVERY", "A")), null, FROM.plusMinutes(1)), NOW))
                .satisfies(e -> assertCode(e, "INT_104")).hasMessageContaining("précéder");
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(
                input(FROM, TO, List.of(stop("DELIVERY", "A")), null, OffsetDateTime.parse("2026-11-24T08:00:00Z")), NOW))
                .satisfies(e -> assertCode(e, "INT_104")).hasMessageContaining("passée");
        assertThat(AssignmentRequestValidator.validate(input(FROM, TO, List.of(stop("DELIVERY", "A")), null, FROM), NOW)
                .expiresAt()).isEqualTo(LocalDateTime.parse("2026-11-25T08:00:00"));
    }

    @Test
    void slotMustBeOrderedAndInTheFuture() {
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(input(TO, FROM, List.of(stop("DELIVERY", "A")), null, null), NOW))
                .satisfies(e -> assertCode(e, "INT_006"));
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(input(FROM, FROM, List.of(stop("DELIVERY", "A")), null, null), NOW))
                .satisfies(e -> assertCode(e, "INT_006"));
        OffsetDateTime past = OffsetDateTime.parse("2026-11-24T08:59:00Z"); // 09:59 au Cameroun
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(input(past, TO, List.of(stop("DELIVERY", "A")), null, null), NOW))
                .satisfies(e -> assertCode(e, "INT_103"));
    }

    @Test
    void missingFieldsAreAllNamed() {
        AssignmentRequestInput empty = new AssignmentRequestInput(" ", null, null, null, null, null, null, null, null);
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(empty, NOW))
                .satisfies(e -> assertCode(e, "INT_102"))
                .hasMessageContaining("externalRef").hasMessageContaining("fleetId").hasMessageContaining("from")
                .hasMessageContaining("to :").hasMessageContaining("mission :");
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(null, NOW)).satisfies(e -> assertCode(e, "INT_102"));
    }

    @Test
    void missionNeedsObjectDepartureAndAtLeastOneValidStop() {
        AssignmentRequestInput noStops = new AssignmentRequestInput("R", FLEET, FROM, TO, null, null,
                new MissionInput("x".repeat(501), null, List.of()), null, null);
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(noStops, NOW))
                .satisfies(e -> assertCode(e, "INT_102"))
                .hasMessageContaining("mission.object : au plus 500").hasMessageContaining("mission.departureLocation")
                .hasMessageContaining("mission.stops : au moins un arrêt");

        StopInput bad = new StopInput("DROP", " ", 4.0, null, null, null, null, "i".repeat(501), null);
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(input(FROM, TO, List.of(bad), null, null), NOW))
                .satisfies(e -> assertCode(e, "INT_102"))
                .hasMessageContaining("mission.stops[0].type").hasMessageContaining("mission.stops[0].location")
                .hasMessageContaining("mission.stops[0].latitude").hasMessageContaining("mission.stops[0].instructions");
    }

    @Test
    void referencesMustBeCompleteBoundedAndAtMost200() {
        List<ExternalReference> wrong = List.of(new ExternalReference("", "parcel", "1"),
                new ExternalReference("wms", "t".repeat(51), "1"), new ExternalReference("wms", "parcel", "i".repeat(201)));
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(
                input(FROM, TO, List.of(stop("DELIVERY", "A")), wrong, null), NOW))
                .satisfies(e -> assertCode(e, "INT_102"))
                .hasMessageContaining("references[0].system").hasMessageContaining("references[1].type")
                .hasMessageContaining("references[2].id");

        List<ExternalReference> many = new ArrayList<>(Collections.nCopies(150, new ExternalReference("wms", "order", "O")));
        StopInput withRefs = new StopInput("DELIVERY", "A", null, null, null, null, null, null,
                Collections.nCopies(51, new ExternalReference("wms", "parcel", "P")));
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(input(FROM, TO, List.of(withRefs), many, null), NOW))
                .satisfies(e -> assertCode(e, "INT_102")).hasMessageContaining("201 reçues");
        StopInput fifty = new StopInput("DELIVERY", "A", null, null, null, null, null, null,
                Collections.nCopies(50, new ExternalReference("wms", "parcel", "P")));
        assertThat(AssignmentRequestValidator.validate(input(FROM, TO, List.of(fifty), many, null), NOW)).isNotNull();
    }

    @Test
    void stopPlanFollowsThePlanningRules() {
        StopInput outside = new StopInput("DELIVERY", "A", null, null, OffsetDateTime.parse("2026-11-25T13:00:00+01:00"),
                null, null, null, null);
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(input(FROM, TO, List.of(outside), null, null), NOW))
                .satisfies(e -> assertCode(e, "TRP_027"));
        StopInput badPhone = new StopInput("DELIVERY", "A", null, null, null, null, "abc", null, null);
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(input(FROM, TO, List.of(badPhone), null, null), NOW))
                .satisfies(e -> assertCode(e, "TRP_027"));
        List<StopInput> tooMany = Collections.nCopies(21, stop("DELIVERY", "A"));
        assertThatThrownBy(() -> AssignmentRequestValidator.validate(input(FROM, TO, tooMany, null, null), NOW))
                .satisfies(e -> assertCode(e, "TRP_027"));
    }
}
