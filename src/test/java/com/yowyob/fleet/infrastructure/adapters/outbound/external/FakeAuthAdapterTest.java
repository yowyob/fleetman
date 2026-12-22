package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.exception.AuthException;
import com.yowyob.fleet.domain.ports.in.AuthUseCase;
import com.yowyob.fleet.infrastructure.config.bootstrap.DemoTestAccounts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Dev/demo authentication adapter: demo accounts, seeded passwords and in-memory registrations. */
class FakeAuthAdapterTest {

    private final FakeAuthAdapter adapter = new FakeAuthAdapter();

    @AfterEach
    void resetDemoPassword() {
        DemoTestAccounts.configureDemoPassword(null);
    }

    @Test
    void demoAccounts_areIndexedByEmailUsernameAndAliases() {
        assertEquals(DemoTestAccounts.MANAGER_ID, DemoTestAccounts.findByIdentifier(" Manager@FleetMan.cm ").orElseThrow().id());
        assertEquals(DemoTestAccounts.DRIVER_ID, DemoTestAccounts.findByIdentifier("driver1").orElseThrow().id());
        assertTrue(DemoTestAccounts.findById(DemoTestAccounts.ADMIN_ID).isPresent());
        assertTrue(DemoTestAccounts.findByIdentifier("nobody").isEmpty());
        assertEquals(4 + 3 * (1 + 5 + 52), DemoTestAccounts.all().size());
    }

    @Test
    void seededGmailAccounts_acceptUsernameAt123_onlyForGmail() {
        var gmail = DemoTestAccounts.findByIdentifier("manager11@gmail.com").orElseThrow();
        assertTrue(DemoTestAccounts.passwordMatches(gmail, "manager11@123"));
        assertFalse(DemoTestAccounts.passwordMatches(gmail, "wrong"));
        assertFalse(DemoTestAccounts.passwordMatches(gmail, null));
        var internal = DemoTestAccounts.findByIdentifier("admin@fleetman.cm").orElseThrow();
        assertFalse(DemoTestAccounts.passwordMatches(internal, internal.seedPassword()));
        DemoTestAccounts.configureDemoPassword("Demo!2026");
        assertTrue(DemoTestAccounts.passwordMatches(internal, "Demo!2026"));
        assertTrue(DemoTestAccounts.isDemoPassword("Demo!2026"));
        assertEquals("Demo!2026", DemoTestAccounts.demoPassword());
    }

    @Test
    void login_withSeedPassword_returnsFakeTokenAndProfile() {
        StepVerifier.create(adapter.login("driver101@gmail.com", "driver101@123"))
                .assertNext(r -> {
                    assertEquals("fake-token-driver101@gmail.com", r.accessToken());
                    assertEquals(List.of("FLEET_DRIVER"), r.user().roles());
                })
                .verifyComplete();
        StepVerifier.create(adapter.login("driver101@gmail.com", "bad")).expectError(AuthException.class).verify();
        StepVerifier.create(adapter.login("ghost@x.cm", "x")).expectError(AuthException.class).verify();
    }

    @Test
    void tokens_resolveBackToProfiles() {
        StepVerifier.create(adapter.getUserProfile("Bearer fake-token-admin@fleetman.cm"))
                .assertNext(u -> assertEquals(DemoTestAccounts.ADMIN_ID, u.id())).verifyComplete();
        StepVerifier.create(adapter.getUserProfile("real.jwt.token")).expectError(AuthException.class).verify();
        StepVerifier.create(adapter.getUserProfile(" ")).expectError(AuthException.class).verify();
        StepVerifier.create(adapter.getUserProfile("fake-token-unknown")).expectError(AuthException.class).verify();
        StepVerifier.create(adapter.getUserById(DemoTestAccounts.DRIVER_ID, null))
                .assertNext(u -> assertEquals("fleetdriver", u.username())).verifyComplete();
        StepVerifier.create(adapter.getUserById(UUID.randomUUID(), "fake-token-driver"))
                .assertNext(u -> assertEquals(DemoTestAccounts.DRIVER_ID, u.id())).verifyComplete();
        StepVerifier.create(adapter.getUserById(UUID.randomUUID(), null)).expectError(AuthException.class).verify();
        StepVerifier.create(adapter.selectContext("sel", "ctx", null))
                .assertNext(r -> assertEquals(DemoTestAccounts.MANAGER_ID, r.user().id())).verifyComplete();
    }

    @Test
    void registeredAccount_canLoginUpdateProfileAndChangePassword() {
        var cmd = new AuthUseCase.RegisterCommand("newbie", "Secret1!", "newbie@corp.cm", null, "New", "Bie", null, null);
        UUID id = adapter.registerInRemote(cmd).block().user().id();

        StepVerifier.create(adapter.login("newbie", "Secret1!"))
                .assertNext(r -> assertEquals(List.of("FLEET_MANAGER"), r.user().roles())).verifyComplete();
        StepVerifier.create(adapter.getUserById(id, null)).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.getAllUsers("t").filter(u -> u.id().equals(id))).expectNextCount(1).verifyComplete();

        StepVerifier.create(adapter.updateUserProfile(id, "t", new AuthUseCase.UpdateProfileCommand("Renamed", null, null, "renamed@corp.cm")))
                .assertNext(u -> {
                    assertEquals("Renamed", u.firstName());
                    assertEquals("renamed@corp.cm", u.email());
                })
                .verifyComplete();
        StepVerifier.create(adapter.login("renamed@corp.cm", "Secret1!")).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.login("newbie@corp.cm", "Secret1!")).expectError(AuthException.class).verify();

        StepVerifier.create(adapter.changePassword(id, "t", "wrong", "Other2!")).expectError(AuthException.class).verify();
        StepVerifier.create(adapter.changePassword(id, "t", "Secret1!", "Other2!")).verifyComplete();
        StepVerifier.create(adapter.login("renamed@corp.cm", "Other2!")).expectNextCount(1).verifyComplete();
    }

    @Test
    void passwordOverride_appliesToDemoAccounts() {
        assertTrue(adapter.overridePassword("driver@fleetman.cm", "Reset#1"));
        assertFalse(adapter.overridePassword("ghost@x.cm", "x"));
        StepVerifier.create(adapter.login("driver", "Reset#1")).expectNextCount(1).verifyComplete();
        StepVerifier.create(adapter.changePassword(UUID.randomUUID(), "Bearer fake-token-ghost", "a", "b")).verifyComplete();
        StepVerifier.create(adapter.updateUserProfile(UUID.randomUUID(), "fake-token-ghost",
                new AuthUseCase.UpdateProfileCommand(null, null, null, null))).verifyComplete();
    }

    @Test
    void remoteOnlyOperations_areNoOps() {
        StepVerifier.create(adapter.deleteRemoteAccount(UUID.randomUUID(), "t")).verifyComplete();
        StepVerifier.create(adapter.moveUserToService(UUID.randomUUID(), "S", "t")).verifyComplete();
        StepVerifier.create(adapter.updateProfilePicture(UUID.randomUUID(), "t", null)).verifyComplete();
        StepVerifier.create(adapter.refresh("r")).verifyComplete();
        StepVerifier.create(adapter.roleExists("R")).expectNext(true).verifyComplete();
        StepVerifier.create(adapter.createRole("R")).verifyComplete();
    }
}
