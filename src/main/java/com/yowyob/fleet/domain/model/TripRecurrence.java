package com.yowyob.fleet.domain.model;

import com.yowyob.fleet.domain.exception.TripRepeatException;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Dates d'une répétition de trajet : une liste explicite, ou une règle (chaque jour, jours ouvrés,
 * jours de la semaine choisis) entre deux dates. Au plus {@value #MAX_OCCURRENCES} occurrences sur
 * {@value #MAX_SPAN_DAYS} jours (de la première à la dernière date).
 */
public final class TripRecurrence {

    public static final int MAX_OCCURRENCES = 31;
    public static final int MAX_SPAN_DAYS = 92;

    public enum Rule { DAILY, WEEKDAYS, DAYS_OF_WEEK }

    private TripRecurrence() {
    }

    /**
     * @param dates     dates explicites (exclusif avec {@code rule})
     * @param rule      règle de répétition
     * @param daysOfWeek jours retenus pour {@link Rule#DAYS_OF_WEEK}
     * @param from      première date possible de la règle
     * @param until     dernière date possible de la règle (obligatoire avec une règle)
     */
    public static List<LocalDate> expand(List<LocalDate> dates, Rule rule, Set<DayOfWeek> daysOfWeek,
                                         LocalDate from, LocalDate until) {
        boolean hasDates = dates != null && !dates.isEmpty();
        if (hasDates == (rule != null)) {
            throw TripRepeatException.invalidRequest("Indiquez soit une liste de dates, soit une règle de répétition.");
        }
        TreeSet<LocalDate> result = new TreeSet<>();
        if (hasDates) {
            for (LocalDate d : dates) {
                if (d == null) throw TripRepeatException.invalidRequest("Une des dates est vide.");
                result.add(d);
            }
        } else {
            if (from == null || until == null) {
                throw TripRepeatException.invalidRequest("Une règle de répétition exige une date de début et une date de fin.");
            }
            if (until.isBefore(from)) {
                throw TripRepeatException.invalidRequest("La date de fin doit suivre la date de début.");
            }
            if (ChronoUnit.DAYS.between(from, until) > MAX_SPAN_DAYS) {
                throw TripRepeatException.spanTooLong(MAX_SPAN_DAYS);
            }
            Set<DayOfWeek> days = switch (rule) {
                case DAILY -> EnumSet.allOf(DayOfWeek.class);
                case WEEKDAYS -> EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY);
                case DAYS_OF_WEEK -> {
                    if (daysOfWeek == null || daysOfWeek.isEmpty()) {
                        throw TripRepeatException.invalidRequest("Choisissez au moins un jour de la semaine.");
                    }
                    yield EnumSet.copyOf(daysOfWeek);
                }
            };
            for (LocalDate d = from; !d.isAfter(until); d = d.plusDays(1)) {
                if (days.contains(d.getDayOfWeek())) result.add(d);
                if (result.size() > MAX_OCCURRENCES) break;
            }
        }
        if (result.isEmpty()) {
            throw TripRepeatException.invalidRequest("Aucune date ne correspond à cette règle.");
        }
        if (result.size() > MAX_OCCURRENCES) {
            throw TripRepeatException.tooManyOccurrences(MAX_OCCURRENCES);
        }
        if (ChronoUnit.DAYS.between(result.first(), result.last()) > MAX_SPAN_DAYS) {
            throw TripRepeatException.spanTooLong(MAX_SPAN_DAYS);
        }
        return new ArrayList<>(result);
    }
}
