package com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto;

import com.yowyob.fleet.domain.model.Driver;
import com.yowyob.fleet.domain.model.DriverAbsence;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.SubscriptionDocumentEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.UserLocalEntity;
import com.yowyob.fleet.infrastructure.config.OpenApiConfig;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.tags.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResponseFactoriesTest {

    private final UUID driverId = UUID.randomUUID();

    private Driver driver(String photo) {
        return new Driver(driverId, UUID.randomUUID(), "LIC-9", "ACTIVE", null, photo, null);
    }

    @Test
    void driverResponse_mergesDriverAndUserData() {
        UserLocalEntity u = UserLocalEntity.builder().id(driverId).firstName("Ann").lastName("Doe").email("a@x")
                .username("ann").photoUrl("/u.png").isActive(true).build();
        DriverResponse r = DriverResponse.from(driver(null), u, "+237", true, "North", "LT-1");
        assertEquals("Ann", r.firstName());
        assertEquals("/u.png", r.photoUrl());
        assertTrue(r.onActiveTrip());
        assertEquals("North", r.fleetName());
        assertEquals("Ann Doe", r.fullName());

        DriverResponse noUser = DriverResponse.from(driver("/d.png"), null);
        assertEquals("/d.png", noUser.photoUrl());
        assertNull(noUser.email());
        assertEquals("LIC-9", noUser.fullName());
        assertEquals("+1", DriverResponse.from(driver(null), null, "+1").phone());
        assertFalse(DriverResponse.from(driver(null), null, null, false).onActiveTrip());
    }

    @Test
    void driverResponse_withEmploymentComputesTodayStatusAndNextAbsence() {
        LocalDate today = LocalDate.now();
        DriverAbsence current = new DriverAbsence(UUID.randomUUID(), driverId, DriverAbsence.SICK_LEAVE, today.minusDays(1),
                today.plusDays(1), "flu", null, Instant.now(), null);
        DriverAbsence next = new DriverAbsence(UUID.randomUUID(), driverId, DriverAbsence.LEAVE, today.plusDays(10),
                today.plusDays(20), null, null, Instant.now(), null);
        DriverAbsence cancelled = new DriverAbsence(UUID.randomUUID(), driverId, DriverAbsence.LEAVE, today.plusDays(2),
                today.plusDays(3), null, null, Instant.now(), Instant.now());
        DriverResponse r = DriverResponse.from(driver(null), null)
                .withEmployment(LocalDate.of(2020, 1, 1), null, null, List.of(current, next, cancelled));
        assertEquals(current, r.currentAbsence());
        assertEquals(next, r.nextAbsence());
        assertEquals("ACTIVE", r.contractStatus());
        assertEquals(DriverAbsence.effectiveStatus("ACTIVE", List.of(current), today), r.status());

        DriverResponse left = DriverResponse.from(new Driver(driverId, null, "L", "LEFT", null, null, null), null)
                .withEmployment(null, today, "moved", List.of());
        assertEquals("LEFT", left.status());
        assertEquals("moved", left.leftReason());
    }

    @Test
    void subscriptionDocumentResponse_copiesEntity() {
        SubscriptionDocumentEntity e = new SubscriptionDocumentEntity();
        e.setId(UUID.randomUUID());
        e.setDocType("RCCM");
        e.setExpiryDate(LocalDate.of(2027, 1, 1));
        SubscriptionDocumentResponse r = SubscriptionDocumentResponse.from(e);
        assertEquals(e.getId(), r.id());
        assertEquals("RCCM", r.docType());
        assertEquals(LocalDate.of(2027, 1, 1), r.expiryDate());
    }

    @Test
    void openApi_declaresBearerSchemeAndSortsTags() {
        OpenApiConfig config = new OpenApiConfig();
        ReflectionTestUtils.setField(config, "serverUrl", "https://api.test");
        OpenAPI api = config.customOpenAPI();
        assertEquals("bearer", api.getComponents().getSecuritySchemes().get("bearerAuth").getScheme());
        assertEquals("https://api.test", api.getServers().get(0).getUrl());

        OpenAPI withTags = new OpenAPI();
        List<Tag> tags = new ArrayList<>(List.of(new Tag().name("zz-unknown"), new Tag().name(OpenApiConfig.TAG_AUTH),
                new Tag().name(OpenApiConfig.TAG_MONITORING)));
        withTags.setTags(tags);
        config.sortTagsAlphabetically().customise(withTags);
        assertEquals(OpenApiConfig.TAG_MONITORING, withTags.getTags().get(0).getName());
        assertEquals("zz-unknown", withTags.getTags().get(2).getName());
        config.sortTagsAlphabetically().customise(new OpenAPI());
    }
}
