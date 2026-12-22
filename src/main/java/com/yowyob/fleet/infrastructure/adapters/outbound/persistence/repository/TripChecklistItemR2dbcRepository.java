package com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository;

import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripChecklistItemEntity;
import org.springframework.data.r2dbc.repository.Modifying;
import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

public interface TripChecklistItemR2dbcRepository extends ReactiveCrudRepository<TripChecklistItemEntity, UUID> {

    Flux<TripChecklistItemEntity> findAllByChecklistIdOrderBySortOrder(UUID checklistId);

    @Modifying
    @Query("DELETE FROM fleet.trip_checklist_items WHERE checklist_id = :checklistId")
    Mono<Integer> deleteAllByChecklistId(UUID checklistId);
}
