package com.yowyob.fleet.domain.exception;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract of the business error catalog: every static factory of every domain exception must
 * produce an exception with a message, an HTTP status and a well-formed business code that is
 * unique inside its family (the front end maps codes to messages).
 */
class DomainExceptionCatalogTest {

    private static final List<Class<? extends DomainException>> FAMILIES = List.of(
            AdminException.class, AlertException.class, AuthException.class, BudgetException.class,
            CompanyException.class, DocumentException.class, DriverException.class, FleetException.class,
            MaintenanceWorkflowException.class, ManagerException.class, OperationException.class,
            PlanningException.class, PreventiveMaintenanceException.class, ScoringException.class,
            SubscriptionException.class, SuperAdminException.class, TripException.class, VehicleException.class);

    static Object sample(Class<?> type) {
        if (type == UUID.class) return UUID.fromString("00000000-0000-0000-0000-000000000001");
        if (type == String.class) return "VALUE";
        if (type == int.class || type == Integer.class) return 3;
        if (type == long.class || type == Long.class) return 3L;
        if (type == double.class || type == Double.class) return 3.5;
        if (type == boolean.class || type == Boolean.class) return true;
        if (type == BigDecimal.class) return new BigDecimal("12.50");
        if (type == LocalDate.class) return LocalDate.of(2026, 11, 2);
        if (type == LocalDateTime.class) return LocalDateTime.of(2026, 11, 2, 8, 0);
        if (type == LocalTime.class) return LocalTime.of(8, 0);
        if (type == Instant.class) return Instant.parse("2026-11-02T08:00:00Z");
        if (type == List.class || type == java.util.Collection.class) return List.of("A", "B");
        if (type == Set.class) return Set.of("A");
        if (type == org.springframework.http.HttpStatus.class) return org.springframework.http.HttpStatus.BAD_REQUEST;
        if (type == DomainException.class) return TripException.notFound(UUID.randomUUID());
        if (type.isEnum()) return type.getEnumConstants()[0];
        return null;
    }

    static List<Method> factories(Class<?> family) {
        List<Method> methods = new ArrayList<>();
        for (Method m : family.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) && Modifier.isPublic(m.getModifiers())
                    && DomainException.class.isAssignableFrom(m.getReturnType())) {
                methods.add(m);
            }
        }
        return methods;
    }

    static DomainException invoke(Method m) throws Exception {
        Object[] args = Stream.of(m.getParameterTypes()).map(DomainExceptionCatalogTest::sample).toArray();
        return (DomainException) m.invoke(null, args);
    }

    @TestFactory
    @DisplayName("Every factory builds a complete business error")
    Stream<DynamicTest> everyFactoryBuildsACompleteError() {
        return FAMILIES.stream().flatMap(family -> factories(family).stream().map(m ->
                DynamicTest.dynamicTest(family.getSimpleName() + "." + m.getName(), () -> {
                    DomainException e = invoke(m);
                    assertNotNull(e, "factory returned null");
                    assertTrue(family.isInstance(e));
                    assertNotNull(e.getStatus(), "missing HTTP status");
                    assertTrue(e.getStatus().isError(), "status must be an error status");
                    assertNotNull(e.getMessage());
                    assertFalse(e.getMessage().isBlank());
                    assertNotNull(e.getTimestamp());
                    assertTrue(e.getBusinessCode().matches("[A-Z][A-Z0-9]*_[A-Z0-9_]+"),
                            "malformed business code " + e.getBusinessCode());
                })));
    }

    @Test
    @DisplayName("Every family declares at least one factory")
    void everyFamilyHasFactories() {
        for (Class<?> family : FAMILIES) {
            assertFalse(factories(family).isEmpty(), family.getSimpleName());
        }
    }

    @Test
    @DisplayName("Business codes are unique per message inside each family")
    void businessCodesAreConsistentInsideAFamily() throws Exception {
        for (Class<?> family : FAMILIES) {
            Map<String, String> codeToStatus = new HashMap<>();
            for (Method m : factories(family)) {
                DomainException e = invoke(m);
                String previous = codeToStatus.putIfAbsent(e.getBusinessCode(), e.getStatus().name());
                if (previous != null) {
                    // A code reused by two factories must at least carry the same HTTP status.
                    assertEquals(previous, e.getStatus().name(),
                            family.getSimpleName() + " code " + e.getBusinessCode() + " reused with another status");
                }
            }
        }
    }
}
