package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.DocumentCatalog.TargetType;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Driver onboarding after account activation: profile, mandatory pieces, completion or skip. */
class DriverOnboardingServiceTest {

    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    DocumentService documents = Reactive.mock(DocumentService.class);
    FakeDb db = new FakeDb();
    DriverOnboardingService service = new DriverOnboardingService(db.client, accessScope, documents, new AppNotifier(db.client));

    final UUID driver = UUID.randomUUID();
    final UUID manager = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        db.on("SELECT fleet_id FROM fleet.drivers", row("fleet_id", fleet));
        db.on("SELECT manager_id FROM fleet.fleets", row("manager_id", manager));
        profile(null, null);
        checklist("MISSING");
    }

    private void profile(String photo, LocalDate birth) {
        db.on("JOIN fleet.users u ON u.id = d.user_id", row("first_name", "Jean", "last_name", "Kamga", "phone", "+237699000000",
                "email", "jean.kamga.ab12@fleetman.local", "photo_url", photo, "licence_number", "CE 1", "birth_date", birth,
                "address", photo == null ? null : "Bastos", "emergency_contact_name", photo == null ? null : "Marie",
                "emergency_contact_phone", photo == null ? null : "+237677000000", "fleet_name", "North"));
    }

    private void checklist(String licenceState) {
        when(documents.checklist(any(), eq(TargetType.DRIVER), eq(driver))).thenReturn(Flux.just(
                new DocumentService.ChecklistItem("DRIVING_LICENSE", true, true, licenceState, null, null, false, null, null),
                new DocumentService.ChecklistItem("ID_CARD", false, false, "MISSING", null, null, false, null, null)));
    }

    private static void assertCode(Throwable e, String code) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(code, ((DomainException) e).getBusinessCode());
    }

    @Test
    @DisplayName("Status lists missing profile fields and mandatory pieces, hiding technical e-mails")
    void status() {
        StepVerifier.create(service.status(driver))
                .assertNext(o -> {
                    assertFalse(o.completed());
                    assertNull(o.profile().email());
                    assertTrue(o.missingProfile().containsAll(java.util.List.of("PHOTO", "BIRTH_DATE", "ADDRESS")));
                    assertEquals(1, o.documents().size());
                    assertEquals(java.util.List.of("DRIVING_LICENSE"), o.missingDocuments());
                    assertFalse(o.canComplete());
                })
                .verifyComplete();
        db.onRows("JOIN fleet.users u ON u.id = d.user_id", java.util.List.of());
        StepVerifier.create(service.status(driver)).expectErrorSatisfies(e -> assertCode(e, "DRV_018")).verify();
    }

    @Test
    @DisplayName("Profile update validates age, lengths and phones before saving")
    void updateProfile_validation() {
        StepVerifier.create(service.updateProfile(driver, new DriverOnboardingService.ProfileUpdate(LocalDate.now().minusYears(16),
                null, null, null, null))).expectErrorSatisfies(e -> assertCode(e, "ONB_001")).verify();
        StepVerifier.create(service.updateProfile(driver, new DriverOnboardingService.ProfileUpdate(null, "x".repeat(256),
                null, null, null))).expectErrorSatisfies(e -> assertCode(e, "ONB_001")).verify();
        StepVerifier.create(service.updateProfile(driver, new DriverOnboardingService.ProfileUpdate(null, null, null,
                "12", null))).expectErrorSatisfies(e -> assertCode(e, "ONB_001")).verify();
    }

    @Test
    @DisplayName("Profile update stores normalised values and fills a missing account phone")
    void updateProfile_success() {
        LocalDate birth = LocalDate.now().minusYears(30);
        StepVerifier.create(service.updateProfile(driver, new DriverOnboardingService.ProfileUpdate(birth, "  Rue   1 ",
                        " Marie ", "+237 677-000-000", "699 000 000")))
                .expectNextCount(1).verifyComplete();
        var b = db.last("UPDATE fleet.drivers SET\n").bindings();
        assertEquals("Rue 1", b.get("address"));
        assertEquals("+237677000000", b.get("contactPhone"));
        assertEquals("699000000", db.last("UPDATE fleet.users SET phone").bindings().get("phone"));
    }

    @Test
    @DisplayName("Completion is refused while the profile or mandatory pieces are missing")
    void complete_refused() {
        StepVerifier.create(service.complete(driver)).expectErrorSatisfies(e -> {
            assertCode(e, "ONB_002");
            assertTrue(e.getMessage().contains("permis de conduire"));
        }).verify();
    }

    @Test
    @DisplayName("A complete profile with a pending licence completes onboarding and notifies the fleet manager")
    void complete_success() {
        profile("https://photo", LocalDate.now().minusYears(30));
        checklist("PENDING");
        StepVerifier.create(service.complete(driver)).expectNextCount(1).verifyComplete();
        assertTrue(db.ran("SET onboarding_completed_at = :now"));
        assertEquals("Inscription terminée", db.last("INSERT INTO fleet.notifications").bindings().get("title"));
        assertEquals(manager, db.last("INSERT INTO fleet.notifications").bindings().get("user"));
    }

    @Test
    @DisplayName("Skipping opens the workspace but warns the manager; a completed onboarding is left as is")
    void skip() {
        StepVerifier.create(service.skip(driver)).expectNextCount(1).verifyComplete();
        assertEquals("Inscription à compléter", db.last("INSERT INTO fleet.notifications").bindings().get("title"));
        int notifications = db.count("INSERT INTO fleet.notifications");
        db.on("SELECT onboarding_completed_at", row("onboarding_completed_at", LocalDateTime.now()));
        StepVerifier.create(service.skip(driver)).assertNext(o -> assertTrue(o.completed())).verifyComplete();
        StepVerifier.create(service.complete(driver)).assertNext(o -> assertTrue(o.completed())).verifyComplete();
        assertEquals(notifications, db.count("INSERT INTO fleet.notifications"));
    }
}
