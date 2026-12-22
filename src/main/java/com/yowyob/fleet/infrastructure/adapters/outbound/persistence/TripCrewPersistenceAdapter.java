package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.TripCrewMember;
import com.yowyob.fleet.domain.ports.out.TripCrewPersistencePort;
import io.r2dbc.spi.Readable;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Équipage des trajets : table {@code fleet.trip_crew} (migration 084), requêtes SQL directes. */
@Component
@RequiredArgsConstructor
public class TripCrewPersistenceAdapter implements TripCrewPersistencePort {

    private static final String COLUMNS = "c.id, c.trip_id, c.role, c.driver_id, c.full_name, c.phone, c.added_by, "
            + "c.created_at, c.removed_at, c.removed_by, c.removal_reason";

    private final DatabaseClient db;

    @Override
    public Flux<TripCrewMember> findActiveByTrip(UUID tripId) {
        return db.sql("SELECT " + COLUMNS + " FROM fleet.trip_crew c WHERE c.trip_id = :trip AND c.removed_at IS NULL "
                        + "ORDER BY c.created_at, c.id")
                .bind("trip", tripId)
                .map(TripCrewPersistenceAdapter::map)
                .all();
    }

    @Override
    public Flux<TripCrewMember> findAllByTrip(UUID tripId) {
        return db.sql("SELECT " + COLUMNS + " FROM fleet.trip_crew c WHERE c.trip_id = :trip ORDER BY c.created_at, c.id")
                .bind("trip", tripId)
                .map(TripCrewPersistenceAdapter::map)
                .all();
    }

    @Override
    public Flux<TripCrewMember> findActiveByTrips(Collection<UUID> tripIds) {
        if (tripIds == null || tripIds.isEmpty()) return Flux.empty();
        return db.sql("SELECT " + COLUMNS + " FROM fleet.trip_crew c WHERE c.trip_id IN (:trips) AND c.removed_at IS NULL "
                        + "ORDER BY c.trip_id, c.created_at, c.id")
                .bind("trips", List.copyOf(tripIds))
                .map(TripCrewPersistenceAdapter::map)
                .all();
    }

    @Override
    public Flux<TripCrewMember> findActiveByDriver(UUID driverId) {
        return db.sql("SELECT " + COLUMNS + " FROM fleet.trip_crew c JOIN fleet.trips t ON t.id = c.trip_id "
                        + "WHERE c.driver_id = :driver AND c.removed_at IS NULL AND t.deleted_at IS NULL "
                        + "ORDER BY t.start_date DESC NULLS LAST, t.start_time DESC NULLS LAST")
                .bind("driver", driverId)
                .map(TripCrewPersistenceAdapter::map)
                .all();
    }

    @Override
    public Mono<TripCrewMember> insert(TripCrewMember m) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        INSERT INTO fleet.trip_crew (id, trip_id, role, driver_id, full_name, phone, added_by, created_at, tenant_id)
                        SELECT :id, t.id, :role, :driver, :name, :phone, :addedBy, :at, t.tenant_id
                        FROM fleet.trips t WHERE t.id = :trip
                        """)
                .bind("id", m.id())
                .bind("trip", m.tripId())
                .bind("role", m.role())
                .bind("name", m.fullName())
                .bind("at", m.createdAt());
        spec = m.driverId() != null ? spec.bind("driver", m.driverId()) : spec.bindNull("driver", UUID.class);
        spec = m.phone() != null ? spec.bind("phone", m.phone()) : spec.bindNull("phone", String.class);
        spec = m.addedBy() != null ? spec.bind("addedBy", m.addedBy()) : spec.bindNull("addedBy", UUID.class);
        return spec.fetch().rowsUpdated().thenReturn(m);
    }

    @Override
    public Mono<Boolean> markRemoved(UUID tripId, UUID memberId, UUID removedBy, String reason, LocalDateTime at) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                        UPDATE fleet.trip_crew SET removed_at = :at, removed_by = :by, removal_reason = :reason
                        WHERE id = :id AND trip_id = :trip AND removed_at IS NULL
                        """)
                .bind("at", at)
                .bind("id", memberId)
                .bind("trip", tripId);
        spec = removedBy != null ? spec.bind("by", removedBy) : spec.bindNull("by", UUID.class);
        spec = reason != null ? spec.bind("reason", reason) : spec.bindNull("reason", String.class);
        return spec.fetch().rowsUpdated().map(n -> n > 0);
    }

    @Override
    public Mono<Integer> seatCount(UUID vehicleId) {
        if (vehicleId == null) return Mono.empty();
        return db.sql("SELECT total_seat_number AS seats FROM fleet.vehicles WHERE id = :id AND total_seat_number IS NOT NULL")
                .bind("id", vehicleId)
                .map((row, meta) -> ((Number) row.get("seats")).intValue())
                .one();
    }

    @Override
    public Mono<Integer> passengerCount(UUID tripId) {
        return db.sql("SELECT COALESCE(SUM(COALESCE(departure_quantity, quantity)), 0) AS n FROM fleet.trip_details "
                        + "WHERE trip_id = :trip AND item_type = 'PASSENGER'")
                .bind("trip", tripId)
                .map((row, meta) -> ((Number) row.get("n")).intValue())
                .one()
                .defaultIfEmpty(0);
    }

    @Override
    public Mono<Identity> identity(UUID userId) {
        if (userId == null) return Mono.empty();
        return db.sql("SELECT first_name, last_name, phone FROM fleet.users WHERE id = :id")
                .bind("id", userId)
                .map((row, meta) -> {
                    String first = row.get("first_name", String.class);
                    String last = row.get("last_name", String.class);
                    String name = ((first != null ? first : "") + " " + (last != null ? last : "")).trim();
                    return new Identity(name.isEmpty() ? "Chauffeur" : name, row.get("phone", String.class));
                })
                .one();
    }

    @Override
    public Mono<Boolean> isActiveMember(UUID tripId, UUID driverId, boolean coDriverOnly) {
        if (tripId == null || driverId == null) return Mono.just(false);
        return db.sql("SELECT EXISTS (SELECT 1 FROM fleet.trip_crew WHERE trip_id = :trip AND driver_id = :driver "
                        + "AND removed_at IS NULL" + (coDriverOnly ? " AND role = 'CO_DRIVER'" : "") + ") AS member")
                .bind("trip", tripId)
                .bind("driver", driverId)
                .map((row, meta) -> Boolean.TRUE.equals(row.get("member", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    private static TripCrewMember map(Readable row) {
        return new TripCrewMember(
                row.get("id", UUID.class),
                row.get("trip_id", UUID.class),
                row.get("role", String.class),
                row.get("driver_id", UUID.class),
                row.get("full_name", String.class),
                row.get("phone", String.class),
                row.get("added_by", UUID.class),
                row.get("created_at", LocalDateTime.class),
                row.get("removed_at", LocalDateTime.class),
                row.get("removed_by", UUID.class),
                row.get("removal_reason", String.class));
    }
}
