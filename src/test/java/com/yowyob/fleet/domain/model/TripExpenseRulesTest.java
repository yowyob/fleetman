package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.TripExpenseException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TripExpenseRulesTest {

    static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 26, 12, 0);
    static final LocalDateTime DEPARTED = NOW.minusHours(6);

    static TripExpenseRules.TripWindow window(String status, LocalDateTime ended) {
        return new TripExpenseRules.TripWindow(status, DEPARTED, ended);
    }

    static String code(Throwable t) {
        return ((TripExpenseException) t).getBusinessCode();
    }

    @Test
    @DisplayName("Running, return-declared and recently completed trips accept expenses")
    void acceptedStatuses() {
        assertThat(TripExpenseRules.acceptsExpenses(window("DEPARTED", null), NOW)).isTrue();
        assertThat(TripExpenseRules.acceptsExpenses(window("ARRIVED", null), NOW)).isTrue();
        assertThat(TripExpenseRules.acceptsExpenses(window("RETURN_DECLARED", NOW.minusHours(80)), NOW)).isTrue();
        assertThat(TripExpenseRules.acceptsExpenses(window("COMPLETED", NOW.minusHours(47)), NOW)).isTrue();
    }

    @Test
    @DisplayName("Scheduled, cancelled, missed and old completed trips refuse expenses")
    void refusedStatuses() {
        assertThatThrownBy(() -> TripExpenseRules.assertAcceptsExpenses(window("SCHEDULED", null), NOW))
                .satisfies(e -> assertThat(code(e)).isEqualTo("TEX_702"));
        assertThatThrownBy(() -> TripExpenseRules.assertAcceptsExpenses(window("CANCELLED", null), NOW))
                .satisfies(e -> assertThat(code(e)).isEqualTo("TEX_703"));
        assertThatThrownBy(() -> TripExpenseRules.assertAcceptsExpenses(window("MISSED", null), NOW))
                .satisfies(e -> assertThat(code(e)).isEqualTo("TEX_703"));
        assertThatThrownBy(() -> TripExpenseRules.assertAcceptsExpenses(window("COMPLETED", NOW.minusHours(49)), NOW))
                .satisfies(e -> assertThat(code(e)).isEqualTo("TEX_704"));
        assertThatThrownBy(() -> TripExpenseRules.assertAcceptsExpenses(window("COMPLETED", null), NOW))
                .satisfies(e -> assertThat(code(e)).isEqualTo("TEX_704"));
        assertThatThrownBy(() -> TripExpenseRules.assertAcceptsExpenses(window(null, null), NOW))
                .satisfies(e -> assertThat(code(e)).isEqualTo("TEX_702"));
    }

    @Test
    @DisplayName("The expense date lies between the actual departure and the actual end + 48 h")
    void dateWindow() {
        TripExpenseRules.TripWindow running = window("DEPARTED", null);
        TripExpenseRules.assertDateInWindow(running, DEPARTED, NOW);
        TripExpenseRules.assertDateInWindow(running, NOW.plusMinutes(4), NOW);
        assertThatThrownBy(() -> TripExpenseRules.assertDateInWindow(running, DEPARTED.minusMinutes(1), NOW))
                .satisfies(e -> assertThat(code(e)).isEqualTo("TEX_705"));
        assertThatThrownBy(() -> TripExpenseRules.assertDateInWindow(running, NOW.plusHours(1), NOW))
                .satisfies(e -> assertThat(code(e)).isEqualTo("TEX_705"));

        TripExpenseRules.TripWindow declared = new TripExpenseRules.TripWindow("RETURN_DECLARED", NOW.minusHours(70), NOW.minusHours(60));
        TripExpenseRules.assertDateInWindow(declared, NOW.minusHours(13), NOW);
        assertThatThrownBy(() -> TripExpenseRules.assertDateInWindow(declared, NOW.minusHours(11), NOW))
                .satisfies(e -> assertThat(code(e)).isEqualTo("TEX_705"));
        assertThat(declared.declarableUntil()).isEqualTo(NOW.minusHours(12));
    }

    static Expense expense(Expense.ExpenseType type, String amount, Expense.ExpenseStatus status) {
        Expense e = new Expense(UUID.randomUUID(), type, new BigDecimal(amount), null, NOW, Expense.SourceType.MANUAL, null,
                UUID.randomUUID(), "LT 1", UUID.randomUUID(), UUID.randomUUID(), null, null, NOW);
        e.setStatus(status);
        return e;
    }

    @Test
    @DisplayName("Totals split approved, pending and rejected, overall and by type")
    void totals() {
        TripExpenseRules.Totals t = TripExpenseRules.totals(List.of(
                expense(Expense.ExpenseType.TOLL, "500", Expense.ExpenseStatus.APPROVED),
                expense(Expense.ExpenseType.TOLL, "500", Expense.ExpenseStatus.PENDING),
                expense(Expense.ExpenseType.MEAL, "3000", Expense.ExpenseStatus.REJECTED),
                expense(Expense.ExpenseType.FUEL, "20000", Expense.ExpenseStatus.APPROVED)));
        assertThat(t.overall().approved()).isEqualByComparingTo("20500");
        assertThat(t.overall().pending()).isEqualByComparingTo("500");
        assertThat(t.overall().rejected()).isEqualByComparingTo("3000");
        assertThat(t.overall().committed()).isEqualByComparingTo("21000");
        assertThat(t.overall().count()).isEqualTo(4);
        assertThat(t.byType()).containsOnlyKeys("FUEL", "TOLL", "MEAL");
        assertThat(t.byType().keySet()).containsExactly("FUEL", "TOLL", "MEAL");
        assertThat(t.byType().get("TOLL").approved()).isEqualByComparingTo("500");
        assertThat(t.byType().get("TOLL").pending()).isEqualByComparingTo("500");
        assertThat(t.byType().get("TOLL").count()).isEqualTo(2);
        assertThat(t.byType().get("MEAL").rejected()).isEqualByComparingTo("3000");
        assertThat(TripExpenseRules.totals(List.of()).overall().count()).isZero();
    }
}
