package com.yowyob.fleet.infrastructure.config.security;

import com.yowyob.fleet.domain.exception.AuthException;
import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.CredentialsExpiredException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthenticationManager implements ReactiveAuthenticationManager {

    private final AuthPort authPort;
    private final UserLocalR2dbcRepository userRepo;
    private final com.yowyob.fleet.application.service.LocalRoleService localRoleService;

    @Override
    public Mono<Authentication> authenticate(Authentication authentication) {
        String token = (String) authentication.getCredentials();

        return authPort.getUserProfile(token)
                .flatMap(this::resolveAndRebind)
                .flatMap(localRoleService::enrich)
                .map(userDetail -> {
                    List<SimpleGrantedAuthority> authorities = new ArrayList<>();
                    userDetail.roles().stream()
                            .map(role -> role.startsWith("ROLE_") ? role : "ROLE_" + role)
                            .map(SimpleGrantedAuthority::new)
                            .forEach(authorities::add);
                    if (userDetail.permissions() != null) {
                        userDetail.permissions().stream()
                                .filter(p -> p != null && !p.isBlank())
                                .map(SimpleGrantedAuthority::new)
                                .forEach(authorities::add);
                    }
                    return new UsernamePasswordAuthenticationToken(
                            userDetail,
                            token,
                            authorities
                    );
                })
                .cast(Authentication.class)
                .onErrorResume(AuthException.class, auth -> Mono.error(toAuthenticationException(auth)))
                .onErrorResume(DomainException.class, domain -> Mono.error(toAuthenticationException(domain)))
                .onErrorResume(e -> {
                    log.warn("🔐 Accès refusé : {}", e.getMessage());
                    return Mono.error(e instanceof AuthenticationException
                            ? e
                            : new BadCredentialsException(
                                    e.getMessage() != null ? e.getMessage() : "Authentification refusée", e));
                });
    }

    private AuthenticationException toAuthenticationException(DomainException ex) {
        if (ex instanceof AuthException auth) {
            return switch (auth.getBusinessCode()) {
                case "AUTH_005" -> new CredentialsExpiredException(auth.getMessage(), auth);
                case "AUTH_002", "AUTH_003" -> new DisabledException(auth.getMessage(), auth);
                default -> new BadCredentialsException(auth.getMessage(), auth);
            };
        }
        return new BadCredentialsException(ex.getMessage(), ex);
    }

    private Mono<AuthPort.UserDetail> resolveAndRebind(AuthPort.UserDetail userDetail) {
        return userRepo.findById(userDetail.id())
                .switchIfEmpty(Mono.defer(() -> userRepo.findByKernelId(userDetail.id())))
                .flatMap(localUser -> {
                    if (localUser.getDeletedAt() != null) {
                        return Mono.error(AuthException.accountDeleted());
                    }
                    if (!localUser.isActive()) {
                        return Mono.error(AuthException.accountLocked());
                    }
                    log.debug("✅ [UUID REBIND] Kernel id={} → local id={}", userDetail.id(), localUser.getId());
                    return Mono.just(rebindToLocalId(userDetail, localUser));
                })
                .switchIfEmpty(Mono.defer(() -> {
                    log.debug("ℹ️ [UUID REBIND] Aucun compte local pour Kernel id={}, accepté tel quel (premier login)", userDetail.id());
                    return Mono.just(userDetail);
                }));
    }

    private AuthPort.UserDetail rebindToLocalId(AuthPort.UserDetail kernelUser, 
            com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity localUser) {
        return new AuthPort.UserDetail(
                localUser.getId(),
                kernelUser.username(),
                kernelUser.email(),
                kernelUser.phone(),
                kernelUser.firstName(),
                kernelUser.lastName(),
                kernelUser.service(),
                kernelUser.roles(),
                kernelUser.permissions(),
                kernelUser.photoUrl(),
                kernelUser.companyName(),
                kernelUser.licenceNumber(),
                kernelUser.vehicleId(),
                localUser.isActive(),
                kernelUser.lastLoginAt()
        );
    }
}