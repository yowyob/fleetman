package com.yowyob.fleet.infrastructure.config.security;

import com.yowyob.fleet.domain.exception.AuthException;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JwtAuthenticationManagerTest {

    private final AuthPort authPort = mock(AuthPort.class);
    private final UserLocalR2dbcRepository repo = mock(UserLocalR2dbcRepository.class);
    private final JwtAuthenticationManager manager = new JwtAuthenticationManager(authPort, repo, passthroughRoles());
    private final UUID kernelId = UUID.randomUUID();

    private AuthPort.UserDetail kernelUser(List<String> roles, List<String> perms) {
        return new AuthPort.UserDetail(kernelId, "joe", "joe@x", null, "Joe", "Doe", "FLEET",
                roles, perms, null, null, null, null, true, null);
    }

    private Authentication bearer() {
        return new UsernamePasswordAuthenticationToken("tok", "tok");
    }

    @Test
    void firstLogin_withoutLocalAccount_keepsKernelIdAndPrefixesRoles() {
        when(authPort.getUserProfile("tok")).thenReturn(Mono.just(kernelUser(
                List.of("FLEET_MANAGER", "ROLE_USER"), Arrays.asList("VEHICLE_READ", "", null))));
        when(repo.findById(kernelId)).thenReturn(Mono.empty());
        when(repo.findByKernelId(kernelId)).thenReturn(Mono.empty());

        StepVerifier.create(manager.authenticate(bearer()))
                .assertNext(auth -> {
                    assertEquals(kernelId, ((AuthPort.UserDetail) auth.getPrincipal()).id());
                    assertEquals("tok", auth.getCredentials());
                    List<String> authorities = auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
                    assertEquals(List.of("ROLE_FLEET_MANAGER", "ROLE_USER", "VEHICLE_READ"), authorities);
                })
                .verifyComplete();
    }

    @Test
    void localAccountFoundByKernelId_rebindsPrincipalToLocalId() {
        UUID localId = UUID.randomUUID();
        when(authPort.getUserProfile("tok")).thenReturn(Mono.just(kernelUser(List.of("FLEET_DRIVER"), null)));
        when(repo.findById(kernelId)).thenReturn(Mono.empty());
        when(repo.findByKernelId(kernelId)).thenReturn(Mono.just(UserLocalEntity.builder().id(localId).isActive(true).build()));

        StepVerifier.create(manager.authenticate(bearer()))
                .assertNext(auth -> {
                    AuthPort.UserDetail u = (AuthPort.UserDetail) auth.getPrincipal();
                    assertEquals(localId, u.id());
                    assertEquals("joe", u.username());
                    assertTrue(u.isActive());
                })
                .verifyComplete();
    }

    @Test
    void deletedLocalAccount_isRejectedAsDisabled() {
        when(authPort.getUserProfile("tok")).thenReturn(Mono.just(kernelUser(List.of("FLEET_DRIVER"), null)));
        when(repo.findById(kernelId)).thenReturn(Mono.just(
                UserLocalEntity.builder().id(kernelId).isActive(true).deletedAt(Instant.now()).build()));
        when(repo.findByKernelId(kernelId)).thenReturn(Mono.empty());

        StepVerifier.create(manager.authenticate(bearer())).expectError(DisabledException.class).verify();
    }

    @Test
    void inactiveLocalAccount_isRejectedAsDisabled() {
        when(authPort.getUserProfile("tok")).thenReturn(Mono.just(kernelUser(List.of("FLEET_DRIVER"), null)));
        when(repo.findById(kernelId)).thenReturn(Mono.just(UserLocalEntity.builder().id(kernelId).isActive(false).build()));
        when(repo.findByKernelId(kernelId)).thenReturn(Mono.empty());

        StepVerifier.create(manager.authenticate(bearer())).expectError(DisabledException.class).verify();
    }

    @Test
    void expiredToken_mapsToCredentialsExpired() {
        when(authPort.getUserProfile("tok")).thenReturn(Mono.error(AuthException.tokenExpired()));
        StepVerifier.create(manager.authenticate(bearer())).expectError(CredentialsExpiredException.class).verify();
    }

    @Test
    void otherAuthException_mapsToBadCredentials() {
        when(authPort.getUserProfile("tok")).thenReturn(Mono.error(AuthException.invalidCredentials()));
        StepVerifier.create(manager.authenticate(bearer())).expectError(BadCredentialsException.class).verify();
    }

    @Test
    void unexpectedError_mapsToBadCredentials() {
        when(authPort.getUserProfile("tok")).thenReturn(Mono.error(new IllegalStateException()));
        StepVerifier.create(manager.authenticate(bearer()))
                .expectErrorSatisfies(e -> {
                    assertTrue(e instanceof BadCredentialsException);
                    assertEquals("Authentification refusée", e.getMessage());
                })
                .verify();
    }

    @Test
    void oneIdTokenWithoutFleetRoles_getsLocalRolesFromLocalRoleService() {
        com.yowyob.fleet.application.service.LocalRoleService roles =
                org.mockito.Mockito.mock(com.yowyob.fleet.application.service.LocalRoleService.class);
        org.mockito.Mockito.when(roles.enrich(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            AuthPort.UserDetail u = inv.getArgument(0);
            return Mono.just(new AuthPort.UserDetail(u.id(), u.username(), u.email(), u.phone(), u.firstName(),
                    u.lastName(), u.service(), List.of("FLEET_ADMIN"), u.permissions(), u.photoUrl(),
                    u.companyName(), u.licenceNumber(), u.vehicleId(), u.isActive(), u.lastLoginAt()));
        });
        JwtAuthenticationManager withLocal = new JwtAuthenticationManager(authPort, repo, roles);
        when(authPort.getUserProfile("tok")).thenReturn(Mono.just(kernelUser(List.of(), List.of())));
        when(repo.findById(kernelId)).thenReturn(Mono.empty());
        when(repo.findByKernelId(kernelId)).thenReturn(Mono.empty());

        StepVerifier.create(withLocal.authenticate(bearer()))
                .assertNext(auth -> assertEquals(List.of("ROLE_FLEET_ADMIN"),
                        auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList()))
                .verifyComplete();
    }

    private static com.yowyob.fleet.application.service.LocalRoleService passthroughRoles() {
        com.yowyob.fleet.application.service.LocalRoleService roles =
                org.mockito.Mockito.mock(com.yowyob.fleet.application.service.LocalRoleService.class);
        org.mockito.Mockito.when(roles.enrich(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        return roles;
    }
}
