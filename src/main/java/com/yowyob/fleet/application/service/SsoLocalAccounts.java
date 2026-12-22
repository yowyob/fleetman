package com.yowyob.fleet.application.service;

import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.UserLocalR2dbcRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;

/**
 * Compte local d'une personne Yowyob One ID. Avec le SSO, FleetMan ne crée plus de compte Kernel :
 * il garde seulement une ligne {@code fleet.users} (id = identité Yowyob, {@code kernel_id} idem)
 * pour ses données (entreprise, profil gestionnaire, fiche chauffeur). Une ligne existante est
 * reprise par son id, son {@code kernel_id} ou son e-mail (si elle n'est liée à aucun autre compte
 * Yowyob), ce qui garde les comptes de démo.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SsoLocalAccounts {

    public record Person(UUID kernelUserId, String email, String username, String firstName, String lastName,
                         String phone, UUID tenantId) {}

    private final UserLocalR2dbcRepository users;

    /** Compte local existant de la personne (par id ou kernel_id), sans création. */
    public Mono<UserLocalEntity> find(UUID kernelUserId) {
        if (kernelUserId == null) {
            return Mono.empty();
        }
        return users.findById(kernelUserId)
                .switchIfEmpty(Mono.defer(() -> users.findByKernelId(kernelUserId)))
                .filter(u -> u.getDeletedAt() == null);
    }

    /** Retrouve ou crée le compte local ; {@code approvalStatus} ne s'applique qu'à une création. */
    public Mono<UserLocalEntity> ensure(Person p, String approvalStatus) {
        return find(p.kernelUserId())
                .switchIfEmpty(Mono.defer(() -> byEmail(p)))
                .flatMap(existing -> complete(existing, p))
                .switchIfEmpty(Mono.defer(() -> create(p, approvalStatus)));
    }

    private Mono<UserLocalEntity> byEmail(Person p) {
        if (p.email() == null || p.email().isBlank()) {
            return Mono.empty();
        }
        return users.findByEmail(p.email().trim())
                .filter(u -> u.getDeletedAt() == null)
                .filter(u -> u.getKernelId() == null || u.getKernelId().equals(p.kernelUserId()));
    }

    private Mono<UserLocalEntity> complete(UserLocalEntity u, Person p) {
        boolean changed = false;
        if (u.getKernelId() == null && p.kernelUserId() != null) {
            u.setKernelId(p.kernelUserId());
            changed = true;
        }
        if (blank(u.getEmail()) && !blank(p.email())) { u.setEmail(p.email().trim()); changed = true; }
        if (blank(u.getFirstName()) && !blank(p.firstName())) { u.setFirstName(p.firstName().trim()); changed = true; }
        if (blank(u.getLastName()) && !blank(p.lastName())) { u.setLastName(p.lastName().trim()); changed = true; }
        if (blank(u.getPhone()) && !blank(p.phone())) { u.setPhone(p.phone().trim()); changed = true; }
        if (!changed) {
            return Mono.just(u);
        }
        u.setNewRecord(false);
        return users.save(u);
    }

    private Mono<UserLocalEntity> create(Person p, String approvalStatus) {
        if (p.kernelUserId() == null) {
            return Mono.error(new IllegalStateException("Identité Yowyob One ID absente du jeton."));
        }
        String username = !blank(p.username()) ? p.username().trim()
                : !blank(p.email()) ? p.email().trim()
                : "oneid-" + p.kernelUserId().toString().substring(0, 8);
        UserLocalEntity created = UserLocalEntity.builder()
                .id(p.kernelUserId())
                .kernelId(p.kernelUserId())
                .username(username)
                .email(blank(p.email()) ? null : p.email().trim())
                .firstName(blank(p.firstName()) ? null : p.firstName().trim())
                .lastName(blank(p.lastName()) ? null : p.lastName().trim())
                .phone(blank(p.phone()) ? null : p.phone().trim())
                .isActive(true)
                .approvalStatus(approvalStatus != null ? approvalStatus : "APPROVED")
                .tenantId(p.tenantId())
                .lastLoginAt(Instant.now())
                .build();
        created.setNewRecord(true);
        log.info("👤 Compte local créé pour l'identité Yowyob {}", p.kernelUserId());
        return users.save(created);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
