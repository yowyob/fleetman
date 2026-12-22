package com.yowyob.fleet.application.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AuthPhoneNormalizationTest {

    @ParameterizedTest(name = "{0} -> {1}")
    @DisplayName("Local and international Cameroonian numbers resolve to the stored +237 format")
    @CsvSource({
            "677000204, +237677000204",
            "677 00 02 04, +237677000204",
            "237677000204, +237677000204",
            "00237677000204, +237677000204",
            "+237677000204, +237677000204",
            "+33 6 12 34 56 78, +33612345678",
            "12345678, 12345678"
    })
    void normalizePhone(String input, String expected) {
        assertEquals(expected, AuthService.normalizePhone(input));
    }
}
