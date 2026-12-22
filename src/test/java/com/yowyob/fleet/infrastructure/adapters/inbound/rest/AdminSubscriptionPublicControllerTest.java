package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.CompanyScopeService;
import com.yowyob.fleet.application.service.PlanLimitGuard;
import com.yowyob.fleet.application.service.SubscriptionCheckoutService;
import com.yowyob.fleet.application.service.SubscriptionPlanService;
import com.yowyob.fleet.application.service.SubscriptionRegistrationService;
import com.yowyob.fleet.domain.model.SubscriptionPlan;
import com.yowyob.fleet.domain.ports.in.AuthUseCase;
import com.yowyob.fleet.domain.ports.in.ManageAdminUseCase;
import com.yowyob.fleet.domain.ports.in.ManageFleetUseCase;
import com.yowyob.fleet.infrastructure.mappers.FleetMapperImpl;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.FakeDatabaseClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AdminSubscriptionPublicControllerTest {

    private static final Answer<Object> EMPTY = inv -> {
        Class<?> type = inv.getMethod().getReturnType();
        if (type == Flux.class) return Flux.empty();
        if (type == Mono.class) return Mono.empty();
        return null;
    };

    private final UUID me = UUID.randomUUID();

    // ── Admin management of fleet managers ────────────────────────────────

    private final ManageAdminUseCase admin = mock(ManageAdminUseCase.class, EMPTY);
    private final ManageFleetUseCase fleets = mock(ManageFleetUseCase.class, EMPTY);

    private WebTestClient adminClient(Authentication auth) {
        return ControllerClient.bind(new AdminManagerController(admin, fleets, new FleetMapperImpl()), auth);
    }

    @Test
    void managerActions_passSuperAdminFlag() {
        UUID manager = UUID.randomUUID();
        String base = "/api/v1/admin/management/managers";
        adminClient(TestAuth.admin(me)).get().uri(base).exchange().expectStatus().isOk();
        adminClient(TestAuth.superAdmin(me)).get().uri(base).exchange().expectStatus().isOk();
        verify(admin).listManagerAccounts(me, false);
        verify(admin).listManagerAccounts(me, true);

        WebTestClient c = adminClient(TestAuth.admin(me));
        c.get().uri(base + "/{id}", manager).exchange().expectStatus().isOk();
        c.post().uri(base + "/{id}/suspend", manager).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"audit\"}").exchange().expectStatus().isOk();
        c.post().uri(base + "/{id}/suspend", manager).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"\"}").exchange().expectStatus().isBadRequest();
        c.post().uri(base + "/{id}/reactivate", manager).exchange().expectStatus().isOk();
        c.patch().uri(base + "/{id}/toggle", manager).exchange().expectStatus().isOk();
        c.delete().uri(base + "/{id}", manager).exchange().expectStatus().isOk();
        c.get().uri(base + "/{id}/fleets", manager).exchange().expectStatus().isOk();
        c.post().uri(base + "/{id}/fleets", manager).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"fleetIds\":[]}").exchange().expectStatus().isBadRequest();
        UUID fleet = UUID.randomUUID();
        c.post().uri(base + "/{id}/fleets", manager).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"fleetIds\":[\"" + fleet + "\"]}").exchange().expectStatus().isOk();
        verify(admin).suspendManager(manager, "audit", me, false);
        verify(admin).deleteManager(manager, me, false);
        verify(fleets).assignFleetsToManager(List.of(fleet), manager, me);
    }

    @Test
    void createManager_validatesPasswordPhoneAndName() {
        String valid = "{\"username\":\"mgr\",\"password\":\"Str0ng!Passw\",\"email\":\"m@x.cm\",\"phone\":\"+237690000000\","
                + "\"lastName\":\"Doe\",\"companyName\":\"ACME\"}";
        WebTestClient c = adminClient(TestAuth.admin(me));
        c.post().uri("/api/v1/admin/management/managers").contentType(MediaType.APPLICATION_JSON).bodyValue(valid)
                .exchange().expectStatus().isCreated();
        ArgumentCaptor<AuthUseCase.RegisterCommand> cmd = ArgumentCaptor.forClass(AuthUseCase.RegisterCommand.class);
        verify(admin).createManager(cmd.capture(), eq("ACME"), eq(me));
        assertEquals(List.of("FLEET_MANAGER"), cmd.getValue().roles());
        for (String bad : List.of(valid.replace("Str0ng!Passw", "short"), valid.replace("+237690000000", "abc"),
                valid.replace(",\"lastName\":\"Doe\"", ""))) {
            c.post().uri("/api/v1/admin/management/managers").contentType(MediaType.APPLICATION_JSON).bodyValue(bad)
                    .exchange().expectStatus().isBadRequest();
        }
    }

    // ── Company subscription ──────────────────────────────────────────────

    @Test
    void companySubscription_routesToTheCallerCompany() {
        PlanLimitGuard guard = mock(PlanLimitGuard.class, EMPTY);
        SubscriptionCheckoutService checkout = mock(SubscriptionCheckoutService.class, EMPTY);
        CompanyScopeService scope = mock(CompanyScopeService.class);
        UUID company = UUID.randomUUID();
        UUID plan = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        when(scope.requireOwnCompany(me)).thenReturn(Mono.just(company));
        WebTestClient c = ControllerClient.bind(new CompanySubscriptionController(guard, checkout, scope), TestAuth.admin(me));
        String base = "/api/v1/organization/subscription";
        c.get().uri(base).exchange().expectStatus().isOk();
        c.post().uri(base + "/checkout").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"planId\":\"" + plan + "\",\"billingCycle\":\"MONTHLY\"}").exchange().expectStatus().isOk();
        c.post().uri(base + "/checkout").contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isBadRequest();
        c.get().uri(base + "/orders").exchange().expectStatus().isOk();
        c.post().uri(base + "/orders/{o}/simulate-payment", order).exchange().expectStatus().isOk();
        c.post().uri(base + "/orders/{o}/cancel", order).exchange().expectStatus().isOk();
        verify(guard).getSubscription(me);
        verify(checkout).checkout(company, plan, com.yowyob.fleet.domain.model.BillingCycle.MONTHLY);
        verify(checkout).listOrders(company);
        verify(checkout).simulatePayment(company, order);
        verify(checkout).cancelOrder(company, order);
    }

    // ── Public endpoints ──────────────────────────────────────────────────

    @Test
    void publicPlans_onlyListActivePlans() {
        SubscriptionPlanService plans = mock(SubscriptionPlanService.class);
        SubscriptionPlan active = mock(SubscriptionPlan.class);
        SubscriptionPlan inactive = mock(SubscriptionPlan.class);
        when(active.isActive()).thenReturn(true);
        when(plans.listPlans()).thenReturn(Flux.just(active, inactive));
        var response = new PublicApiController(plans, mock(SubscriptionRegistrationService.class), mock(com.yowyob.fleet.application.service.PublicStatsService.class)).listActivePlans().block();
        assertEquals(List.of(active), response.data());
    }

    @Test
    void publicManagerRegistration_requiresStrongPasswordAndDocuments() {
        SubscriptionRegistrationService registration = mock(SubscriptionRegistrationService.class);
        when(registration.registerManager(any())).thenReturn(Mono.just(java.util.Map.of("status", "PENDING")));
        WebTestClient c = ControllerClient.bind(new PublicApiController(mock(SubscriptionPlanService.class), registration, mock(com.yowyob.fleet.application.service.PublicStatsService.class)), null);
        String valid = "{\"username\":\"acme\",\"password\":\"Str0ng!Passw\",\"email\":\"a@acme.cm\",\"phone\":\"+237\","
                + "\"firstName\":\"Ann\",\"lastName\":\"Doe\",\"companyName\":\"ACME\","
                + "\"documents\":[{\"docType\":\"RCCM\",\"fileUrl\":\"/f.pdf\"}]}";
        c.post().uri("/api/v1/public/register-manager").contentType(MediaType.APPLICATION_JSON).bodyValue(valid)
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.data.status").isEqualTo("PENDING");
        ArgumentCaptor<SubscriptionRegistrationService.RegisterManagerCommand> cmd =
                ArgumentCaptor.forClass(SubscriptionRegistrationService.RegisterManagerCommand.class);
        verify(registration).registerManager(cmd.capture());
        assertEquals("RCCM", cmd.getValue().documents().get(0).docType());

        SubscriptionRegistrationService untouched = mock(SubscriptionRegistrationService.class);
        WebTestClient c2 = ControllerClient.bind(new PublicApiController(mock(SubscriptionPlanService.class), untouched, mock(com.yowyob.fleet.application.service.PublicStatsService.class)), null);
        for (String bad : List.of(valid.replace("Str0ng!Passw", "weak"),
                valid.replace("[{\"docType\":\"RCCM\",\"fileUrl\":\"/f.pdf\"}]", "[]"),
                valid.replace("\"fileUrl\":\"/f.pdf\"", "\"fileUrl\":\"\""))) {
            c2.post().uri("/api/v1/public/register-manager").contentType(MediaType.APPLICATION_JSON).bodyValue(bad)
                    .exchange().expectStatus().isBadRequest();
        }
        verifyNoInteractions(untouched);
    }

    // ── Company expense policy ────────────────────────────────────────────

    @Test
    void expensePolicy_readsAndUpdatesTheCompanyThreshold() {
        CompanyScopeService scope = mock(CompanyScopeService.class);
        UUID company = UUID.randomUUID();
        when(scope.resolveCompanyId(me)).thenReturn(Mono.just(company));
        when(scope.requireOwnCompany(me)).thenReturn(Mono.just(company));
        FakeDatabaseClient db = new FakeDatabaseClient().rows("SELECT expense_approval_threshold",
                List.of(FakeDatabaseClient.row("t", new BigDecimal("50000"))));
        WebTestClient c = ControllerClient.bind(new CompanyExpensePolicyController(scope, db.client()), TestAuth.admin(me));
        c.get().uri("/api/v1/organization/expense-policy").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.approvalThreshold").isEqualTo(50000);
        c.put().uri("/api/v1/organization/expense-policy").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"approvalThreshold\":75000}").exchange().expectStatus().isOk();
        assertEquals(new BigDecimal("75000"), db.find("UPDATE fleet.companies").binds().get("t"));
        assertEquals(company, db.find("UPDATE fleet.companies").binds().get("c"));
        c.put().uri("/api/v1/organization/expense-policy").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"approvalThreshold\":-1}").exchange().expectStatus().isBadRequest();
    }
}
