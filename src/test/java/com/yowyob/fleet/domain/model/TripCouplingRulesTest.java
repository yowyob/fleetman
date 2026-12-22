package com.yowyob.fleet.domain.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TripCouplingRulesTest {

    @Test
    @DisplayName("Only trucks and road tractors tow; a trailer is recognised whatever the case")
    void towing() {
        assertThat(TripCouplingRules.canTow("TRUCK")).isTrue();
        assertThat(TripCouplingRules.canTow("tractor")).isTrue();
        assertThat(TripCouplingRules.canTow("CAR")).isFalse();
        assertThat(TripCouplingRules.canTow("PICKUP")).isTrue();
        assertThat(TripCouplingRules.canTow("BUS")).isFalse();
        assertThat(TripCouplingRules.canTow(null)).isFalse();
        assertThat(TripCouplingRules.isTrailer(" trailer ")).isTrue();
        assertThat(TripCouplingRules.isTrailer("TRUCK")).isFalse();
    }

    @Test
    @DisplayName("Towing with a trailer needs licence category E")
    void licence() {
        assertThat(DrivingLicenseRules.defaultCategoryFor("TRAILER")).isEqualTo("E");
        assertThat(DrivingLicenseRules.covers("C, E", "E")).isTrue();
        assertThat(DrivingLicenseRules.covers("B,C", "E")).isFalse();
    }

    @Test
    @DisplayName("A pickup tows only a light trailer; trucks and tractors tow both kinds")
    void lightTrailer() {
        assertThat(TripCouplingRules.isTrailer("LIGHT_TRAILER")).isTrue();
        assertThat(TripCouplingRules.canTow("PICKUP", "LIGHT_TRAILER")).isTrue();
        assertThat(TripCouplingRules.canTow("PICKUP", "TRAILER")).isFalse();
        assertThat(TripCouplingRules.canTow("TRUCK", "LIGHT_TRAILER")).isTrue();
        assertThat(TripCouplingRules.canTow("TRACTOR", "TRAILER")).isTrue();
        assertThat(TripCouplingRules.canTow("CAR", "LIGHT_TRAILER")).isFalse();
        assertThat(TripCouplingRules.canTow("TRUCK", "TRUCK")).isFalse();
        assertThat(DrivingLicenseRules.defaultCategoryFor("LIGHT_TRAILER")).isEqualTo("B");
    }
}
