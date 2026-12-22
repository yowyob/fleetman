package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.ports.in.AuthUseCase;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.domain.ports.out.DriverPersistencePort;
import com.yowyob.fleet.domain.ports.out.MailPort;
import com.yowyob.fleet.domain.ports.out.SmsPort;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Self-service driver registration: request, manager review, activation code and account creation. */
class DriverRegistrationServiceTest {

    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    MailPort mail = Reactive.mock(MailPort.class);
    SmsPort sms = Reactive.mock(SmsPort.class);
    DriverService drivers = Reactive.mock(DriverService.class);
    DriverPersistencePort driverPersistence = Reactive.mock(DriverPersistencePort.class);
    PlanLimitGuard planLimitGuard = Reactive.mock(PlanLimitGuard.class);
    AuthUseCase authUseCase = Reactive.mock(AuthUseCase.class);
    SsoLocalAccounts ssoAccounts = Reactive.mock(SsoLocalAccounts.class);
    com.yowyob.fleet.domain.ports.out.ExternalMembershipPort membership =
            Reactive.mock(com.yowyob.fleet.domain.ports.out.ExternalMembershipPort.class);
    FleetAgencyProvisioner agencies = Reactive.mock(FleetAgencyProvisioner.class);
    FakeDb db = new FakeDb();
    DriverRegistrationService service;

    final UUID manager = UUID.randomUUID();
    final UUID fleet = UUID.randomUUID();
    final UUID regId = UUID.randomUUID();
    static final String VALID_PASSWORD = "Secure#Pass1";

    @BeforeEach
    void setUp() {
        service = new DriverRegistrationService(db.client, accessScope, new AppNotifier(db.client), mail, sms, drivers,
                driverPersistence, planLimitGuard, authUseCase, ssoAccounts, membership, agencies);
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        db.on("WHERE f.registration_code = :code", row("id", fleet, "name", "North"));
        db.on("FROM fleet.driver_registrations\n", row("n", 0L));
        db.on("SELECT COUNT(*) AS n FROM fleet.drivers", row("n", 0L));
        db.on("SELECT COUNT(*) AS n FROM fleet.users", row("n", 0L));
        db.on("WHERE fleet_id = :fleet AND status = 'PENDING'", row("n", 0L));
        db.on("SELECT manager_id FROM fleet.fleets", row("manager_id", manager));
    }

    private static void assertCode(Throwable e, String code) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(code, ((DomainException) e).getBusinessCode());
    }

    private DriverRegistrationService.RegistrationRequest request(String phone, String email) {
        return new DriverRegistrationService.RegistrationRequest(" ab-c 123 ", " Jean ", " Kamga ", phone, email, " ce 123 ");
    }

    private Map<String, Object> registration(String status, LocalDateTime expires, Integer attempts, String email, String phone) {
        Map<String, Object> r = new java.util.HashMap<>();
        r.put("id", regId);
        r.put("fleet_id", fleet);
        r.put("fleet_name", "North");
        r.put("first_name", "Jean");
        r.put("last_name", "Kamga");
        r.put("phone", phone);
        r.put("email", email);
        r.put("licence_number", "CE 123");
        r.put("status", status);
        r.put("rejection_reason", null);
        r.put("activation_code", "ABCD2345");
        r.put("code_expires_at", expires);
        r.put("failed_attempts", attempts);
        r.put("code_sent_at", null);
        r.put("code_sent_channels", null);
        r.put("driver_user_id", null);
        r.put("activated_at", null);
        r.put("onboarding_completed_at", null);
        r.put("created_at", LocalDateTime.now());
        r.put("reviewed_at", null);
        return r;
    }

    // ── Phase 1 ────────────────────────────────────────────────────────

    @Test
    @DisplayName("A request needs names, licence, a valid contact and a fleet code")
    void submit_validation() {
        StepVerifier.create(service.submit(new DriverRegistrationService.RegistrationRequest("C", " ", "K", "699000000", null, "L")))
                .expectErrorSatisfies(e -> assertCode(e, "REG_001")).verify();
        StepVerifier.create(service.submit(new DriverRegistrationService.RegistrationRequest("C", "J", "K".repeat(101), "699000000", null, "L")))
                .expectErrorSatisfies(e -> assertCode(e, "REG_001")).verify();
        StepVerifier.create(service.submit(request(null, " "))).expectErrorSatisfies(e -> assertCode(e, "REG_002")).verify();
        StepVerifier.create(service.submit(request("12", null))).expectErrorSatisfies(e -> assertCode(e, "REG_003")).verify();
        StepVerifier.create(service.submit(request(null, "not-an-email"))).expectErrorSatisfies(e -> assertCode(e, "REG_003")).verify();
        StepVerifier.create(service.submit(new DriverRegistrationService.RegistrationRequest(" -- ", "J", "K", "699000000", null, "L")))
                .expectErrorSatisfies(e -> assertCode(e, "REG_004")).verify();
        db.onRows("WHERE f.registration_code = :code", List.of());
        StepVerifier.create(service.submit(request("699000000", null))).expectErrorSatisfies(e -> assertCode(e, "REG_005")).verify();
    }

    @Test
    @DisplayName("Duplicates are refused: open request, licence already used, e-mail already used, full queue")
    void submit_duplicates() {
        db.on("FROM fleet.driver_registrations\n", row("n", 1L));
        StepVerifier.create(service.submit(request("699000000", "J@X.CM"))).expectErrorSatisfies(e -> assertCode(e, "REG_006")).verify();
        db.on("FROM fleet.driver_registrations\n", row("n", 0L));
        db.on("SELECT COUNT(*) AS n FROM fleet.drivers", row("n", 1L));
        StepVerifier.create(service.submit(request("699000000", "j@x.cm"))).expectErrorSatisfies(e -> assertCode(e, "REG_007")).verify();
        db.on("SELECT COUNT(*) AS n FROM fleet.drivers", row("n", 0L));
        db.on("SELECT COUNT(*) AS n FROM fleet.users", row("n", 1L));
        StepVerifier.create(service.submit(request("699000000", "j@x.cm"))).expectErrorSatisfies(e -> assertCode(e, "REG_008")).verify();
        db.on("SELECT COUNT(*) AS n FROM fleet.users", row("n", 0L));
        db.on("WHERE fleet_id = :fleet AND status = 'PENDING'", row("n", 30L));
        StepVerifier.create(service.submit(request("699000000", null))).expectErrorSatisfies(e -> assertCode(e, "REG_009")).verify();
    }

    @Test
    @DisplayName("A valid request is stored pending with normalised data and the fleet manager is notified")
    void submit_success() {
        StepVerifier.create(service.submit(request("+237 699-000-000", " J@X.CM ")))
                .assertNext(s -> {
                    assertEquals("North", s.fleetName());
                    assertEquals("PENDING", s.status());
                })
                .verifyComplete();
        var insert = db.last("INSERT INTO fleet.driver_registrations").bindings();
        assertEquals("Jean", insert.get("first"));
        assertEquals("CE 123", insert.get("licence"));
        assertEquals("+237699000000", insert.get("phone"));
        assertEquals("j@x.cm", insert.get("email"));
        assertEquals("ABC123", db.last("WHERE f.registration_code = :code").bindings().get("code"));
        assertEquals(manager, db.last("INSERT INTO fleet.notifications").bindings().get("user"));
    }

    // ── Manager review ─────────────────────────────────────────────────

    @Test
    @DisplayName("Approving checks the plan limit and generates a 72 h code; only pending requests")
    void approve() {
        db.on("WHERE r.id = :id", registration("PENDING", null, 0, "j@x.cm", null));
        StepVerifier.create(service.approve(manager, regId)).expectNextCount(1).verifyComplete();
        verify(planLimitGuard).assertCanCreateDriver(manager);
        String code = (String) db.last("SET status = 'APPROVED', activation_code").bindings().get("code");
        assertEquals(8, code.length());
        assertTrue(code.matches("[A-HJKMNP-Z2-9]+"));
        db.on("WHERE r.id = :id", registration("ACTIVATED", null, 0, "j@x.cm", null));
        StepVerifier.create(service.approve(manager, regId)).expectErrorSatisfies(e -> assertCode(e, "REG_012")).verify();
        db.onRows("WHERE r.id = :id", List.of());
        StepVerifier.create(service.approve(manager, regId)).expectErrorSatisfies(e -> assertCode(e, "REG_011")).verify();
    }

    // ── Yowyob One ID (088) ────────────────────────────────────────────

    private com.yowyob.fleet.domain.model.SsoIdentity oneId(UUID sub, String email) {
        return new com.yowyob.fleet.domain.model.SsoIdentity(sub, sub, email, "jdoe", null, null, null, "tok");
    }

    @Test
    @DisplayName("One ID request: no phone or e-mail needed, account id kept, refused when already a driver")
    void submitAsOneIdUser() {
        UUID sub = UUID.randomUUID();
        db.on("AS open_requests", row("open_requests", 0L, "already_driver", 0L, "licence_taken", 0L));
        var req = new DriverRegistrationService.RegistrationRequest("abc-123", "Jean", "Doe", null, null, "lt 99");
        StepVerifier.create(service.submitAsOneIdUser(oneId(sub, "J@X.cm"), req))
                .assertNext(s -> assertEquals("PENDING", s.status())).verifyComplete();
        var insert = db.last("INSERT INTO fleet.driver_registrations").bindings();
        assertEquals(sub, insert.get("kernel"));
        assertEquals("j@x.cm", insert.get("email"));
        assertEquals("LT 99", insert.get("licence"));
        db.on("AS open_requests", row("open_requests", 0L, "already_driver", 1L, "licence_taken", 0L));
        StepVerifier.create(service.submitAsOneIdUser(oneId(sub, null), req))
                .expectErrorSatisfies(e -> assertCode(e, "REG_019")).verify();
        StepVerifier.create(service.submitAsOneIdUser(null, req))
                .expectErrorSatisfies(e -> assertCode(e, "REG_018")).verify();
    }

    @Test
    @DisplayName("Approving a One ID request attaches the existing account: no activation code, ACTIVATED")
    void approveOneIdRequestAttachesAccount() {
        UUID sub = UUID.randomUUID();
        db.on("WHERE r.id = :id", registration("PENDING", null, 0, "j@x.cm", null));
        db.on("SELECT kernel_user_id FROM fleet.driver_registrations", row("kernel_user_id", sub));
        var user = com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity.builder().id(sub).build();
        when(ssoAccounts.ensure(any(), eq("APPROVED"))).thenReturn(Mono.just(user));
        when(driverPersistence.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        StepVerifier.create(service.approve(manager, regId)).expectNextCount(1).verifyComplete();
        verify(planLimitGuard).assertCanCreateDriver(manager);
        verify(driverPersistence).save(argThat(d -> sub.equals(d.userId()) && fleet.equals(d.fleetId())));
        assertEquals(sub, db.last("SET status = 'ACTIVATED', driver_user_id").bindings().get("driver"));
        assertFalse(db.ran("SET status = 'APPROVED', activation_code"));
        verifyNoInteractions(authUseCase);
    }

    @Test
    @DisplayName("Rejecting needs a reason and is possible while pending or approved")
    void reject() {
        StepVerifier.create(service.reject(manager, regId, " ")).expectErrorSatisfies(e -> assertCode(e, "REG_013")).verify();
        db.on("WHERE r.id = :id", registration("APPROVED", LocalDateTime.now().plusHours(1), 0, null, "699000000"));
        StepVerifier.create(service.reject(manager, regId, " Unknown driver ")).expectNextCount(1).verifyComplete();
        assertEquals("Unknown driver", db.last("SET status = 'REJECTED'").bindings().get("reason"));
        db.on("WHERE r.id = :id", registration("REJECTED", null, 0, null, "699000000"));
        StepVerifier.create(service.reject(manager, regId, "again")).expectErrorSatisfies(e -> assertCode(e, "REG_012")).verify();
    }

    @Test
    @DisplayName("The registration view shows the formatted code and its expiry and lock state")
    void registrationView() {
        db.on("WHERE r.id = :id", registration("APPROVED", LocalDateTime.now().minusHours(1), 5, null, "699000000"));
        StepVerifier.create(service.regenerateCode(manager, regId))
                .assertNext(r -> {
                    assertEquals("ABCD-2345", r.activationCode());
                    assertTrue(r.codeExpired());
                    assertTrue(r.codeLocked());
                    assertNull(r.onboardingCompleted());
                })
                .verifyComplete();
        assertTrue(db.ran("SET activation_code = :code, code_expires_at = :expires, failed_attempts = 0"));
        db.on("f.manager_id = :me\n", registration("PENDING", null, 0, null, null));
        db.on("WHERE f.manager_id = :me AND r.status = 'PENDING'", row("n", 4L));
        StepVerifier.create(service.list(manager)).assertNext(r -> assertNull(r.activationCode())).verifyComplete();
        StepVerifier.create(service.pendingCount(manager)).expectNext(4L).verifyComplete();
    }

    @Test
    @DisplayName("Sending the code uses e-mail and SMS, masks destinations and records delivered channels")
    void sendCode() {
        db.on("WHERE r.id = :id", registration("APPROVED", LocalDateTime.now().plusHours(10), 0, "jean@x.cm", "+237699000123"));
        when(mail.sendEmail(eq("jean@x.cm"), any(), any())).thenReturn(Mono.just(true));
        when(sms.sendSms(eq("+237699000123"), any())).thenReturn(Mono.error(new RuntimeException("sms down")));
        StepVerifier.create(service.sendCode(manager, regId))
                .assertNext(r -> {
                    assertEquals(2, r.deliveries().size());
                    assertEquals("j***@x.cm", r.deliveries().get(0).destination());
                    assertTrue(r.deliveries().get(0).delivered());
                    assertEquals("***123", r.deliveries().get(1).destination());
                    assertFalse(r.deliveries().get(1).delivered());
                })
                .verifyComplete();
        assertEquals("EMAIL", db.last("SET code_sent_at = :now").bindings().get("channels"));
        db.on("WHERE r.id = :id", registration("APPROVED", LocalDateTime.now().minusHours(1), 0, "jean@x.cm", null));
        StepVerifier.create(service.sendCode(manager, regId)).expectErrorSatisfies(e -> assertCode(e, "REG_014")).verify();
        db.on("WHERE r.id = :id", registration("PENDING", null, 0, "jean@x.cm", null));
        StepVerifier.create(service.sendCode(manager, regId)).expectErrorSatisfies(e -> assertCode(e, "REG_012")).verify();
    }

    @Test
    @DisplayName("Fleet registration codes are created on first display and can be regenerated")
    void fleetCodes() {
        UUID other = UUID.randomUUID();
        db.on("SELECT id, name, registration_code", row("id", fleet, "name", "North", "registration_code", "XYZ234"),
                row("id", other, "name", "South", "registration_code", null));
        StepVerifier.create(service.fleetCodes(manager).collectList())
                .assertNext(list -> {
                    assertEquals("XYZ234", list.get(0).code());
                    assertEquals(6, list.get(1).code().length());
                })
                .verifyComplete();
        db.on("SELECT name FROM fleet.fleets", row("name", "North"));
        StepVerifier.create(service.regenerateFleetCode(manager, fleet))
                .assertNext(c -> assertEquals("North", c.fleetName())).verifyComplete();
    }

    // ── Phase 2 : activation ───────────────────────────────────────────

    private Map<String, Object> pending(String code, LocalDateTime expires, int attempts) {
        return row("id", regId, "fleet_id", fleet, "first_name", "Jean", "last_name", "Kamga", "phone", "+237699000000",
                "email", null, "licence_number", "CE 123", "activation_code", code, "code_expires_at", expires,
                "failed_attempts", attempts, "manager_id", manager, "fleet_name", "North");
    }

    @Test
    @DisplayName("Activation refuses weak passwords, unknown contacts, locked, expired or wrong codes")
    void activate_refusals() {
        StepVerifier.create(service.activate(new DriverRegistrationService.ActivationRequest("699000000", "ABCD2345", "weak")))
                .expectErrorSatisfies(e -> assertCode(e, "REG_010")).verify();
        StepVerifier.create(service.activate(new DriverRegistrationService.ActivationRequest(" ", "ABCD2345", VALID_PASSWORD)))
                .expectErrorSatisfies(e -> assertCode(e, "REG_015")).verify();
        StepVerifier.create(service.activate(new DriverRegistrationService.ActivationRequest("+237699000000", "ABCD-2345", VALID_PASSWORD)))
                .expectErrorSatisfies(e -> assertCode(e, "REG_015")).verify();
        db.on("WHERE r.status = 'APPROVED'", pending("ABCD2345", LocalDateTime.now().plusHours(1), 5));
        StepVerifier.create(service.activate(new DriverRegistrationService.ActivationRequest("+237699000000", "ABCD-2345", VALID_PASSWORD)))
                .expectErrorSatisfies(e -> assertCode(e, "REG_016")).verify();
        db.on("WHERE r.status = 'APPROVED'", pending("ABCD2345", LocalDateTime.now().minusHours(1), 0));
        StepVerifier.create(service.activate(new DriverRegistrationService.ActivationRequest("+237699000000", "ABCD-2345", VALID_PASSWORD)))
                .expectErrorSatisfies(e -> assertCode(e, "REG_017")).verify();
        db.on("WHERE r.status = 'APPROVED'", pending("ABCD2345", LocalDateTime.now().plusHours(1), 0));
        StepVerifier.create(service.activate(new DriverRegistrationService.ActivationRequest("+237699000000", "WXYZ-9999", VALID_PASSWORD)))
                .expectErrorSatisfies(e -> assertCode(e, "REG_015")).verify();
        assertTrue(db.ran("failed_attempts = failed_attempts + 1"));
        db.onUpdate("SET status = 'ACTIVATING'", 0);
        StepVerifier.create(service.activate(new DriverRegistrationService.ActivationRequest("+237699000000", "abcd 2345", VALID_PASSWORD)))
                .expectErrorSatisfies(e -> assertCode(e, "REG_015")).verify();
    }

    @Test
    @DisplayName("A correct code creates the driver account, activates the employment and logs the driver in")
    void activate_success() {
        db.on("WHERE r.status = 'APPROVED'", pending("ABCD2345", LocalDateTime.now().plusHours(1), 0));
        UUID driverId = UUID.randomUUID();
        when(drivers.registerDriver(eq(fleet), any(), eq(manager)))
                .thenReturn(Mono.just(new Driver(driverId, fleet, "CE 123", "ACTIVE", null, null, null)));
        AuthPort.AuthResponse auth = new AuthPort.AuthResponse("access", "refresh", null);
        when(authUseCase.login(any(), eq(VALID_PASSWORD))).thenReturn(Mono.just(auth));
        StepVerifier.create(service.activate(new DriverRegistrationService.ActivationRequest("+237 699 000 000", "abcd-2345", VALID_PASSWORD)))
                .assertNext(a -> {
                    assertTrue(a.username().startsWith("jean.kamga."));
                    assertEquals(auth, a.auth());
                })
                .verifyComplete();
        verify(drivers).registerDriver(eq(fleet), argThat(r -> r.email().endsWith("@fleetman.local")), eq(manager));
        verify(driverPersistence).updateEmployment(eq(driverId), eq("ACTIVE"), any(), isNull(), isNull());
        assertEquals(driverId, db.last("SET status = 'ACTIVATED'").bindings().get("driver"));
        assertEquals(manager, db.last("INSERT INTO fleet.notifications").bindings().get("user"));
    }

    @Test
    @DisplayName("If the account creation fails the request is released for another try")
    void activate_rollback() {
        db.on("WHERE r.status = 'APPROVED'", pending("ABCD2345", LocalDateTime.now().plusHours(1), 0));
        when(drivers.registerDriver(any(), any(), any())).thenReturn(Mono.error(new IllegalStateException("kernel down")));
        StepVerifier.create(service.activate(new DriverRegistrationService.ActivationRequest("+237699000000", "ABCD2345", VALID_PASSWORD)))
                .expectErrorMessage("kernel down").verify();
        assertTrue(db.ran("SET status = 'APPROVED' WHERE id = :id AND status = 'ACTIVATING'"));
    }

    @Test
    @DisplayName("Usernames are ASCII and dotted; codes are formatted by groups of four")
    void pureRules() {
        assertEquals("eloise.ngo.bata", DriverRegistrationService.usernameBase("Éloïse", "Ngo  Bata"));
        assertEquals("chauffeur", DriverRegistrationService.usernameBase("", "!"));
        assertEquals("ABCD-2345", DriverRegistrationService.formatCode("ABCD2345"));
        assertEquals("ABC", DriverRegistrationService.formatCode("ABC"));
        assertEquals("***@x.cm", DriverRegistrationService.maskEmail("j@x.cm"));
        assertEquals("***", DriverRegistrationService.maskPhone("123"));
    }
}
