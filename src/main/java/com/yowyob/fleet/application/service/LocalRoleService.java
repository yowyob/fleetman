package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.model.FleetRole;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Rôles FleetMan tenus localement (Yowyob One ID, voir docs/sso-company-model.md).
 * <p>
 * Avec le SSO, la personne crée son compte et son organisation sur la plateforme : son jeton
 * porte les permissions de son organisation, pas forcément les rôles {@code FLEET_*} que le compte
 * propriétaire attribuait autrefois. Le rôle FleetMan se déduit donc des données locales, qui font
 * déjà foi pour le périmètre :
 * <ul>
 *   <li>{@code FLEET_SUPER_ADMIN} : ligne dans {@code fleet.platform_super_admins} ;</li>
 *   <li>{@code FLEET_ADMIN} : la personne EST une entreprise ({@code fleet.companies.id}) dont
 *       l'inscription est approuvée par le super-admin ;</li>
 *   <li>{@code FLEET_MANAGER} : profil gestionnaire actif ({@code fleet.fleet_managers}) ;</li>
 *   <li>{@code FLEET_DRIVER} : fiche chauffeur non supprimée ({@code fleet.drivers}).</li>
 * </ul>
 * Les rôles du jeton, s'il en porte, sont gardés ({@link #enrich} fait l'union).
 */
@Service
@RequiredArgsConstructor
public class LocalRoleService {

    private final DatabaseClient db;

    /** Rôles locaux de la personne (id local ou id Yowyob) ; vide si FleetMan ne la connaît pas. */
    public Mono<Set<FleetRole>> localRoles(UUID userId) {
        if (userId == null) {
            return Mono.just(EnumSet.noneOf(FleetRole.class));
        }
        return db.sql("""
                        SELECT
                          EXISTS (SELECT 1 FROM fleet.platform_super_admins s WHERE s.user_id = u.id) AS super_admin,
                          (EXISTS (SELECT 1 FROM fleet.companies c WHERE c.id = u.id)
                             AND COALESCE(u.approval_status, 'APPROVED') = 'APPROVED') AS company_admin,
                          EXISTS (SELECT 1 FROM fleet.fleet_managers m
                                  WHERE m.user_id = u.id AND COALESCE(m.account_status, 'ACTIVE') = 'ACTIVE') AS manager,
                          EXISTS (SELECT 1 FROM fleet.drivers d WHERE d.user_id = u.id AND d.deleted_at IS NULL) AS driver
                        FROM fleet.users u
                        WHERE (u.id = :id OR u.kernel_id = :id) AND u.deleted_at IS NULL
                        ORDER BY (u.id = :id) DESC
                        LIMIT 1
                        """)
                .bind("id", userId)
                .map((row, meta) -> {
                    Set<FleetRole> roles = EnumSet.noneOf(FleetRole.class);
                    if (Boolean.TRUE.equals(row.get("super_admin", Boolean.class))) roles.add(FleetRole.FLEET_SUPER_ADMIN);
                    if (Boolean.TRUE.equals(row.get("company_admin", Boolean.class))) roles.add(FleetRole.FLEET_ADMIN);
                    if (Boolean.TRUE.equals(row.get("manager", Boolean.class))) roles.add(FleetRole.FLEET_MANAGER);
                    if (Boolean.TRUE.equals(row.get("driver", Boolean.class))) roles.add(FleetRole.FLEET_DRIVER);
                    return roles;
                })
                .one()
                .defaultIfEmpty(EnumSet.noneOf(FleetRole.class));
    }

    /**
     * Profil de l'appelant complété par ses rôles locaux (union avec ceux du jeton). Point
     * d'accroche prévu pour {@code JwtAuthenticationManager} (après le rapprochement des id).
     */
    public Mono<AuthPort.UserDetail> enrich(AuthPort.UserDetail user) {
        if (user == null) {
            return Mono.empty();
        }
        return localRoles(user.id()).map(local -> {
            if (local.isEmpty()) {
                return user;
            }
            Set<String> merged = new LinkedHashSet<>(user.roles() != null ? user.roles() : List.of());
            local.forEach(r -> merged.add(r.name()));
            return new AuthPort.UserDetail(user.id(), user.username(), user.email(), user.phone(), user.firstName(),
                    user.lastName(), user.service(), new ArrayList<>(merged), user.permissions(), user.photoUrl(),
                    user.companyName(), user.licenceNumber(), user.vehicleId(), user.isActive(), user.lastLoginAt());
        });
    }

    /** Rôle principal affiché (le plus élevé). */
    public static FleetRole primary(Set<FleetRole> roles) {
        for (FleetRole r : List.of(FleetRole.FLEET_SUPER_ADMIN, FleetRole.FLEET_ADMIN, FleetRole.FLEET_MANAGER,
                FleetRole.FLEET_DRIVER)) {
            if (roles.contains(r)) {
                return r;
            }
        }
        return null;
    }
}
