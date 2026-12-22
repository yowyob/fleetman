package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.CompanyOverviewService;
import com.yowyob.fleet.application.service.CompanySiteService;
import com.yowyob.fleet.application.service.OrganizationService;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.OrganizationDtos;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OrganizationControllerTest {

    private final OrganizationService org = mock(OrganizationService.class);
    private final CompanySiteService sites = mock(CompanySiteService.class);
    private final CompanyOverviewService overview = mock(CompanyOverviewService.class);
    private final UUID me = UUID.randomUUID();
    private final UUID company = UUID.randomUUID();
    private final UUID managerLocalId = UUID.randomUUID();

    private WebTestClient client(Authentication auth) {
        return ControllerClient.bind(new OrganizationController(org, sites, overview), auth);
    }

    @Test
    void adminListings_areCompanyWide() {
        Authentication admin = TestAuth.admin(me);
        when(org.resolveOrganizationAdminId(any(), any())).thenReturn(Mono.just(company));
        when(org.scopedManagerId(any(), any())).thenReturn(Mono.empty());
        when(org.vehicles(company, null)).thenReturn(Flux.empty());
        when(org.fleets(company, null)).thenReturn(Flux.empty());
        when(org.drivers(company, null)).thenReturn(Flux.empty());
        when(org.trips(company, null)).thenReturn(Flux.empty());
        when(org.fuelRecharges(company, null)).thenReturn(Flux.empty());
        when(org.maintenances(company, null)).thenReturn(Flux.empty());
        when(org.incidents(company, null)).thenReturn(Flux.empty());
        when(org.zones(company, null)).thenReturn(Flux.empty());
        when(org.history(company, null)).thenReturn(Flux.empty());
        when(org.managers(company)).thenReturn(Flux.empty());
        when(org.recentVehicles(company, 5)).thenReturn(Flux.empty());
        when(org.summary(company, null)).thenReturn(Mono.empty());
        when(org.kpis(company, null)).thenReturn(Mono.empty());
        when(org.people(company, null)).thenReturn(Mono.empty());
        when(org.profile(company)).thenReturn(Mono.empty());
        when(org.structure(company, null)).thenReturn(Mono.empty());
        WebTestClient c = client(admin);

        for (String path : new String[]{"vehicles", "fleets", "drivers", "trips", "fuel-recharges", "maintenances",
                "incidents", "zones", "history", "managers", "vehicles/recent?limit=5", "summary", "kpis", "people",
                "profile", "structure"}) {
            c.get().uri("/api/v1/organization/" + path).exchange().expectStatus().isOk();
        }
        verify(org).vehicles(company, null);
        verify(org).recentVehicles(company, 5);
        verify(org).structure(company, null);
    }

    @Test
    void managerListings_areScopedToTheManager() {
        Authentication manager = TestAuth.manager(me);
        OrganizationDtos.OrganizationVehicle v = mock(OrganizationDtos.OrganizationVehicle.class);
        when(org.resolveOrganizationAdminId(any(), any())).thenReturn(Mono.just(company));
        when(org.scopedManagerId(any(), any())).thenReturn(Mono.just(managerLocalId));
        when(org.vehicles(company, managerLocalId)).thenReturn(Flux.empty());
        when(org.vehicles(eq(company), isNull())).thenReturn(Flux.empty());
        when(org.summary(company, managerLocalId)).thenReturn(Mono.empty());
        when(org.summary(company, null)).thenReturn(Mono.empty());
        when(org.structure(company, managerLocalId)).thenReturn(Mono.empty());
        when(overview.overview(me, company, managerLocalId)).thenReturn(Mono.empty());
        WebTestClient c = client(manager);

        c.get().uri("/api/v1/organization/structure").exchange().expectStatus().isOk();
        verify(org).structure(company, managerLocalId);
        c.get().uri("/api/v1/organization/overview").exchange().expectStatus().isOk();
        verify(overview).overview(me, company, managerLocalId);
        c.get().uri("/api/v1/organization/vehicles").exchange().expectStatus().isOk();
        verify(org).vehicles(company, managerLocalId);
    }

    @Test
    void managerWithNoVehicles_mustNotSeeCompanyWideVehicles() {
        when(org.resolveOrganizationAdminId(any(), any())).thenReturn(Mono.just(company));
        when(org.scopedManagerId(any(), any())).thenReturn(Mono.just(managerLocalId));
        OrganizationDtos.OrganizationVehicle foreign = mock(OrganizationDtos.OrganizationVehicle.class);
        com.yowyob.fleet.infrastructure.support.Tracked<OrganizationDtos.OrganizationVehicle> companyWide =
                com.yowyob.fleet.infrastructure.support.Tracked.of(foreign);
        when(org.vehicles(company, managerLocalId)).thenReturn(Flux.empty());
        when(org.vehicles(eq(company), isNull())).thenReturn(companyWide.flux());
        client(TestAuth.manager(me)).get().uri("/api/v1/organization/vehicles").exchange().expectStatus().isOk();
        assertFalse(companyWide.wasSubscribed(),
                "company-wide vehicles were served to a manager whose own list is empty");
    }

    @Test
    void foreignAdminIdRequest_isForbidden() {
        UUID other = UUID.randomUUID();
        when(org.resolveOrganizationAdminId(any(), eq(other))).thenReturn(Mono.error(new AccessDeniedException("other company")));
        client(TestAuth.admin(me)).get().uri("/api/v1/organization/vehicles?adminId={a}", other)
                .exchange().expectStatus().isForbidden();
        verify(org, never()).vehicles(any(), any());
    }

    @Test
    void profileUpdateSitesAndFleetAttachment() {
        UUID site = UUID.randomUUID();
        UUID fleet = UUID.randomUUID();
        when(org.resolveOrganizationAdminId(any(), isNull())).thenReturn(Mono.just(company));
        when(org.updateLegalProfile(eq(company), any())).thenReturn(Mono.empty());
        when(sites.list(company)).thenReturn(Flux.empty());
        when(sites.create(eq(company), any())).thenReturn(Mono.empty());
        when(sites.update(eq(company), eq(site), any())).thenReturn(Mono.empty());
        when(sites.setActive(company, site, false)).thenReturn(Mono.empty());
        when(sites.delete(company, site)).thenReturn(Mono.empty());
        when(sites.attachFleet(company, fleet, site)).thenReturn(Mono.empty());
        WebTestClient c = client(TestAuth.admin(me));
        String siteJson = "{\"name\":\"Depot\",\"siteType\":\"DEPOT\",\"city\":\"Douala\"}";

        c.put().uri("/api/v1/organization/profile").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/organization/sites").exchange().expectStatus().isOk();
        c.post().uri("/api/v1/organization/sites").contentType(MediaType.APPLICATION_JSON).bodyValue(siteJson).exchange().expectStatus().isOk();
        verify(sites).create(company, new OrganizationDtos.SiteRequest("Depot", "DEPOT", null, "Douala", null));
        c.put().uri("/api/v1/organization/sites/{s}", site).contentType(MediaType.APPLICATION_JSON).bodyValue(siteJson).exchange().expectStatus().isOk();
        c.patch().uri("/api/v1/organization/sites/{s}/active", site).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"active\":false}").exchange().expectStatus().isOk();
        verify(sites).setActive(company, site, false);
        c.delete().uri("/api/v1/organization/sites/{s}", site).exchange().expectStatus().isOk();
        c.put().uri("/api/v1/organization/fleets/{f}/site", fleet).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"siteId\":\"" + site + "\"}").exchange().expectStatus().isOk();
        verify(sites).attachFleet(company, fleet, site);
    }

    @Test
    void uploadLogo_readsFileBytesAndType() {
        when(org.resolveOrganizationAdminId(any(), isNull())).thenReturn(Mono.just(company));
        when(org.updateLogo(eq(company), any(), eq("logo.png"), eq("image/png"))).thenReturn(Mono.empty());
        MultipartBodyBuilder b = new MultipartBodyBuilder();
        b.part("file", new ByteArrayResource(new byte[]{9, 8, 7}) {
            @Override
            public String getFilename() {
                return "logo.png";
            }
        }).contentType(MediaType.IMAGE_PNG);
        client(TestAuth.admin(me)).post().uri("/api/v1/organization/logo").contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(b.build())).exchange().expectStatus().isOk();
        verify(org).updateLogo(company, new byte[]{9, 8, 7}, "logo.png", "image/png");
    }
}
