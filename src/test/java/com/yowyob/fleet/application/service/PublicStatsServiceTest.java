package com.yowyob.fleet.application.service;

import com.yowyob.fleet.testsupport.FakeDb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import static com.yowyob.fleet.testsupport.FakeDb.row;
import static org.assertj.core.api.Assertions.assertThat;

class PublicStatsServiceTest {

    @Test
    @DisplayName("Landing figures come from one query and are cached")
    void statsAreReadOnceAndCached() {
        FakeDb db = new FakeDb();
        db.on("AS vehicles", row("vehicles", 18L, "drivers", 50L, "trips", 481L, "km", new java.math.BigDecimal("198681")));
        PublicStatsService service = new PublicStatsService(db.client);
        StepVerifier.create(service.stats())
                .expectNext(new PublicStatsService.PublicStats(18, 50, 481, 198681))
                .verifyComplete();
        service.stats().block();
        assertThat(db.executed().stream().filter(e -> e.sql().contains("AS vehicles")).count()).isEqualTo(1);
    }
}
