package com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto;

import com.yowyob.fleet.domain.ports.out.ExternalKycPort.DocumentAnalysis;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.SubscriptionDocumentEntity;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Suggested KYC decision shown to the super admin when validating a company document. */
class KycDocumentVerificationResponseTest {

    private static SubscriptionDocumentEntity document(String type, String number) {
        SubscriptionDocumentEntity d = new SubscriptionDocumentEntity();
        d.setId(UUID.randomUUID());
        d.setDocType(type);
        d.setDocNumber(number);
        d.setFileOriginalName("doc.pdf");
        return d;
    }

    private static DocumentAnalysis analysis(String type, String number, boolean valid, String message,
                                             Double confidence, Boolean uncertain) {
        return new DocumentAnalysis(type, number, "CM", "ANN DOE", null, null, null, valid, message, confidence,
                uncertain, Map.of(), "raw");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(value = {
            "valid matching ID card | ID_CARD | 123 456 | ID_CARD | 123456 | true | NULL | 0.9 | false | ACCEPT",
            "ID card not recognized as ID | ID_CARD | 123 | PASSPORT | 123 | true | NULL | 0.9 | false | REJECT",
            "number mismatch | ID_CARD | 123 | ID_CARD | 999 | true | NULL | 0.9 | false | REVIEW",
            "no stored number | RCCM | NULL | RCCM | X1 | true | NULL | 0.95 | NULL | ACCEPT",
            "expired document | ID_CARD | 1 | ID_CARD | 1 | false | Document expiré | 0.9 | false | REJECT",
            "unknown type | ID_CARD | 1 | UNKNOWN | 1 | false | NULL | 0.9 | false | REJECT",
            "uncertain extraction | ID_CARD | 1 | ID_CARD | 1 | true | NULL | 0.9 | true | REJECT",
            "low confidence | ID_CARD | 1 | ID_CARD | 1 | true | NULL | 0.3 | false | REJECT",
            "missing confidence | ID_CARD | 1 | ID_CARD | 1 | true | NULL | NULL | false | REJECT",
            "medium confidence | ID_CARD | 1 | ID_CARD | 1 | true | Check photo | 0.55 | false | REVIEW",
            "invalid but readable | NIU | 1 | NIU | 1 | false | NULL | 0.7 | false | REVIEW"
    }, delimiter = '|', nullValues = "NULL")
    void suggestedDecision(String scenario, String declaredType, String storedNumber, String detectedType,
                           String extractedNumber, boolean valid, String message, Double confidence, Boolean uncertain,
                           String expected) {
        var response = KycDocumentVerificationResponse.from(document(declaredType, storedNumber),
                analysis(detectedType, extractedNumber, valid, message, confidence, uncertain));
        assertEquals(expected, response.suggestedDecision(), scenario + ": " + response.suggestedDecisionReason());
    }

    @Test
    void numberComparison_ignoresSpacesAndCase_andCopiesAnalysis() {
        var response = KycDocumentVerificationResponse.from(document("ID_CARD", " ab 12 "),
                analysis("ID_CARD", "AB12", true, null, 0.8, false));
        assertTrue(response.docNumberMatches());
        assertEquals("ANN DOE", response.holderName());
        assertEquals("doc.pdf", response.fileOriginalName());
        assertEquals(" ab 12 ", response.storedDocNumber());
        assertFalse(KycDocumentVerificationResponse.from(document("ID_CARD", "A"),
                analysis("ID_CARD", null, true, null, 0.8, false)).docNumberMatches());
    }
}
