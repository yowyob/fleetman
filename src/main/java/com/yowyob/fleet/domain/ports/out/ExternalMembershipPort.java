package com.yowyob.fleet.domain.ports.out;

import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Rattachement d'une personne Yowyob One ID existante à l'organisation d'une entreprise (et à
 * l'agence d'une flotte). Route Kernel retenue : {@code POST /api/employees/invite?organizationId=}
 * (fiche d'employé de l'organisation, avec son agence) : le cahier SSO précise qu'une personne
 * « rattachée à une agence (fiche d'employé, rôle d'agence) » ne se voit proposer que ses agences.
 */
public interface ExternalMembershipPort {

    boolean isEnabled();

    Mono<Membership> inviteEmployee(UUID organizationId, InviteCommand command, String bearerToken);

    record InviteCommand(String email, String firstName, String lastName, String phone, UUID agencyId, String jobTitle) {}

    record Membership(UUID id, UUID organizationId, UUID userId, UUID agencyId, String status) {}
}
