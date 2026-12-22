package com.yowyob.fleet.infrastructure.support;

import com.yowyob.fleet.domain.ports.out.AuthPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Small factory for authenticated principals used across infrastructure tests. */
public final class TestAuth {

    private TestAuth() {}

    public static AuthPort.UserDetail user(UUID id, String... roles) {
        return new AuthPort.UserDetail(id, "user-" + id, "user@test.local", "+237600000000",
                "First", "Last", "FLEET", Arrays.asList(roles), List.of(),
                null, "ACME", null, null, true, null);
    }

    public static Authentication auth(UUID id, String... roles) {
        List<SimpleGrantedAuthority> authorities = Arrays.stream(roles)
                .map(r -> r.startsWith("ROLE_") ? r : "ROLE_" + r)
                .map(SimpleGrantedAuthority::new)
                .toList();
        return new UsernamePasswordAuthenticationToken(user(id, roles), "token", authorities);
    }

    public static Authentication admin(UUID id) {
        return auth(id, "FLEET_ADMIN");
    }

    public static Authentication manager(UUID id) {
        return auth(id, "FLEET_MANAGER");
    }

    public static Authentication driver(UUID id) {
        return auth(id, "FLEET_DRIVER");
    }

    public static Authentication superAdmin(UUID id) {
        return auth(id, "FLEET_SUPER_ADMIN");
    }
}
