package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.AppSettingsService;
import com.yowyob.fleet.application.service.SubscriptionCheckoutService;
import com.yowyob.fleet.application.service.SubscriptionRegistrationService;
import com.yowyob.fleet.application.service.SuperAdminDashboardService;
import com.yowyob.fleet.domain.model.BillingCycle;
import com.yowyob.fleet.domain.ports.in.AuthUseCase;
import com.yowyob.fleet.domain.ports.in.ManageSubscriptionPlanUseCase;
import com.yowyob.fleet.domain.ports.in.ManageSuperAdminUseCase;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SuperAdminControllerTest {

    private final ManageSuperAdminUseCase superAdmin = mock(ManageSuperAdminUseCase.class);
    private final SuperAdminDashboardService dashboard = mock(SuperAdminDashboardService.class);
    private final ManageSubscriptionPlanUseCase plans = mock(ManageSubscriptionPlanUseCase.class);
    private final SubscriptionCheckoutService checkout = mock(SubscriptionCheckoutService.class);
    private final AppSettingsService settings = mock(AppSettingsService.class);
    private final SubscriptionRegistrationService registration = mock(SubscriptionRegistrationService.class);
    private final UUID me = UUID.randomUUID();
    private final WebTestClient client = ControllerClient.bind(
            new SuperAdminController(superAdmin, dashboard, plans, checkout, settings, registration), TestAuth.superAdmin(me));

    private static final String VALID_ADMIN = """
            {"username":"acme","password":"Str0ng!Passw","email":"admin@acme.cm","phone":"+237690000000","firstName":"Ann"}
            """;

    private MultipartBodyBuilder multipart(String userJson, boolean withFile) {
        MultipartBodyBuilder b = new MultipartBodyBuilder();
        b.part("user", userJson).contentType(MediaType.APPLICATION_JSON);
        if (withFile) {
            b.part("file", new ByteArrayResource(new byte[]{1, 2, 3}) {
                @Override
                public String getFilename() {
                    return "logo.png";
                }
            }).contentType(MediaType.IMAGE_PNG);
        }
        return b;
    }

    @Test
    void createAdmin_withPhoto_registersFleetAdminWithFileContent() {
        when(superAdmin.createAdmin(any())).thenReturn(Mono.just(TestAuth.user(UUID.randomUUID(), "FLEET_ADMIN")));
        client.post().uri("/api/v1/admin/super/admins").contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(multipart(VALID_ADMIN, true).build()))
                .exchange().expectStatus().isCreated();

        ArgumentCaptor<AuthUseCase.RegisterCommand> c = ArgumentCaptor.forClass(AuthUseCase.RegisterCommand.class);
        verify(superAdmin).createAdmin(c.capture());
        assertEquals("acme", c.getValue().username());
        assertEquals(List.of("FLEET_ADMIN"), c.getValue().roles());
        assertEquals("logo.png", c.getValue().photo().filename());
        assertEquals("image/png", c.getValue().photo().contentType());
        assertArrayEquals(new byte[]{1, 2, 3}, c.getValue().photo().data());
    }

    @Test
    void createAdmin_withoutPhoto_registersWithNullPhoto() {
        when(superAdmin.createAdmin(any())).thenReturn(Mono.just(TestAuth.user(UUID.randomUUID(), "FLEET_ADMIN")));
        client.post().uri("/api/v1/admin/super/admins").contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(multipart(VALID_ADMIN, false).build()))
                .exchange().expectStatus().isCreated();
        ArgumentCaptor<AuthUseCase.RegisterCommand> c = ArgumentCaptor.forClass(AuthUseCase.RegisterCommand.class);
        verify(superAdmin).createAdmin(c.capture());
        assertNull(c.getValue().photo());
    }

    @Test
    void createAdmin_weakPasswordBadPhoneOrNoName_isRejected() {
        for (String body : List.of(
                VALID_ADMIN.replace("Str0ng!Passw", "weakpass"),
                VALID_ADMIN.replace("+237690000000", "06-90-00"),
                VALID_ADMIN.replace(",\"firstName\":\"Ann\"", ""),
                VALID_ADMIN.replace("admin@acme.cm", "not-an-email"))) {
            client.post().uri("/api/v1/admin/super/admins").contentType(MediaType.MULTIPART_FORM_DATA)
                    .body(BodyInserters.fromMultipartData(multipart(body, false).build()))
                    .exchange().expectStatus().isBadRequest();
        }
        verifyNoInteractions(superAdmin);
    }

    @Test
    void adminListingDetailsAndToggle() {
        UUID admin = UUID.randomUUID();
        when(superAdmin.listAdmins("Bearer t")).thenReturn(Flux.empty());
        when(superAdmin.getAdminDetails(admin, "Bearer t")).thenReturn(Mono.empty());
        when(superAdmin.toggleAdminStatus(admin, me)).thenReturn(Mono.empty());
        when(dashboard.getDashboardStats("30d")).thenReturn(Mono.empty());

        client.get().uri("/api/v1/admin/super/admins").header("Authorization", "Bearer t").exchange().expectStatus().isOk();
        client.get().uri("/api/v1/admin/super/admins/{id}", admin).header("Authorization", "Bearer t").exchange().expectStatus().isOk();
        client.patch().uri("/api/v1/admin/super/admins/{id}/toggle", admin).exchange().expectStatus().isOk();
        client.get().uri("/api/v1/admin/super/dashboard-stats?period=30d").exchange().expectStatus().isOk();
        verify(superAdmin).toggleAdminStatus(admin, me);
        verify(dashboard).getDashboardStats("30d");
    }

    @Test
    void plans_createUpdateDeactivateAndFeatures() {
        UUID plan = UUID.randomUUID();
        when(plans.createPlan(any())).thenReturn(Mono.empty());
        when(plans.updatePlan(any(), any())).thenReturn(Mono.empty());
        when(plans.deactivatePlan(plan)).thenReturn(Mono.empty());
        when(plans.listPlans()).thenReturn(Flux.empty());
        when(plans.getPlanFeatures(plan)).thenReturn(Flux.just(new ManageSubscriptionPlanUseCase.PlanFeatureCommand("TRIPS", "Trips", true)));
        when(plans.replacePlanFeatures(eq(plan), any())).thenReturn(Mono.empty());

        String body = """
                {"name":"Pro","maxFleets":3,"maxVehicles":50,"maxDrivers":60,"monthlyPrice":25000,"currency":"XAF",
                 "technicalFeatures":[{"key":"KPI_REPORTS","label":"KPI","enabled":true}]}
                """;
        client.post().uri("/api/v1/admin/super/plans").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isCreated();
        ArgumentCaptor<ManageSubscriptionPlanUseCase.CreatePlanCommand> c = ArgumentCaptor.forClass(ManageSubscriptionPlanUseCase.CreatePlanCommand.class);
        verify(plans).createPlan(c.capture());
        assertEquals("Pro", c.getValue().name());
        assertEquals(50, c.getValue().maxVehicles());
        assertEquals("KPI_REPORTS", c.getValue().technicalFeatures().get(0).key());

        client.post().uri("/api/v1/admin/super/plans").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\":\" \"}").exchange().expectStatus().isBadRequest();

        client.put().uri("/api/v1/admin/super/plans/{id}", plan).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isOk();
        verify(plans).updatePlan(eq(plan), any());
        client.delete().uri("/api/v1/admin/super/plans/{id}", plan).exchange().expectStatus().isNoContent();
        client.get().uri("/api/v1/admin/super/plans").exchange().expectStatus().isOk();
        client.get().uri("/api/v1/admin/super/plans/{id}/features", plan).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$[0].key").isEqualTo("TRIPS");
        client.put().uri("/api/v1/admin/super/plans/{id}/features", plan).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"features\":[{\"key\":\"TRIPS\",\"label\":\"Trips\",\"enabled\":false}]}")
                .exchange().expectStatus().isOk();
        verify(plans).replacePlanFeatures(plan, List.of(new ManageSubscriptionPlanUseCase.PlanFeatureCommand("TRIPS", "Trips", false)));
    }

    @Test
    void subscriptions_approveRejectAndListings() {
        UUID company = UUID.randomUUID();
        UUID plan = UUID.randomUUID();
        when(plans.approveSubscription(any())).thenReturn(Mono.empty());
        when(plans.rejectSubscription(any())).thenReturn(Mono.empty());
        when(plans.listPendingSubscriptions()).thenReturn(Flux.empty());
        when(plans.listSubscriptionHistory()).thenReturn(Flux.empty());
        when(plans.listActiveSubscriptions()).thenReturn(Flux.empty());
        when(checkout.isSimulation()).thenReturn(true);
        when(checkout.listAllOrders()).thenReturn(Flux.empty());

        client.patch().uri("/api/v1/admin/super/subscriptions/{id}/approve", company).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"planId\":\"" + plan + "\",\"billingCycle\":\"ANNUAL\"}").exchange().expectStatus().isOk();
        verify(plans).approveSubscription(new ManageSubscriptionPlanUseCase.ApproveSubscriptionCommand(company, me, plan, BillingCycle.ANNUAL));
        client.patch().uri("/api/v1/admin/super/subscriptions/{id}/approve", company).exchange().expectStatus().isOk();
        verify(plans).approveSubscription(new ManageSubscriptionPlanUseCase.ApproveSubscriptionCommand(company, me, null, null));

        client.patch().uri("/api/v1/admin/super/subscriptions/{id}/reject", company).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"incomplete\",\"subject\":\"KYC\"}").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.data.status").isEqualTo("REJECTED").jsonPath("$.data.id").isEqualTo(company.toString());
        verify(plans).rejectSubscription(new ManageSubscriptionPlanUseCase.RejectSubscriptionCommand(company, me, "incomplete", "KYC", null));

        client.get().uri("/api/v1/admin/super/subscriptions/pending").exchange().expectStatus().isOk();
        client.get().uri("/api/v1/admin/super/subscriptions/history").exchange().expectStatus().isOk();
        client.get().uri("/api/v1/admin/super/subscriptions/active").exchange().expectStatus().isOk();
        client.get().uri("/api/v1/admin/super/subscriptions/orders").exchange().expectStatus().isOk();
    }

    @Test
    void documents_verifyForwardsCallerToken() {
        UUID company = UUID.randomUUID();
        UUID doc = UUID.randomUUID();
        when(registration.listDocuments(company)).thenReturn(Flux.empty());
        when(registration.verifyDocument(eq(company), eq(doc), any())).thenReturn(Mono.empty());
        client.get().uri("/api/v1/admin/super/subscriptions/{id}/documents", company).exchange().expectStatus().isOk();
        client.post().uri("/api/v1/admin/super/subscriptions/{id}/documents/{d}/verify", company, doc).exchange().expectStatus().isOk();
        verify(registration).verifyDocument(company, doc, "token");
    }

    @Test
    void graceDays_readAndUpdate() {
        when(settings.getSubscriptionGraceDays()).thenReturn(Mono.just(7));
        when(settings.updateSubscriptionGraceDays(anyInt())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        client.get().uri("/api/v1/admin/super/settings/subscription-grace-days").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.graceDays").isEqualTo(7);
        client.put().uri("/api/v1/admin/super/settings/subscription-grace-days").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"graceDays\":10}").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.graceDays").isEqualTo(10);
    }
}
