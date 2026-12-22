package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.ports.out.ExternalOrganizationPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelAuthApiClient;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelOrganizationApiClient;
import com.yowyob.fleet.infrastructure.config.KernelCallSupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import java.util.UUID;

@Slf4j
public class KernelOrganizationAdapter implements ExternalOrganizationPort {

    private final KernelOrganizationApiClient organizationClient;
    private final KernelCallSupport kernelCallSupport;
    private final String tenantId;

    public KernelOrganizationAdapter(
            KernelOrganizationApiClient organizationClient,
            KernelCallSupport kernelCallSupport,
            String tenantId) {
        this.organizationClient = organizationClient;
        this.kernelCallSupport = kernelCallSupport;
        this.tenantId = tenantId;
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public Mono<OrganizationInfo> getOrganization(UUID organizationId, String bearerToken) {
        return kernelCallSupport.run("kernel-organization",
                organizationClient.getOrganization(
                        bearerHeader(bearerToken),
                        tenantId,
                        organizationId.toString(),
                        organizationId)
                .flatMap(this::mapResponse)
                .doOnSubscribe(s -> log.info("🏢 [KERNEL ORG] GET organization {}", organizationId))
                .onErrorMap(this::wrapError));
    }

    @Override
    public Mono<AgencyInfo> createAgency(UUID organizationId, CreateAgencyCommand command, String bearerToken) {
        var request = new KernelOrganizationApiClient.CreateAgencyRequest(
                command.code(), command.name(), command.name(), command.name(), command.description(),
                command.city(), command.phone(), Boolean.TRUE, Boolean.FALSE);
        return kernelCallSupport.runOrFail("kernel-organization",
                organizationClient.createAgency(
                        bearerHeader(bearerToken),
                        tenantId,
                        organizationId.toString(),
                        organizationId,
                        request)
                .flatMap(resp -> {
                    if (!resp.success() || resp.data() == null || resp.data().id() == null) {
                        return Mono.<AgencyInfo>error(new IllegalStateException(
                                "Création d'agence refusée par le Kernel : " + resp.message()));
                    }
                    var a = resp.data();
                    return Mono.just(new AgencyInfo(a.id(),
                            a.organizationId() != null ? a.organizationId() : organizationId,
                            a.code(), a.name(), a.governanceStatus()));
                })
                .doOnSuccess(a -> log.info("✅ [KERNEL ORG] Agence créée : {} ({}) dans l'organisation {}",
                        a.name(), a.id(), organizationId))
                .onErrorMap(this::wrapError));
    }

    @Override
    public Mono<Void> closeAgency(UUID organizationId, UUID agencyId, String reason, String bearerToken) {
        return kernelCallSupport.runOrFail("kernel-organization",
                organizationClient.closeAgency(
                        bearerHeader(bearerToken),
                        tenantId,
                        organizationId.toString(),
                        organizationId,
                        agencyId,
                        new KernelOrganizationApiClient.GovernanceActionRequest(reason))
                .flatMap(resp -> resp.success()
                        ? Mono.<Void>empty()
                        : Mono.<Void>error(new IllegalStateException("Fermeture d'agence refusée : " + resp.message())))
                .onErrorMap(this::wrapError));
    }

    private Mono<OrganizationInfo> mapResponse(
            KernelAuthApiClient.ApiResponse<KernelOrganizationApiClient.OrganizationResponse> resp) {
        if (!resp.success() || resp.data() == null) {
            return Mono.error(new IllegalStateException(
                    "Réponse Kernel organization invalide : " + resp.message()));
        }
        var data = resp.data();
        return Mono.just(new OrganizationInfo(
                data.id(),
                data.tenantId(),
                data.displayName() != null ? data.displayName() : data.legalName(),
                data.governanceStatus(),
                data.isActive()
        ));
    }

    private String bearerHeader(String token) {
        return token.startsWith("Bearer ") ? token : "Bearer " + token;
    }

    private Throwable wrapError(Throwable ex) {
        if (ex instanceof WebClientResponseException wex) {
            log.error("❌ [KERNEL ORG] HTTP {} : {}", wex.getStatusCode(), wex.getResponseBodyAsString());
        }
        return ex;
    }
}
