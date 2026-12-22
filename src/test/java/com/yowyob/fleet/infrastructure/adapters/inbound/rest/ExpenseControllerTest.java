package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.AccessScopeService;
import com.yowyob.fleet.application.service.CompanyScopeService;
import com.yowyob.fleet.application.service.ResourceAccessService;
import com.yowyob.fleet.domain.model.Expense;
import com.yowyob.fleet.domain.ports.in.ManageExpenseUseCase;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import com.yowyob.fleet.infrastructure.support.Tracked;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExpenseControllerTest {

    private final ManageExpenseUseCase expenses = mock(ManageExpenseUseCase.class);
    private final ResourceAccessService access = mock(ResourceAccessService.class);
    private final CompanyScopeService companyScope = mock(CompanyScopeService.class);
    private final AccessScopeService accessScope = mock(AccessScopeService.class);
    private final UUID me = UUID.randomUUID();
    private final UUID vehicle = UUID.randomUUID();
    private final UUID expenseId = UUID.randomUUID();

    private WebTestClient client(org.springframework.security.core.Authentication auth) {
        return ControllerClient.bind(new ExpenseController(expenses, access, companyScope, accessScope), auth);
    }

    private Expense expense(Expense.ExpenseStatus status, Expense.ApprovalLevel level) {
        Expense e = new Expense(expenseId, Expense.ExpenseType.TOLL, new BigDecimal("2000"), "Toll, \"north\"",
                LocalDateTime.of(2026, 11, 1, 9, 0), Expense.SourceType.MANUAL, null, vehicle, "LT-1",
                UUID.randomUUID(), me, null, "Driver One", null);
        e.setStatus(status);
        e.setApprovalLevel(level);
        return e;
    }

    private String createBody() {
        return "{\"expenseType\":\"TOLL\",\"amount\":2000,\"vehicleId\":\"" + vehicle + "\"}";
    }

    @Test
    void driverCreatingExpense_mustOperateTheVehicle() {
        when(access.assertDriverOperatesVehicle(me, vehicle)).thenReturn(Mono.empty());
        when(expenses.createManualExpense(any())).thenReturn(Mono.just(expense(Expense.ExpenseStatus.PENDING, Expense.ApprovalLevel.MANAGER)));

        client(TestAuth.driver(me)).post().uri("/api/v1/budget/expenses").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(createBody()).exchange().expectStatus().isCreated()
                .expectBody().jsonPath("$.id").isEqualTo(expenseId.toString()).jsonPath("$.vehicleRegistration").isEqualTo("LT-1");

        verify(access).assertDriverOperatesVehicle(me, vehicle);
        verify(access, never()).assertVehicleAccess(any(), any());
        ArgumentCaptor<ManageExpenseUseCase.CreateManualExpenseCommand> c = ArgumentCaptor.forClass(ManageExpenseUseCase.CreateManualExpenseCommand.class);
        verify(expenses).createManualExpense(c.capture());
        assertEquals(Expense.ExpenseType.TOLL, c.getValue().expenseType());
        assertEquals(new BigDecimal("2000"), c.getValue().amount());
    }

    @Test
    void managerCreatingExpenseOutsideScope_isForbiddenAndNothingIsCreated() {
        Tracked<Expense> created = Tracked.of(expense(Expense.ExpenseStatus.PENDING, Expense.ApprovalLevel.MANAGER));
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.error(new AccessDeniedException("out of scope")));
        when(expenses.createManualExpense(any())).thenReturn(created.mono());

        client(TestAuth.manager(me)).post().uri("/api/v1/budget/expenses").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(createBody()).exchange().expectStatus().isForbidden();
        assertFalse(created.wasSubscribed());
        verify(access, never()).assertDriverOperatesVehicle(any(), any());
    }

    @Test
    void createExpense_invalidBody_isRejected() {
        client(TestAuth.manager(me)).post().uri("/api/v1/budget/expenses").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"expenseType\":\"TOLL\",\"amount\":-5}").exchange().expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.fields.amount").exists()
                .jsonPath("$.fields.vehicleId").exists();
    }

    @Test
    void companyListing_adminOnlyKeepsPendingAdminLevelExpenses() {
        UUID company = UUID.randomUUID();
        when(companyScope.requireOwnCompany(me)).thenReturn(Mono.just(company));
        when(expenses.getAllByCompany(company)).thenAnswer(i -> Flux.just(
                expense(Expense.ExpenseStatus.PENDING, Expense.ApprovalLevel.ADMIN),
                expense(Expense.ExpenseStatus.PENDING, Expense.ApprovalLevel.MANAGER),
                expense(Expense.ExpenseStatus.APPROVED, Expense.ApprovalLevel.ADMIN)));
        WebTestClient c = client(TestAuth.admin(me));
        c.get().uri("/api/v1/budget/expenses/company?adminOnly=true").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(1);
        c.get().uri("/api/v1/budget/expenses/company").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(3);
    }

    @Test
    void scopedReadsAndMutations_checkAccessFirst() {
        Expense e = expense(Expense.ExpenseStatus.PENDING, Expense.ApprovalLevel.MANAGER);
        UUID fleet = UUID.randomUUID();
        UUID driver = UUID.randomUUID();
        when(access.assertExpenseAccess(me, expenseId)).thenReturn(Mono.empty());
        when(access.assertFleetAccess(me, fleet)).thenReturn(Mono.empty());
        when(access.assertVehicleAccess(me, vehicle)).thenReturn(Mono.empty());
        when(access.assertDriverAccess(me, driver)).thenReturn(Mono.empty());
        when(expenses.getById(expenseId)).thenReturn(Mono.just(e));
        when(expenses.getByFleet(fleet)).thenReturn(Flux.just(e));
        when(expenses.getByVehicle(vehicle)).thenReturn(Flux.just(e));
        when(expenses.getByDriver(driver)).thenReturn(Flux.just(e));
        when(expenses.getTotalApprovedByVehicle(vehicle)).thenReturn(Mono.just(BigDecimal.TEN));
        when(expenses.getTotalApprovedByFleet(fleet)).thenReturn(Mono.just(BigDecimal.ONE));
        when(expenses.approve(expenseId, me)).thenReturn(Mono.just(e));
        when(expenses.reject(any())).thenReturn(Mono.just(e));
        when(expenses.update(any())).thenReturn(Mono.just(e));
        when(expenses.attachReceipt(eq(expenseId), any(), any(), any())).thenReturn(Mono.just(e));
        when(expenses.delete(expenseId)).thenReturn(Mono.empty());
        WebTestClient c = client(TestAuth.manager(me));

        c.get().uri("/api/v1/budget/expenses/{id}", expenseId).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/budget/expenses/fleet/{id}", fleet).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/budget/expenses/vehicle/{id}", vehicle).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/budget/expenses/driver/{id}", driver).exchange().expectStatus().isOk();
        c.get().uri("/api/v1/budget/expenses/vehicle/{id}/total", vehicle).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.total").isEqualTo(10);
        c.get().uri("/api/v1/budget/expenses/fleet/{id}/total", fleet).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.entityId").isEqualTo(fleet.toString());
        c.patch().uri("/api/v1/budget/expenses/{id}/approve", expenseId).exchange().expectStatus().isOk();
        c.patch().uri("/api/v1/budget/expenses/{id}/reject", expenseId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"rejectionReason\":\"no receipt\"}").exchange().expectStatus().isOk();
        c.patch().uri("/api/v1/budget/expenses/{id}/reject", expenseId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"rejectionReason\":\"\"}").exchange().expectStatus().isBadRequest();
        c.put().uri("/api/v1/budget/expenses/{id}", expenseId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"amount\":3000,\"description\":\"fixed\"}").exchange().expectStatus().isOk();
        c.put().uri("/api/v1/budget/expenses/{id}/receipt", expenseId).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"fileUrl\":\"/f.pdf\",\"fileName\":\"f.pdf\",\"mimeType\":\"application/pdf\"}").exchange().expectStatus().isOk();
        c.delete().uri("/api/v1/budget/expenses/{id}", expenseId).exchange().expectStatus().isNoContent();

        ArgumentCaptor<ManageExpenseUseCase.ValidateExpenseCommand> rej = ArgumentCaptor.forClass(ManageExpenseUseCase.ValidateExpenseCommand.class);
        verify(expenses).reject(rej.capture());
        assertEquals("no receipt", rej.getValue().rejectionReason());
        ArgumentCaptor<ManageExpenseUseCase.UpdateExpenseCommand> upd = ArgumentCaptor.forClass(ManageExpenseUseCase.UpdateExpenseCommand.class);
        verify(expenses).update(upd.capture());
        assertEquals(new BigDecimal("3000"), upd.getValue().amount());
        verify(expenses).attachReceipt(expenseId, "/f.pdf", "f.pdf", "application/pdf");
    }

    @Test
    void deniedApproval_neverApproves() {
        Tracked<Expense> approved = Tracked.of(expense(Expense.ExpenseStatus.APPROVED, Expense.ApprovalLevel.MANAGER));
        when(access.assertExpenseAccess(me, expenseId)).thenReturn(Mono.error(new AccessDeniedException("no")));
        when(expenses.approve(expenseId, me)).thenReturn(approved.mono());
        client(TestAuth.admin(me)).patch().uri("/api/v1/budget/expenses/{id}/approve", expenseId)
                .exchange().expectStatus().isForbidden();
        assertFalse(approved.wasSubscribed());
    }

    @Test
    void managerListingsFiltersAndSummary() {
        Expense e = expense(Expense.ExpenseStatus.PENDING, Expense.ApprovalLevel.MANAGER);
        LocalDateTime start = LocalDateTime.of(2026, 11, 1, 0, 0);
        when(expenses.getAllByManager(me)).thenAnswer(i -> Flux.just(e));
        when(expenses.getPendingExpenses(me)).thenReturn(Flux.just(e));
        when(expenses.getByType(Expense.ExpenseType.TOLL, me)).thenReturn(Flux.just(e));
        when(expenses.getByStatus(Expense.ExpenseStatus.PENDING, me)).thenReturn(Flux.just(e));
        when(expenses.getByDateRange(start, start.plusDays(1), me)).thenReturn(Flux.just(e));
        when(expenses.getSummaryByManager(me)).thenReturn(Mono.empty());
        WebTestClient c = client(TestAuth.manager(me));

        c.get().uri("/api/v1/budget/expenses").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/budget/expenses/pending").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/budget/expenses/filter?type=TOLL").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/budget/expenses/filter?status=PENDING").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/budget/expenses/filter").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/budget/expenses/range?start=2026-11-01T00:00:00&end=2026-11-02T00:00:00").exchange().expectStatus().isOk();
        c.get().uri("/api/v1/budget/expenses/summary").exchange().expectStatus().isOk();
        verify(expenses).getByType(Expense.ExpenseType.TOLL, me);
        verify(expenses).getByStatus(Expense.ExpenseStatus.PENDING, me);
    }

    @Test
    void driverSeesOwnExpensesViaLocalId() {
        UUID local = UUID.randomUUID();
        when(accessScope.resolveLocalUserId(me)).thenReturn(Mono.just(local));
        when(expenses.getByDriver(local)).thenReturn(Flux.just(expense(Expense.ExpenseStatus.PENDING, Expense.ApprovalLevel.MANAGER)));
        client(TestAuth.driver(me)).get().uri("/api/v1/budget/expenses/mine").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(1);
        verify(expenses).getByDriver(local);
    }

    @Test
    void exportCsv_returnsAttachmentWithEscapedValues() {
        when(expenses.getAllByManager(me)).thenReturn(Flux.just(expense(Expense.ExpenseStatus.APPROVED, Expense.ApprovalLevel.MANAGER)));
        client(TestAuth.manager(me)).get().uri("/api/v1/budget/expenses/export/csv").exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Content-Disposition", "attachment; filename=\"depenses.csv\"")
                .expectBody(String.class).value(csv -> {
                    assertTrue(csv.contains("ID"));
                    assertTrue(csv.contains(expenseId.toString()));
                    assertTrue(csv.contains("LT-1"));
                    assertTrue(csv.contains("\"Toll, \"\"north\"\"\""));
                });
    }
}
