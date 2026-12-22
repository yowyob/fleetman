package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.ports.out.ExternalMembershipPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelOrganizationApiClient;
import com.yowyob.fleet.infrastructure.config.KernelCallSupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import java.util.UUID;

/** Fiche d'employé Kernel : {@code POST /api/employees/invite?organizationId=} (voir {@link ExternalMembershipPort}). */
@Slf4j
public class KernelMembershipAdapter implements ExternalMembershipPort {

    private final KernelOrganizationApiClient client;
    private final KernelCallSupport kernelCallSupport;
    private final String tenantId;

    public KernelMembershipAdapter(KernelOrganizationApiClient client, KernelCallSupport kernelCallSupport, String tenantId) {
        this.client = client;
        this.kernelCallSupport = kernelCallSupport;
        this.tenantId = tenantId;
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public Mono<Membership> inviteEmployee(UUID organizationId, InviteCommand command, String bearerToken) {
        var body = new KernelOrganizationApiClient.InviteEmployeeRequest(command.email(), command.firstName(),
                command.lastName(), command.phone(), command.agencyId(), command.jobTitle());
        String bearer = bearerToken.startsWith("Bearer ") ? bearerToken : "Bearer " + bearerToken;
        return kernelCallSupport.runOrFail("kernel-organization",
                client.inviteEmployee(bearer, tenantId, organizationId.toString(), organizationId, body)
                        .flatMap(resp -> {
                            if (!resp.success() || resp.data() == null) {
                                return Mono.<Membership>error(new IllegalStateException(
                                        "Rattachement refusé par le Kernel : " + resp.message()));
                            }
                            var m = resp.data();
                            return Mono.just(new Membership(m.id(), m.organizationId() != null ? m.organizationId() : organizationId,
                                    m.userId(), m.agencyId(), m.status()));
                        })
                        .doOnSuccess(m -> log.info("✅ [KERNEL HRM] Fiche d'employé {} (personne {}) dans l'organisation {}",
                                m.id(), m.userId(), organizationId))
                        .doOnError(WebClientResponseException.class, ex -> log.warn("❌ [KERNEL HRM] HTTP {} : {}",
                                ex.getStatusCode(), ex.getResponseBodyAsString())));
    }
}
