package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.domain.exception.AuthException;
import com.yowyob.fleet.infrastructure.adapters.outbound.kernel.exception.KernelException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.MethodParameter;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;

import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void domainException_keepsStatusDetailAndBusinessCode() {
        ProblemDetail p = handler.handleDomainException(AuthException.tokenExpired());
        assertEquals(401, p.getStatus());
        assertEquals("Business Error", p.getTitle());
        assertEquals("AUTH_005", p.getProperties().get("code"));
        assertNotNull(p.getProperties().get("timestamp"));
        assertTrue(p.getDetail().contains("session"));
    }

    @Test
    void accessDenied_maps403WithStableType() {
        ProblemDetail p = handler.handleAccessDenied(new AccessDeniedException("nope"));
        assertEquals(403, p.getStatus());
        assertEquals("Access Denied", p.getTitle());
        assertEquals(URI.create("https://traensys.com/errors/forbidden"), p.getType());
    }

    record Sample(@jakarta.validation.constraints.NotBlank String companyName,
                  @jakarta.validation.constraints.NotBlank(message = "Le nom est obligatoire.") String lastName) {}

    @Test
    void validationException_namesTheFieldOnlyForGenericMessages() throws Exception {
        Sample sample = new Sample("", "");
        BeanPropertyBindingResult result = new BeanPropertyBindingResult(sample, "req");
        try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            new org.springframework.validation.beanvalidation.SpringValidatorAdapter(factory.getValidator()).validate(sample, result);
        }
        MethodParameter param = new MethodParameter(Object.class.getMethod("equals", Object.class), 0);
        ProblemDetail p = handler.handleValidationException(new WebExchangeBindException(param, result));
        assertTrue(p.getDetail().contains("Champ « companyName » : "), p.getDetail());
        assertTrue(p.getDetail().contains("Le nom est obligatoire."), p.getDetail());
        assertFalse(p.getDetail().contains("« lastName »"), p.getDetail());
    }

    @Test
    void validationException_joinsFieldErrors() throws Exception {
        BeanPropertyBindingResult result = new BeanPropertyBindingResult(new Object(), "req");
        result.addError(new FieldError("req", "name", "must not be blank"));
        result.addError(new FieldError("req", "size", "must be positive"));
        MethodParameter param = new MethodParameter(Object.class.getMethod("equals", Object.class), 0);
        ProblemDetail p = handler.handleValidationException(new WebExchangeBindException(param, result));
        assertEquals(400, p.getStatus());
        assertEquals("Validation Failed", p.getTitle());
        // Users read the detail: messages only; field names are kept apart for clients.
        assertEquals("must not be blank. must be positive.", p.getDetail());
        assertEquals(java.util.Map.of("name", "must not be blank", "size", "must be positive"), p.getProperties().get("fields"));
    }

    @Test
    void serverWebInput_maps400WithoutPaginationHintWhenNotAQueryParameter() {
        ProblemDetail p = handler.handleServerWebInputException(new ServerWebInputException("bad page"));
        assertEquals(400, p.getStatus());
        assertTrue(p.getDetail().endsWith("bad page"));
        assertTrue(p.getProperties() == null || p.getProperties().get("hint") == null);
    }

    @Test
    void illegalArgument_maps400() {
        ProblemDetail p = handler.handleIllegalArgument(new IllegalArgumentException("not a uuid"));
        assertEquals(400, p.getStatus());
        assertTrue(p.getDetail().contains("not a uuid"));
    }

    @Test
    void dataIntegrityViolation_maps400WithoutLeakingSql() {
        ProblemDetail p = handler.handleDbViolation(new DataIntegrityViolationException("duplicate key users_email_key"));
        assertEquals(400, p.getStatus());
        assertTrue(!p.getDetail().contains("users_email_key"));
    }

    @ParameterizedTest
    @CsvSource({
            "TENANT_REQUEST_QUOTA_EXCEEDED,429",
            "ORGANIZATION_SERVICE_QUOTA_EXCEEDED,429",
            "ORGANIZATION_SERVICE_NOT_SUBSCRIBED,403",
            "CLIENT_APPLICATION_SERVICE_NOT_ALLOWED,403",
            "ORGANIZATION_CONTEXT_REQUIRED,400",
            "KERNEL_ERROR,502"
    })
    void kernelException_mapsCodeToStatus(String code, int status) {
        ProblemDetail p = handler.handleKernelException(KernelException.of(code, "boom"));
        assertEquals(status, p.getStatus());
        assertEquals(code, p.getProperties().get("kernelCode"));
        assertEquals("boom", p.getDetail());
    }

    @Test
    void webClientRequestException_maps503() {
        WebClientRequestException ex = new WebClientRequestException(new java.io.IOException("refused"),
                HttpMethod.GET, URI.create("http://kernel"), new HttpHeaders());
        assertEquals(503, handler.handleWebClientRequestException(ex).getStatus());
    }

    @Test
    void webClientResponseException_maps502WithRemoteDetails() {
        WebClientResponseException ex = WebClientResponseException.create(404, "Not Found", new HttpHeaders(),
                "{\"error\":\"missing\"}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        ProblemDetail p = handler.handleWebClientException(ex);
        assertEquals(502, p.getStatus());
        assertEquals(404, p.getProperties().get("remoteStatus"));
        assertEquals("{\"error\":\"missing\"}", p.getProperties().get("remoteDetails"));
    }

    @Test
    void unexpectedException_maps500WithGenericMessage() {
        ProblemDetail p = handler.handleGeneralException(new IllegalStateException("secret internals"));
        assertEquals(500, p.getStatus());
        assertTrue(!p.getDetail().contains("secret"));
    }

    @Test
    void responseStatusException_keepsStatusAndReason() {
        ProblemDetail p = handler.handleResponseStatusException(new ResponseStatusException(HttpStatus.CONFLICT, "dup"));
        assertEquals(409, p.getStatus());
        assertEquals("dup", p.getDetail());
        assertEquals("Protocol Error", p.getTitle());
    }
}
