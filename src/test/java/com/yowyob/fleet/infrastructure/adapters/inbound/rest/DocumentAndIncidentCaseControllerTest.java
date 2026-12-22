package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.DocumentService;
import com.yowyob.fleet.application.service.IncidentCaseService;
import com.yowyob.fleet.application.service.OrganizationService;
import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.domain.model.DocumentCatalog.TargetType;
import com.yowyob.fleet.domain.ports.out.IncidentPersistencePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.IncidentR2dbcRepository;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DocumentAndIncidentCaseControllerTest {

    private static final Answer<Object> EMPTY = inv -> {
        Class<?> type = inv.getMethod().getReturnType();
        if (type == Flux.class) return Flux.empty();
        if (type == Mono.class) return Mono.empty();
        return null;
    };

    private final UUID me = UUID.randomUUID();
    private final UUID target = UUID.randomUUID();

    // ── Documents ─────────────────────────────────────────────────────────

    private final DocumentService documents = mock(DocumentService.class, EMPTY);
    private final WebTestClient docs = ControllerClient.bind(new DocumentController(documents), TestAuth.manager(me));

    @ParameterizedTest
    @CsvSource({"vehicles,VEHICLE", "drivers,DRIVER", "managers,MANAGER"})
    void targetKind_mapsToCatalogTargetType(String kind, TargetType type) {
        String base = "/api/v1/" + kind + "/" + target + "/documents";
        docs.post().uri(base).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"docType\":\"INSURANCE\",\"expiryDate\":\"2027-01-01\"}").exchange().expectStatus().isCreated();
        docs.get().uri(base).exchange().expectStatus().isOk();
        docs.get().uri(base + "/history").exchange().expectStatus().isOk();
        docs.get().uri(base + "/checklist").exchange().expectStatus().isOk();
        ArgumentCaptor<DocumentService.SubmitCommand> c = ArgumentCaptor.forClass(DocumentService.SubmitCommand.class);
        verify(documents).submit(eq(me), eq(type), eq(target), c.capture());
        assertEquals("INSURANCE", c.getValue().docType());
        assertEquals(LocalDate.of(2027, 1, 1), c.getValue().expiryDate());
        verify(documents).checklist(me, type, target);
    }

    @Test
    void unknownKind_isNotRouted() {
        docs.get().uri("/api/v1/fleets/{t}/documents", target).exchange().expectStatus().isNotFound();
    }

    @Test
    void documentReviewWorkflow() {
        UUID id = UUID.randomUUID();
        String base = "/api/v1/documents/" + id;
        docs.post().uri("/api/v1/drivers/{t}/documents/requests", target).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"docType\":\"LICENSE\",\"message\":\"please\"}").exchange().expectStatus().isCreated();
        docs.post().uri("/api/v1/drivers/{t}/documents/requests", target).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"docType\":\"\"}").exchange().expectStatus().isBadRequest();
        docs.get().uri(base).exchange().expectStatus().isOk();
        docs.put().uri(base).contentType(MediaType.APPLICATION_JSON).bodyValue("{\"docNumber\":\"N1\"}").exchange().expectStatus().isOk();
        docs.post().uri(base + "/approve").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"expiryDate\":\"2027-06-30\",\"licenseCategories\":\"B\"}").exchange().expectStatus().isOk();
        docs.post().uri(base + "/approve").exchange().expectStatus().isOk();
        docs.post().uri(base + "/reject").contentType(MediaType.APPLICATION_JSON).bodyValue("{\"reason\":\"blurry\"}").exchange().expectStatus().isOk();
        docs.post().uri(base + "/reject").contentType(MediaType.APPLICATION_JSON).bodyValue("{\"reason\":\" \"}").exchange().expectStatus().isBadRequest();
        docs.delete().uri(base + "?reason=replaced").exchange().expectStatus().isNoContent();
        verify(documents).requestDocument(me, TargetType.DRIVER, target, "LICENSE", "please");
        verify(documents).approve(me, id, new DocumentService.ApproveCommand(LocalDate.of(2027, 6, 30), "B", null));
        verify(documents).approve(me, id, null);
        verify(documents).reject(me, id, "blurry");
        verify(documents).archive(me, id, "replaced");
    }

    @Test
    void documentOverviewsAndPolicy() {
        for (String path : new String[]{"pending", "expiring?withinDays=15", "expired", "missing", "compliance-report", "catalog"}) {
            docs.get().uri("/api/v1/documents/" + path).exchange().expectStatus().isOk();
        }
        verify(documents).expiring(me, 15);
        docs.put().uri("/api/v1/documents/policies/VEHICLE/INSURANCE").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"mandatory\":true}").exchange().expectStatus().isNoContent();
        docs.put().uri("/api/v1/documents/policies/VEHICLE/INSURANCE").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}").exchange().expectStatus().isBadRequest();
        verify(documents).setPolicy(me, TargetType.VEHICLE, "INSURANCE", true);
    }

    // ── Incident cases ────────────────────────────────────────────────────

    private final IncidentCaseService cases = mock(IncidentCaseService.class, EMPTY);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final OrganizationService organizations = mock(OrganizationService.class, EMPTY);
    private final UUID incident = UUID.randomUUID();

    private WebTestClient caseClient(Authentication auth) {
        return ControllerClient.bind(new IncidentCaseController(cases, access, organizations,
                mock(IncidentR2dbcRepository.class, EMPTY), mock(IncidentPersistencePort.class, EMPTY)), auth);
    }

    @Test
    void comment_requestInfoFlagOnlyHonouredForStaff() {
        when(access.assertIncidentAccess(any(), eq(incident))).thenReturn(Mono.empty());
        String body = "{\"message\":\"Need photos\",\"requestInfo\":true}";
        caseClient(TestAuth.driver(me)).post().uri("/api/v1/operations/incidents/{id}/comments", incident)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isOk();
        verify(cases).comment(me, incident, true, "Need photos", false);
        caseClient(TestAuth.manager(me)).post().uri("/api/v1/operations/incidents/{id}/comments", incident)
                .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isOk();
        verify(cases).comment(me, incident, false, "Need photos", true);
        caseClient(TestAuth.manager(me)).post().uri("/api/v1/operations/incidents/{id}/comments", incident)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"message\":\"\"}").exchange().expectStatus().isBadRequest();
    }

    @Test
    void caseActions_requireIncidentScope() {
        when(access.assertIncidentAccess(me, incident)).thenReturn(Mono.error(new AccessDeniedException("no")));
        com.yowyob.fleet.infrastructure.support.Tracked<IncidentCaseService.CaseView> viewed =
                com.yowyob.fleet.infrastructure.support.Tracked.of(null);
        when(cases.view(incident)).thenReturn(viewed.mono());
        WebTestClient c = caseClient(TestAuth.manager(me));
        c.get().uri("/api/v1/operations/incidents/{id}/case", incident).exchange().expectStatus().isForbidden();
        c.patch().uri("/api/v1/operations/incidents/{id}/immobilization", incident).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"immobilized\":true,\"reason\":\"axle\"}").exchange().expectStatus().isForbidden();
        org.junit.jupiter.api.Assertions.assertFalse(viewed.wasSubscribed());
    }

    @Test
    void caseActions_delegateWhenInScope() {
        when(access.assertIncidentAccess(me, incident)).thenReturn(Mono.empty());
        WebTestClient c = caseClient(TestAuth.manager(me));
        String base = "/api/v1/operations/incidents/" + incident;
        c.get().uri("/api/v1/operations/incidents/mine").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/operations/incidents/organization").exchange().expectStatus().isOk();
        c.get().uri(base + "/case").exchange().expectStatus().isOk();
        c.patch().uri(base + "/case").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isOk();
        c.post().uri(base + "/transition").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"status\":\"ACKNOWLEDGED\",\"note\":\"seen\"}").exchange().expectStatus().isOk();
        c.post().uri(base + "/transition").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isBadRequest();
        c.post().uri(base + "/attachments").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isOk();
        c.post().uri(base + "/costs").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isOk();
        c.patch().uri(base + "/immobilization").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"immobilized\":false,\"reason\":\"repaired\"}").exchange().expectStatus().isOk();
        c.patch().uri(base + "/immobilization").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"immobilized\":true}").exchange().expectStatus().isBadRequest();
        c.post().uri(base + "/repair-order").exchange().expectStatus().isOk();
        c.post().uri(base + "/repair-order").contentType(MediaType.APPLICATION_JSON).bodyValue("{\"subject\":\"Axle\"}").exchange().expectStatus().isOk();
        verify(cases).setImmobilization(me, incident, false, "repaired");
        verify(cases).createRepairOrder(me, incident, null);
        verify(cases).createRepairOrder(me, incident, "Axle");
        ArgumentCaptor<IncidentCaseService.TransitionCommand> t = ArgumentCaptor.forClass(IncidentCaseService.TransitionCommand.class);
        verify(cases).transition(eq(me), eq(incident), t.capture());
        assertEquals("seen", t.getValue().note());
        verify(cases).addAttachment(eq(me), eq(incident), any(), anyBoolean());
    }
}
