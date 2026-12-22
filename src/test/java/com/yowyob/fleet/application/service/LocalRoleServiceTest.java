package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.model.FleetRole;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.testsupport.FakeDb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;

/** FleetMan roles held locally for One ID users whose token carries no FLEET_* role. */
class LocalRoleServiceTest {

    FakeDb db = new FakeDb();
    LocalRoleService service = new LocalRoleService(db.client);
    UUID id = UUID.randomUUID();

    @Test
    @DisplayName("Roles come from local markers; unknown person has none")
    void localRoles() {
        StepVerifier.create(service.localRoles(id)).assertNext(r -> assertTrue(r.isEmpty())).verifyComplete();
        db.on("AS super_admin", row("super_admin", false, "company_admin", true, "manager", false, "driver", false));
        StepVerifier.create(service.localRoles(id)).assertNext(r -> assertEquals(Set.of(FleetRole.FLEET_ADMIN), r)).verifyComplete();
        assertEquals(id, db.last("AS super_admin").bindings().get("id"));
        assertTrue(db.last("AS super_admin").sql().contains("approval_status, 'APPROVED') = 'APPROVED'"));
        StepVerifier.create(service.localRoles(null)).assertNext(r -> assertTrue(r.isEmpty())).verifyComplete();
    }

    @Test
    @DisplayName("enrich() keeps the token roles and adds the local ones")
    void enrich() {
        db.on("AS super_admin", row("super_admin", false, "company_admin", false, "manager", true, "driver", true));
        var user = new AuthPort.UserDetail(id, "u", null, null, null, null, "FLEET", List.of("FLEET_MANAGER"),
                List.of("perm"), null, null, null, null, true, null);
        StepVerifier.create(service.enrich(user))
                .assertNext(u -> {
                    assertEquals(List.of("FLEET_MANAGER", "FLEET_DRIVER"), u.roles());
                    assertEquals(List.of("perm"), u.permissions());
                })
                .verifyComplete();
        assertEquals(FleetRole.FLEET_ADMIN, LocalRoleService.primary(Set.of(FleetRole.FLEET_DRIVER, FleetRole.FLEET_ADMIN)));
        assertNull(LocalRoleService.primary(Set.of()));
    }
}
