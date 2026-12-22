package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.Expense;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.ExpenseEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.ExpenseR2dbcRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExpensePersistenceAdapterTest {

    private final ExpenseR2dbcRepository repo = mock(ExpenseR2dbcRepository.class);
    private final ExpensePersistenceAdapter adapter = new ExpensePersistenceAdapter(repo);
    private final UUID vehicle = UUID.randomUUID();
    private final LocalDateTime now = LocalDateTime.of(2026, 11, 1, 10, 0);

    private Expense expense() {
        return new Expense(null, Expense.ExpenseType.FUEL, new BigDecimal("25000"), "Fuel", now,
                Expense.SourceType.AUTO, UUID.randomUUID(), vehicle, "LT-1", UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), "John Driver", null);
    }

    private ExpenseEntity entity(String type, String source, String status, String level) {
        ExpenseEntity e = new ExpenseEntity();
        e.setId(UUID.randomUUID());
        e.setExpenseType(type);
        e.setSourceType(source);
        e.setStatus(status);
        e.setApprovalLevel(level);
        e.setAmount(BigDecimal.ONE);
        e.setVehicleId(UUID.randomUUID());
        e.setManagerId(UUID.randomUUID());
        e.setFleetId(UUID.randomUUID());
        e.setReceiptUrl("/r.pdf");
        e.setReceiptName("r.pdf");
        e.setReceiptMime("application/pdf");
        return e;
    }

    @Test
    void save_newExpense_getsIdAndRoundTripsAllFields() {
        when(repo.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        Expense in = expense();
        in.setApprovalLevel(Expense.ApprovalLevel.ADMIN);
        in.setOverBudget(true);

        StepVerifier.create(adapter.save(in))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals(Expense.ExpenseType.FUEL, out.getExpenseType());
                    assertEquals(Expense.SourceType.AUTO, out.getSourceType());
                    assertEquals(new BigDecimal("25000"), out.getAmount());
                    assertEquals("LT-1", out.getVehicleRegistration());
                    assertEquals("John Driver", out.getDriverFullName());
                    assertEquals(Expense.ApprovalLevel.ADMIN, out.getApprovalLevel());
                    assertTrue(out.isOverBudget());
                })
                .verifyComplete();
        ArgumentCaptor<ExpenseEntity> c = ArgumentCaptor.forClass(ExpenseEntity.class);
        verify(repo).save(c.capture());
        assertTrue(c.getValue().isNew());
        assertEquals("FUEL", c.getValue().getExpenseType());
    }

    @Test
    void toDomain_unknownEnumValuesFallBackToSafeDefaults() {
        UUID id = UUID.randomUUID();
        when(repo.findById(id)).thenReturn(Mono.just(entity("TOLL_LEGACY", "IMPORTED", "WEIRD", null)));
        StepVerifier.create(adapter.findById(id))
                .assertNext(e -> {
                    assertEquals(Expense.ExpenseType.OTHER, e.getExpenseType());
                    assertEquals(Expense.SourceType.MANUAL, e.getSourceType());
                    assertEquals(Expense.ExpenseStatus.PENDING, e.getStatus());
                    assertEquals(Expense.ApprovalLevel.MANAGER, e.getApprovalLevel());
                    assertEquals("/r.pdf", e.getReceiptUrl());
                })
                .verifyComplete();
    }

    @Test
    void finders_mapEntitiesAndPassEnumNames() {
        UUID m = UUID.randomUUID();
        ExpenseEntity e = entity("MAINTENANCE", "MANUAL", "APPROVED", "ADMIN");
        when(repo.findAll()).thenReturn(Flux.just(e));
        when(repo.findAllByManagerId(m)).thenReturn(Flux.just(e));
        when(repo.findByFleetId(m)).thenReturn(Flux.just(e));
        when(repo.findByVehicleId(m)).thenReturn(Flux.just(e));
        when(repo.findByDriverId(m)).thenReturn(Flux.just(e));
        when(repo.findBySourceId(m)).thenReturn(Flux.just(e));
        when(repo.findByTypeAndManagerId("FUEL", m)).thenReturn(Flux.just(e));
        when(repo.findByStatusAndManagerId("APPROVED", m)).thenReturn(Flux.just(e));
        when(repo.findByDateRangeAndManagerId(now, now, m)).thenReturn(Flux.just(e));
        when(repo.findApprovedByVehicleAndDateRange(m, now, now)).thenReturn(Flux.just(e));
        when(repo.findApprovedByFleetAndDateRange(m, now, now)).thenReturn(Flux.just(e));

        for (Flux<Expense> f : java.util.List.of(adapter.findAll(), adapter.findAllByManagerId(m), adapter.findByFleetId(m),
                adapter.findByVehicleId(m), adapter.findByDriverId(m), adapter.findBySourceId(m),
                adapter.findByTypeAndManagerId(Expense.ExpenseType.FUEL, m),
                adapter.findByStatusAndManagerId(Expense.ExpenseStatus.APPROVED, m),
                adapter.findByDateRange(now, now, m), adapter.findApprovedByVehicleAndDateRange(m, now, now),
                adapter.findApprovedByFleetAndDateRange(m, now, now))) {
            StepVerifier.create(f)
                    .assertNext(x -> {
                        assertEquals(Expense.ExpenseStatus.APPROVED, x.getStatus());
                        assertEquals(Expense.ApprovalLevel.ADMIN, x.getApprovalLevel());
                    })
                    .verifyComplete();
        }
    }

    @Test
    void totalsAndExistence_delegateToRepository() {
        UUID id = UUID.randomUUID();
        when(repo.getTotalApprovedByVehicleId(id)).thenReturn(Mono.just(BigDecimal.ONE));
        when(repo.getTotalApprovedByFleetId(id)).thenReturn(Mono.just(BigDecimal.TEN));
        when(repo.getTotalApprovedByFleetAndMonth(id, now, now)).thenReturn(Mono.just(BigDecimal.ZERO));
        when(repo.getTotalApprovedByVehicleAndMonth(id, now, now)).thenReturn(Mono.just(BigDecimal.TWO));
        when(repo.existsById(id)).thenReturn(Mono.just(true));
        when(repo.deleteById(id)).thenReturn(Mono.empty());

        StepVerifier.create(adapter.getTotalApprovedByVehicleId(id)).expectNext(BigDecimal.ONE).verifyComplete();
        StepVerifier.create(adapter.getTotalApprovedByFleetId(id)).expectNext(BigDecimal.TEN).verifyComplete();
        StepVerifier.create(adapter.getTotalApprovedByFleetAndMonth(id, now, now)).expectNext(BigDecimal.ZERO).verifyComplete();
        StepVerifier.create(adapter.getTotalApprovedByVehicleAndMonth(id, now, now)).expectNext(BigDecimal.TWO).verifyComplete();
        StepVerifier.create(adapter.existsById(id)).expectNext(true).verifyComplete();
        StepVerifier.create(adapter.deleteById(id)).verifyComplete();
    }
}
