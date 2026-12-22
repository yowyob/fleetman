package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import tools.jackson.databind.ObjectMapper;
import com.yowyob.fleet.domain.exception.DocumentException;
import com.yowyob.fleet.infrastructure.adapters.outbound.kernel.exception.KernelException;
import com.yowyob.fleet.infrastructure.config.KernelTokenHolder;
import com.yowyob.fleet.infrastructure.support.PassThroughCircuitBreaker;
import com.yowyob.fleet.infrastructure.support.StubExchange;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KernelFileAdapterTest {

    private final StubExchange http = new StubExchange();
    private final KernelTokenHolder tokens = mock(KernelTokenHolder.class);
    private final UUID org = UUID.randomUUID();
    private final UUID fileId = UUID.randomUUID();
    private final KernelFileAdapter adapter = new KernelFileAdapter(http.webClient(), tokens,
            PassThroughCircuitBreaker.kernelCallSupport(), new ObjectMapper(), "tenant-1", org);

    private FilePart part(String name) {
        FilePart p = mock(FilePart.class);
        when(p.filename()).thenReturn(name);
        when(p.content()).thenReturn(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap("%PDF".getBytes())));
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_PDF);
        when(p.headers()).thenReturn(h);
        return p;
    }

    private String ok() {
        return "{\"success\":true,\"data\":{\"id\":\"" + fileId + "\",\"fileName\":\"permit.pdf\",\"contentType\":\"application/pdf\",\"size\":4}}";
    }

    @Test
    void upload_sendsTenantHeadersAndMapsResponse() {
        http.on("POST /api/files", HttpStatus.OK, ok());
        StepVerifier.create(adapter.upload(part("permit.PDF"), "LICENSE", "user-token"))
                .assertNext(r -> {
                    assertEquals(fileId, r.kernelFileId());
                    assertEquals("/api/v1/files/" + fileId, r.fileUrl());
                    assertEquals("permit.pdf", r.originalName());
                    assertEquals(4, r.sizeBytes());
                })
                .verifyComplete();
        var req = http.last();
        assertEquals("Bearer user-token", req.headers().getFirst("Authorization"));
        assertEquals("tenant-1", req.headers().getFirst("X-Tenant-Id"));
        assertEquals(org.toString(), req.headers().getFirst("X-Organization-Id"));
        assertTrue(req.url().getQuery().contains("documentType=LICENSE"));
        assertTrue(adapter.isKernelMode());
    }

    @Test
    void upload_rejectsDisallowedExtensionsBeforeAnyCall() {
        assertThrows(DocumentException.class, () -> adapter.upload(part("script.exe"), "X", "t"));
        assertThrows(DocumentException.class, () -> adapter.upload(part("noext"), "X", "t"));
        assertThrows(DocumentException.class, () -> adapter.upload(part(" "), "X", "t"));
        assertTrue(http.requests.isEmpty());
    }

    @Test
    void upload_kernelFailureMapsToUnavailableKernelError() {
        http.on("POST /api/files", HttpStatus.OK, "{\"success\":false,\"message\":\"quota\"}");
        StepVerifier.create(adapter.upload(part("a.png"), "X", "t"))
                .expectErrorSatisfies(e -> assertEquals("FILE_UPLOAD_UNAVAILABLE", ((KernelException) e).getKernelCode()))
                .verify();
        http.on("POST /api/files", HttpStatus.INTERNAL_SERVER_ERROR, "{}");
        StepVerifier.create(adapter.upload(part("a.png"), "X", "t")).expectError(KernelException.class).verify();
    }

    @Test
    void download_combinesBytesAndMetadata_usingSystemTokenWhenNoUserToken() {
        when(tokens.getValidAccessToken()).thenReturn(Mono.just("system"));
        http.on("GET /metadata", HttpStatus.OK, ok())
            .onBytes("GET /api/files/" + fileId, MediaType.APPLICATION_OCTET_STREAM, new byte[]{1, 2, 3});
        StepVerifier.create(adapter.download(fileId, null))
                .assertNext(r -> {
                    assertArrayEquals(new byte[]{1, 2, 3}, r.content());
                    assertEquals("application/pdf", r.contentType());
                    assertEquals("permit.pdf", r.fileName());
                })
                .verifyComplete();
        assertTrue(http.requests.stream().allMatch(r -> "Bearer system".equals(r.headers().getFirst("Authorization"))));
    }

    @Test
    void metadata_unreadableOrHttpErrorsPropagate() {
        http.on("GET /metadata", HttpStatus.OK, "not json");
        StepVerifier.create(adapter.getMetadata(fileId, "Bearer t")).expectError(IllegalStateException.class).verify();
        StubExchange failing = new StubExchange().on("GET /metadata", HttpStatus.FORBIDDEN, "{}");
        KernelFileAdapter a2 = new KernelFileAdapter(failing.webClient(), tokens,
                PassThroughCircuitBreaker.kernelCallSupport(), new ObjectMapper(), "t", org);
        StepVerifier.create(a2.getMetadata(fileId, "t"))
                .expectError(org.springframework.web.reactive.function.client.WebClientResponseException.class).verify();
    }
}
