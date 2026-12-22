package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.TripExpenseException;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Règles des frais rattachés au trajet (domaine pur) :
 * <ul>
 *   <li>trajet DEPARTED, ARRIVED, RETURN_DECLARED, ou COMPLETED depuis moins de 48 h ;
 *       jamais SCHEDULED, CANCELLED, MISSED ;</li>
 *   <li>date du frais entre le départ réel et la fin réelle + 48 h (maintenant si le trajet roule).</li>
 * </ul>
 * Les statuts sont lus comme des chaînes : RETURN_DECLARED (clôture en deux temps) est accepté
 * sans dépendre de l'énumération du trajet.
 */
public final class TripExpenseRules {

    /** Délai de déclaration après la fin réelle du trajet. */
    public static final Duration GRACE = Duration.ofHours(48);
    /** Tolérance d'horloge entre l'appareil et le serveur. */
    public static final Duration CLOCK_SKEW = Duration.ofMinutes(5);

    public static final Set<String> RUNNING = Set.of("DEPARTED", "ARRIVED");
    public static final Set<String> FINISHED = Set.of("RETURN_DECLARED", "COMPLETED");

    private TripExpenseRules() {
    }

    /**
     * Fenêtre d'un trajet : départ réel (ou prévu à défaut) et fin réelle (null tant qu'il roule).
     */
    public record TripWindow(String status, LocalDateTime departedAt, LocalDateTime endedAt) {

        /** Fin de la période de déclaration : fin réelle + 48 h ; null tant que le trajet roule. */
        public LocalDateTime declarableUntil() {
            return endedAt == null ? null : endedAt.plus(GRACE);
        }
    }

    /** Le trajet accepte-t-il encore un frais à l'instant {@code now} ? Lève l'erreur métier sinon. */
    public static void assertAcceptsExpenses(TripWindow w, LocalDateTime now) {
        String status = w.status();
        if ("CANCELLED".equals(status) || "MISSED".equals(status)) {
            throw TripExpenseException.tripClosedStatus(status);
        }
        if (status == null || (!RUNNING.contains(status) && !FINISHED.contains(status))) {
            throw TripExpenseException.tripNotStarted();
        }
        if ("COMPLETED".equals(status)) {
            LocalDateTime until = w.declarableUntil() != null ? w.declarableUntil()
                    : (w.departedAt() != null ? w.departedAt().plus(GRACE) : now);
            if (w.endedAt() == null || now.isAfter(until)) {
                throw TripExpenseException.declarationPeriodOver(until);
            }
        }
    }

    public static boolean acceptsExpenses(TripWindow w, LocalDateTime now) {
        try {
            assertAcceptsExpenses(w, now);
            return true;
        } catch (TripExpenseException e) {
            return false;
        }
    }

    /** La date du frais tombe-t-elle entre le départ réel et la fin réelle + 48 h ? */
    public static void assertDateInWindow(TripWindow w, LocalDateTime date, LocalDateTime now) {
        LocalDateTime from = w.departedAt();
        LocalDateTime limit = now.plus(CLOCK_SKEW);
        LocalDateTime to = w.endedAt() != null && w.declarableUntil().isBefore(limit) ? w.declarableUntil() : limit;
        if ((from != null && date.isBefore(from)) || date.isAfter(to)) {
            throw TripExpenseException.dateOutsideTrip(from != null ? from : date,
                    to.isBefore(now) ? to : now);
        }
    }

    // ── Totaux ───────────────────────────────────────────────────────────────

    /** Montants d'un groupe de frais, par statut. Le total « engagé » = approuvé + en attente. */
    public record Bucket(BigDecimal approved, BigDecimal pending, BigDecimal rejected, int count) {
        static Bucket empty() {
            return new Bucket(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0);
        }

        Bucket add(Expense e) {
            BigDecimal a = e.getAmount();
            return switch (e.getStatus()) {
                case APPROVED -> new Bucket(approved.add(a), pending, rejected, count + 1);
                case PENDING -> new Bucket(approved, pending.add(a), rejected, count + 1);
                case REJECTED -> new Bucket(approved, pending, rejected.add(a), count + 1);
            };
        }

        public BigDecimal committed() {
            return approved.add(pending);
        }
    }

    public record Totals(Bucket overall, Map<String, Bucket> byType) {
    }

    /** Totaux par statut et par type (dans l'ordre des types), les rejetés étant comptés à part. */
    public static Totals totals(List<Expense> expenses) {
        Map<String, Bucket> byType = new LinkedHashMap<>();
        Bucket overall = Bucket.empty();
        List<Expense> sorted = new ArrayList<>(expenses);
        sorted.sort((a, b) -> a.getExpenseType().compareTo(b.getExpenseType()));
        for (Expense e : sorted) {
            overall = overall.add(e);
            byType.merge(e.getExpenseType().name(), Bucket.empty().add(e), TripExpenseRules::merge);
        }
        return new Totals(overall, byType);
    }

    private static Bucket merge(Bucket x, Bucket y) {
        return new Bucket(x.approved().add(y.approved()), x.pending().add(y.pending()),
                x.rejected().add(y.rejected()), x.count() + y.count());
    }
}
