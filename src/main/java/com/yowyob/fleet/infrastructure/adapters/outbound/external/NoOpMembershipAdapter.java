package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.ports.out.ExternalMembershipPort;
import reactor.core.publisher.Mono;

import java.util.UUID;

/** Sans Kernel (mode fake / remote) : pas de fiche d'employé, l'invitation reste locale. */
public class NoOpMembershipAdapter implements ExternalMembershipPort {

    @Override
    public boolean isEnabled() {
        return false;
    }

    @Override
    public Mono<Membership> inviteEmployee(UUID organizationId, InviteCommand command, String bearerToken) {
        return Mono.empty();
    }
}
