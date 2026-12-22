package com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository;

import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.TripChecklistEntity;
import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.UUID;

public interface TripChecklistR2dbcRepository extends ReactiveCrudRepository<TripChecklistEntity, UUID> {

    Mono<TripChecklistEntity> findByTripId(UUID tripId);

    Flux<TripChecklistEntity> findAllByTripIdIn(Collection<UUID> tripIds);
}
