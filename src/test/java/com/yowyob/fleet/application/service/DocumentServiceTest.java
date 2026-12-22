package com.yowyob.fleet.application.service;

import com.yowyob.fleet.domain.exception.DomainException;
import com.yowyob.fleet.domain.model.DocumentCatalog.TargetType;
import com.yowyob.fleet.domain.ports.out.DocumentHubPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.DocumentEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.DocumentR2dbcRepository;
import com.yowyob.fleet.testsupport.FakeDb;
import com.yowyob.fleet.testsupport.Reactive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentServiceTest {

    DocumentR2dbcRepository documents = Reactive.mock(DocumentR2dbcRepository.class);
    DocumentAccessService access = Reactive.mock(DocumentAccessService.class);
    DocumentComplianceService compliance = Reactive.mock(DocumentComplianceService.class);
    AccessScopeService accessScope = Reactive.mock(AccessScopeService.class);
    CompanyScopeService companyScope = Reactive.mock(CompanyScopeService.class);
    DocumentHubPort hub = Reactive.mock(DocumentHubPort.class);
    FakeDb db = new FakeDb();
    AppNotifier notifier = new AppNotifier(db.client);
    DocumentService service;

    final UUID actor = UUID.randomUUID();
    final UUID manager = UUID.randomUUID();
    final UUID vehicle = UUID.randomUUID();
    final UUID driver = UUID.randomUUID();
    final UUID company = UUID.randomUUID();
    final LocalDate today = LocalDate.now();

    @BeforeEach
    void setUp() {
        service = new DocumentService(documents, access, compliance, accessScope, companyScope, hub, db.client, notifier);
        when(accessScope.resolveLocalUserId(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(documents.save(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        when(documents.fileUsedByAnotherTarget(any(), any(), any())).thenReturn(Mono.just(false));
        when(documents.maxVersion(any(), any(), any())).thenReturn(Mono.just(2));
    }

    private DocumentService.SubmitCommand cmd(String type, String file, LocalDate issue, LocalDate expiry, String categories) {
        return new DocumentService.SubmitCommand(type, "N-1", categories, "Issuer", issue, expiry, file, "f.pdf",
                "application/pdf", 100L, UUID.randomUUID(), null);
    }

    private DocumentService.SubmitCommand insurance() {
        return cmd("INSURANCE", "/api/v1/files/a.pdf", today.minusMonths(1), today.plusMonths(11), null);
    }

    private DocumentEntity doc(TargetType type, UUID target, String docType, String status) {
        DocumentEntity d = new DocumentEntity();
        d.setId(UUID.randomUUID());
        d.setTargetType(type.name());
        d.setTargetId(target);
        d.setDocType(docType);
        d.setReviewStatus(status);
        d.setSubmittedBy(actor);
        d.setCreatedAt(LocalDateTime.now());
        d.setExpiryDate(today.plusMonths(6));
        return d;
    }

    private static void assertCode(Throwable e, String code) {
        assertInstanceOf(DomainException.class, e, e.toString());
        assertEquals(code, ((DomainException) e).getBusinessCode());
    }

    // ── Submission ─────────────────────────────────────────────────────

    @Test
    @DisplayName("Submission requires a document type and an uploaded file")
    void submit_requiresTypeAndFile() {
        StepVerifier.create(service.submit(actor, TargetType.VEHICLE, vehicle, cmd(" ", "/api/v1/files/a", null, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, "DOC_003")).verify();
        StepVerifier.create(service.submit(actor, TargetType.VEHICLE, vehicle, cmd("INSURANCE", "http://x", null, today.plusDays(9), null)))
                .expectErrorSatisfies(e -> assertCode(e, "DOC_013")).verify();
    }

    @Test
    @DisplayName("Submission checks the catalog, expiry, dates and licence categories")
    void submit_detailRules() {
        String f = "/api/v1/files/a";
        StepVerifier.create(service.submit(actor, TargetType.VEHICLE, vehicle, cmd("PASSPORT", f, null, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, "DOC_008")).verify();
        StepVerifier.create(service.submit(actor, TargetType.VEHICLE, vehicle, cmd("INSURANCE", f, null, null, null)))
                .expectErrorSatisfies(e -> assertCode(e, "DOC_004")).verify();
        StepVerifier.create(service.submit(actor, TargetType.VEHICLE, vehicle, cmd("INSURANCE", f, null, today.minusDays(1), null)))
                .expectErrorSatisfies(e -> assertCode(e, "DOC_007")).verify();
        StepVerifier.create(service.submit(actor, TargetType.VEHICLE, vehicle, cmd("REGISTRATION", f, today.plusDays(1), null, null)))
                .expectError(DomainException.class).verify();
        StepVerifier.create(service.submit(actor, TargetType.VEHICLE, vehicle, cmd("INSURANCE", f, today.plusDays(1), today.plusDays(1), null)))
                .expectError(DomainException.class).verify();
        StepVerifier.create(service.submit(actor, TargetType.DRIVER, driver, cmd("DRIVING_LICENSE", f, null, today.plusYears(5), " ")))
                .expectErrorSatisfies(e -> assertCode(e, "DOC_018")).verify();
    }

    @Test
    @DisplayName("A file already attached to another target is refused")
    void submit_fileOfAnotherTarget() {
        when(documents.fileUsedByAnotherTarget(any(), any(), any())).thenReturn(Mono.just(true));
        StepVerifier.create(service.submit(actor, TargetType.VEHICLE, vehicle, insurance()))
                .expectErrorSatisfies(e -> assertCode(e, "DOC_014")).verify();
    }

    @Test
    @DisplayName("A second pending deposit of the same piece is refused")
    void submit_pendingConflict() {
        when(documents.findActive("VEHICLE", vehicle)).thenReturn(Flux.just(doc(TargetType.VEHICLE, vehicle, "INSURANCE", "PENDING")));
        StepVerifier.create(service.submit(actor, TargetType.VEHICLE, vehicle, insurance()))
                .expectErrorSatisfies(e -> assertCode(e, "DOC_015")).verify();
    }

    @Test
    @DisplayName("A valid deposit is saved as the next pending version, linked in the hub and the reviewer is notified")
    void submit_success() {
        UUID link = UUID.randomUUID();
        when(hub.attach(any(), any(), any(), any(), any())).thenReturn(Mono.just(link));
        db.on("SELECT f.manager_id AS u, v.license_plate", row("u", manager, "who", "LT 1"));

        StepVerifier.create(service.submit(actor, TargetType.VEHICLE, vehicle, insurance()))
                .assertNext(d -> {
                    assertEquals(3, d.getVersion());
                    assertEquals("PENDING", d.getReviewStatus());
                    assertEquals(link, d.getKernelLinkId());
                    assertEquals("N-1", d.getDocNumber());
                })
                .verifyComplete();
        assertTrue(db.ran("review_status = 'REJECTED'"), "older rejected deposits are closed");
        assertTrue(db.ran("UPDATE fleet.document_requests SET fulfilled_at = :now, document_id"));
        assertEquals(manager, db.last("INSERT INTO fleet.notifications").bindings().get("user"));
        assertTrue(db.last("INSERT INTO fleet.notifications").bindings().get("message").toString().contains("(LT 1)"));
    }

    // ── Update ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("Only a pending, non archived deposit can be corrected")
    void update_notPending() {
        DocumentEntity d = doc(TargetType.VEHICLE, vehicle, "INSURANCE", "APPROVED");
        when(documents.findById(d.getId())).thenReturn(Mono.just(d));
        StepVerifier.create(service.update(actor, d.getId(), insurance())).expectErrorSatisfies(e -> assertCode(e, "DOC_016")).verify();
        StepVerifier.create(service.update(actor, UUID.randomUUID(), insurance())).expectError(DomainException.class).verify();
    }

    @Test
    @DisplayName("Correcting a pending deposit merges the new details and notifies the reviewer of a correction")
    void update_success() {
        DocumentEntity d = doc(TargetType.DRIVER, driver, "MEDICAL_CERT", "PENDING");
        d.setFileUrl("/api/v1/files/old");
        d.setDocNumber("OLD");
        when(documents.findById(d.getId())).thenReturn(Mono.just(d));
        db.on("FROM fleet.drivers d JOIN fleet.fleets f", row("u", manager, "who", " "));
        DocumentService.SubmitCommand partial = new DocumentService.SubmitCommand(null, null, null, null, null,
                today.plusYears(1), "", null, null, null, null, "note");
        StepVerifier.create(service.update(actor, d.getId(), partial)).expectNextCount(1).verifyComplete();
        assertEquals("OLD", d.getDocNumber());
        assertEquals("/api/v1/files/old", d.getFileUrl());
        assertEquals("note", d.getNotes());
        assertEquals("Dépôt corrigé", db.last("INSERT INTO fleet.notifications").bindings().get("title"));
    }

    // ── Review ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("Approving supersedes the piece in force, records the reviewer and notifies the submitter")
    void approve() {
        DocumentEntity d = doc(TargetType.VEHICLE, vehicle, "INSURANCE", "PENDING");
        DocumentEntity old = doc(TargetType.VEHICLE, vehicle, "INSURANCE", "APPROVED");
        old.setCurrent(true);
        when(documents.findById(d.getId())).thenReturn(Mono.just(d));
        when(documents.findCurrent("VEHICLE", vehicle, "INSURANCE")).thenReturn(Flux.just(old));
        LocalDate corrected = today.plusYears(1);
        StepVerifier.create(service.approve(manager, d.getId(), new DocumentService.ApproveCommand(corrected, null, "ok")))
                .assertNext(saved -> {
                    assertEquals("APPROVED", saved.getReviewStatus());
                    assertTrue(saved.isCurrent());
                    assertEquals(manager, saved.getReviewedBy());
                    assertEquals(corrected, saved.getExpiryDate());
                })
                .verifyComplete();
        assertFalse(old.isCurrent());
        assertEquals(d.getId(), old.getSupersededBy());
        verify(hub).review(any(), eq("APPROVED"), eq(corrected), eq("ok"));
        assertTrue(db.ran("INSERT INTO fleet.notifications"));
    }

    @Test
    @DisplayName("Approving a processed piece is refused")
    void approve_notPending() {
        DocumentEntity d = doc(TargetType.VEHICLE, vehicle, "INSURANCE", "REJECTED");
        when(documents.findById(d.getId())).thenReturn(Mono.just(d));
        StepVerifier.create(service.approve(manager, d.getId(), null)).expectErrorSatisfies(e -> assertCode(e, "DOC_016")).verify();
    }

    @Test
    @DisplayName("Rejecting requires a reason and stores it trimmed")
    void reject() {
        StepVerifier.create(service.reject(manager, UUID.randomUUID(), " ")).expectError(DomainException.class).verify();
        DocumentEntity d = doc(TargetType.DRIVER, driver, "MEDICAL_CERT", "PENDING");
        when(documents.findById(d.getId())).thenReturn(Mono.just(d));
        StepVerifier.create(service.reject(manager, d.getId(), " blurry "))
                .assertNext(saved -> {
                    assertEquals("REJECTED", saved.getReviewStatus());
                    assertEquals("blurry", saved.getRejectionReason());
                })
                .verifyComplete();
        assertEquals(2, db.count("INSERT INTO fleet.notifications"), "submitter and driver are notified");
        DocumentEntity done = doc(TargetType.DRIVER, driver, "MEDICAL_CERT", "APPROVED");
        when(documents.findById(done.getId())).thenReturn(Mono.just(done));
        StepVerifier.create(service.reject(manager, done.getId(), "x")).expectErrorSatisfies(e -> assertCode(e, "DOC_016")).verify();
    }

    @Test
    @DisplayName("The submitter withdraws his pending deposit without reason; a reviewer needs one")
    void archive() {
        DocumentEntity own = doc(TargetType.VEHICLE, vehicle, "INSURANCE", "PENDING");
        when(documents.findById(own.getId())).thenReturn(Mono.just(own));
        StepVerifier.create(service.archive(actor, own.getId(), null)).verifyComplete();
        assertEquals("Dépôt retiré", own.getArchiveReason());
        assertNotNull(own.getArchivedAt());
        StepVerifier.create(service.archive(actor, own.getId(), null)).expectError(DomainException.class).verify();

        DocumentEntity approved = doc(TargetType.VEHICLE, vehicle, "INSURANCE", "APPROVED");
        when(documents.findById(approved.getId())).thenReturn(Mono.just(approved));
        StepVerifier.create(service.archive(manager, approved.getId(), " ")).expectError(DomainException.class).verify();
        StepVerifier.create(service.archive(manager, approved.getId(), " sold ")).verifyComplete();
        assertEquals("sold", approved.getArchiveReason());
        verify(access).assertCanReview(manager, TargetType.VEHICLE, vehicle);
    }

    // ── Reading ────────────────────────────────────────────────────────

    @Test
    @DisplayName("Reading a dossier requires read access")
    void reading() {
        DocumentEntity d = doc(TargetType.VEHICLE, vehicle, "INSURANCE", "APPROVED");
        when(documents.findActive("VEHICLE", vehicle)).thenReturn(Flux.just(d));
        when(documents.findHistory("VEHICLE", vehicle)).thenReturn(Flux.just(d, d));
        when(documents.findById(d.getId())).thenReturn(Mono.just(d));
        StepVerifier.create(service.listActive(actor, TargetType.VEHICLE, vehicle)).expectNextCount(1).verifyComplete();
        StepVerifier.create(service.history(actor, TargetType.VEHICLE, vehicle)).expectNextCount(2).verifyComplete();
        StepVerifier.create(service.getById(actor, d.getId())).expectNext(d).verifyComplete();
        when(access.assertCanRead(any(), any(), any())).thenReturn(Mono.error(new AccessDeniedException("no")));
        StepVerifier.create(service.getById(actor, d.getId())).expectError(AccessDeniedException.class).verify();
    }

    @Test
    @DisplayName("Checklist puts mandatory pieces first and reflects states and open requests")
    void checklist() {
        DocumentEntity license = doc(TargetType.DRIVER, driver, "DRIVING_LICENSE", "APPROVED");
        license.setCurrent(true);
        DocumentEntity renewal = doc(TargetType.DRIVER, driver, "DRIVING_LICENSE", "PENDING");
        DocumentEntity rejected = doc(TargetType.DRIVER, driver, "MEDICAL_CERT", "REJECTED");
        when(compliance.requiredTypes(TargetType.DRIVER, driver)).thenReturn(Mono.just(Set.of("DRIVING_LICENSE", "MEDICAL_CERT")));
        when(documents.findActive("DRIVER", driver)).thenReturn(Flux.just(license, renewal, rejected));
        db.on("SELECT doc_type, requested_at, message", row("doc_type", "ID_CARD", "requested_at", LocalDateTime.now(), "message", "please"));

        StepVerifier.create(service.checklist(actor, TargetType.DRIVER, driver).collectList())
                .assertNext(items -> {
                    assertEquals(5, items.size());
                    assertTrue(items.get(0).mandatory() && items.get(1).mandatory());
                    var lic = items.stream().filter(i -> i.docType().equals("DRIVING_LICENSE")).findFirst().orElseThrow();
                    assertEquals("OK", lic.state());
                    assertTrue(lic.renewalPending());
                    var med = items.stream().filter(i -> i.docType().equals("MEDICAL_CERT")).findFirst().orElseThrow();
                    assertEquals("REJECTED", med.state());
                    var id = items.stream().filter(i -> i.docType().equals("ID_CARD")).findFirst().orElseThrow();
                    assertEquals("MISSING", id.state());
                    assertEquals("please", id.requestMessage());
                })
                .verifyComplete();
    }

    // ── Transversal views ──────────────────────────────────────────────

    private void scope() {
        UUID mgr = UUID.randomUUID();
        db.on("WITH f AS", row("target_type", "VEHICLE", "target_id", vehicle, "name", "LT 1", "company_id", company),
                row("target_type", "DRIVER", "target_id", driver, "name", "John Doe", "company_id", company),
                row("target_type", "MANAGER", "target_id", mgr, "name", "Jane", "company_id", null));
        DocumentEntity insurance = doc(TargetType.VEHICLE, vehicle, "INSURANCE", "APPROVED");
        insurance.setCurrent(true);
        insurance.setExpiryDate(today.plusDays(10));
        DocumentEntity control = doc(TargetType.VEHICLE, vehicle, "TECHNICAL_CONTROL", "APPROVED");
        control.setCurrent(true);
        control.setExpiryDate(today.minusDays(3));
        DocumentEntity pending = doc(TargetType.VEHICLE, vehicle, "REGISTRATION", "PENDING");
        DocumentEntity misfiled = doc(TargetType.MANAGER, driver, "ID_CARD", "APPROVED");
        when(documents.findActiveForTargets(any())).thenReturn(Flux.just(insurance, control, pending, misfiled));
        when(compliance.requiredTypesOfCompany(TargetType.VEHICLE, company))
                .thenReturn(Mono.just(Set.of("INSURANCE", "TECHNICAL_CONTROL", "REGISTRATION")));
        when(compliance.requiredTypesOfCompany(TargetType.DRIVER, company)).thenReturn(Mono.just(Set.of("DRIVING_LICENSE")));
        when(compliance.requiredTypesOfCompany(TargetType.MANAGER, company)).thenReturn(Mono.just(Set.of()));
    }

    @Test
    @DisplayName("Pending queue, expiring and expired views are computed from the actor's scope")
    void transversalViews() {
        scope();
        StepVerifier.create(service.pending(actor))
                .assertNext(e -> {
                    assertEquals("REGISTRATION", e.getKey().getDocType());
                    assertEquals("LT 1", e.getValue());
                })
                .verifyComplete();
        StepVerifier.create(service.expiring(actor, 30))
                .assertNext(t -> {
                    assertEquals("INSURANCE", t.docType());
                    assertEquals(10, t.daysUntilExpiry());
                })
                .verifyComplete();
        StepVerifier.create(service.expired(actor))
                .assertNext(t -> assertEquals("TECHNICAL_CONTROL", t.docType()))
                .verifyComplete();
    }

    @Test
    @DisplayName("Missing view lists required pieces never deposited or rejected")
    void missing() {
        scope();
        StepVerifier.create(service.missing(actor).collectList())
                .assertNext(list -> {
                    assertEquals(1, list.size());
                    assertEquals("DRIVING_LICENSE", list.get(0).docType());
                    assertEquals("John Doe", list.get(0).entityName());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("Compliance report counts required pieces per state and the compliant targets")
    void report() {
        scope();
        StepVerifier.create(service.report(actor))
                .assertNext(r -> {
                    assertEquals(4, r.totalDocuments());
                    assertEquals(1, r.expiringSoonDocuments());
                    assertEquals(1, r.expiredDocuments());
                    assertEquals(1, r.pendingDocuments());
                    assertEquals(1, r.missingDocuments());
                    assertEquals(1, r.compliantTargets(), "only the manager without required piece is clean");
                    assertEquals(3, r.totalTargets());
                    assertEquals(25.0, r.complianceRate());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("An actor without targets is fully compliant")
    void report_empty() {
        StepVerifier.create(service.report(actor))
                .assertNext(r -> assertEquals(100.0, r.complianceRate()))
                .verifyComplete();
    }

    // ── Policy ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("Catalog uses the company policy, or the legal base without company")
    void catalog() {
        StepVerifier.create(service.catalog(actor).collectList())
                .assertNext(list -> {
                    assertEquals(15, list.size());
                    assertTrue(list.stream().filter(c -> c.docType().equals("INSURANCE")).findFirst().orElseThrow().mandatory());
                    assertFalse(list.stream().filter(c -> c.docType().equals("TAX_STICKER")).findFirst().orElseThrow().mandatory());
                })
                .verifyComplete();
        when(companyScope.resolveCompanyId(actor)).thenReturn(Mono.just(company));
        when(compliance.requiredTypesOfCompany(any(), eq(company))).thenReturn(Mono.just(Set.of("TAX_STICKER")));
        StepVerifier.create(service.catalog(actor).filter(DocumentService.CatalogEntry::mandatory).collectList())
                .assertNext(list -> assertEquals(List.of("TAX_STICKER"), list.stream().map(DocumentService.CatalogEntry::docType).toList()))
                .verifyComplete();
    }

    @Test
    @DisplayName("Policy: unknown or OTHER types are refused, legal pieces stay mandatory, others are upserted")
    void setPolicy() {
        StepVerifier.create(service.setPolicy(actor, TargetType.VEHICLE, "OTHER", true)).expectErrorSatisfies(e -> assertCode(e, "DOC_008")).verify();
        StepVerifier.create(service.setPolicy(actor, TargetType.VEHICLE, "NOPE", true)).expectErrorSatisfies(e -> assertCode(e, "DOC_008")).verify();
        StepVerifier.create(service.setPolicy(actor, TargetType.VEHICLE, "INSURANCE", false)).expectError(DomainException.class).verify();
        when(companyScope.requireOwnCompany(actor)).thenReturn(Mono.just(company));
        StepVerifier.create(service.setPolicy(actor, TargetType.VEHICLE, "TAX_STICKER", true)).verifyComplete();
        assertEquals(Map.of("c", company, "t", "VEHICLE", "d", "TAX_STICKER", "m", true),
                filtered(db.last("INSERT INTO fleet.document_policies").bindings()));
        verify(hub).upsertPolicy("VEHICLE", "TAX_STICKER", true);
    }

    private static Map<String, Object> filtered(Map<String, Object> b) {
        Map<String, Object> copy = new java.util.HashMap<>(b);
        copy.remove("now");
        return copy;
    }

    // ── Requests ───────────────────────────────────────────────────────

    @Test
    @DisplayName("Requesting a piece: not for vehicles, only catalog pieces, then stored and notified")
    void requestDocument() {
        StepVerifier.create(service.requestDocument(manager, TargetType.VEHICLE, vehicle, "INSURANCE", null))
                .expectError(DomainException.class).verify();
        StepVerifier.create(service.requestDocument(manager, TargetType.DRIVER, driver, "OTHER", null))
                .expectError(DomainException.class).verify();
        StepVerifier.create(service.requestDocument(manager, TargetType.DRIVER, driver, "MEDICAL_CERT", " before Monday "))
                .assertNext(r -> {
                    assertEquals("MEDICAL_CERT", r.docType());
                    assertEquals("before Monday", r.message());
                })
                .verifyComplete();
        assertEquals("before Monday", db.last("INSERT INTO fleet.document_requests").bindings().get("m"));
        assertTrue(db.ran("UPDATE fleet.document_requests SET fulfilled_at = :now\n"));
        assertEquals(driver, db.last("INSERT INTO fleet.notifications").bindings().get("user"));
        StepVerifier.create(service.requestDocument(manager, TargetType.MANAGER, UUID.randomUUID(), "ID_CARD", null))
                .assertNext(r -> assertNull(r.message())).verifyComplete();
    }
}
