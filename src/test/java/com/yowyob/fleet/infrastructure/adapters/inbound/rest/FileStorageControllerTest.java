package com.yowyob.fleet.infrastructure.adapters.inbound.rest;

import com.yowyob.fleet.application.service.FileAccessService;
import com.yowyob.fleet.application.service.LocalFileStorageService;
import com.yowyob.fleet.domain.ports.out.ExternalFilePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.LocalFileStorageAdapter;
import com.yowyob.fleet.infrastructure.support.ControllerClient;
import com.yowyob.fleet.infrastructure.support.TestAuth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FileStorageControllerTest {

    private final ExternalFilePort files = mock(ExternalFilePort.class);
    private final LocalFileStorageService local = mock(LocalFileStorageService.class);
    private final FileAccessService fileAccess = mock(FileAccessService.class);
    private final UUID me = UUID.randomUUID();

    @TempDir
    Path tmp;

    private WebTestClient client(Authentication auth) {
        return ControllerClient.bind(new FileStorageController(files, local, fileAccess), auth);
    }

    private MultipartBodyBuilder file() {
        MultipartBodyBuilder b = new MultipartBodyBuilder();
        b.part("file", new ByteArrayResource("hello".getBytes()) {
            @Override
            public String getFilename() {
                return "doc.pdf";
            }
        }).contentType(MediaType.APPLICATION_PDF);
        return b;
    }

    @Test
    void staffUpload_isAllowedInAnyCategoryAndForwardsToken() {
        when(files.upload(any(), eq("receipt"), eq("token"))).thenReturn(Mono.just(
                new ExternalFilePort.UploadResult(null, "/api/v1/files/a.pdf", "doc.pdf", "application/pdf", 5)));
        client(TestAuth.driver(me)).post().uri("/api/v1/files/upload?category= receipt ")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(BodyInserters.fromMultipartData(file().build()))
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.fileUrl").isEqualTo("/api/v1/files/a.pdf").jsonPath("$.sizeBytes").isEqualTo(5);
    }

    @Test
    void anonymousUpload_onlyAllowedForSubscriptionDocuments() {
        Authentication anonymous = new AnonymousAuthenticationToken("key", "anonymous",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));
        client(anonymous).post().uri("/api/v1/files/upload")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(BodyInserters.fromMultipartData(file().build()))
                .exchange().expectStatus().isUnauthorized().expectBody().jsonPath("$.code").isEqualTo("AUTH_001");
        client(null).post().uri("/api/v1/files/upload?category=document")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(BodyInserters.fromMultipartData(file().build()))
                .exchange().expectStatus().isUnauthorized();
        verify(files, never()).upload(any(), anyString(), any());

        when(files.upload(any(), eq("subscription"), any())).thenReturn(Mono.just(
                new ExternalFilePort.UploadResult(null, "/u", "doc.pdf", "application/pdf", 5)));
        client(null).post().uri("/api/v1/files/upload?category=subscription")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(BodyInserters.fromMultipartData(file().build()))
                .exchange().expectStatus().isOk();
    }

    @Test
    void download_deniedWhenFileAccessRefuses() {
        when(fileAccess.assertCanRead(me, false, "secret.pdf")).thenReturn(Mono.error(new AccessDeniedException("no")));
        client(TestAuth.manager(me)).get().uri("/api/v1/files/secret.pdf").exchange().expectStatus().isForbidden();
        verify(local, never()).resolve(any());
    }

    @Test
    void download_servesLocalFileOr404() throws Exception {
        Path f = tmp.resolve("note.txt");
        Files.writeString(f, "content");
        when(fileAccess.assertCanRead(any(), eq(true), anyString())).thenReturn(Mono.empty());
        when(local.resolve("note.txt")).thenReturn(f);
        when(local.resolve("missing.txt")).thenReturn(tmp.resolve("missing.txt"));
        WebTestClient c = client(TestAuth.superAdmin(me));

        c.get().uri("/api/v1/files/note.txt").exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Content-Disposition", "inline; filename=\"note.txt\"")
                .expectBody(String.class).isEqualTo("content");
        c.get().uri("/api/v1/files/missing.txt").exchange().expectStatus().isNotFound();
    }

    @Test
    void download_kernelFileByUuid() {
        UUID fileId = UUID.randomUUID();
        when(fileAccess.assertCanRead(any(), eq(false), anyString())).thenReturn(Mono.empty());
        when(files.isKernelMode()).thenReturn(true);
        when(files.download(fileId, "token")).thenReturn(Mono.just(
                new ExternalFilePort.DownloadResult("pdf".getBytes(), "application/pdf", "contract.pdf")));
        client(TestAuth.admin(me)).get().uri("/api/v1/files/{id}", fileId).exchange().expectStatus().isOk()
                .expectHeader().contentType(MediaType.APPLICATION_PDF)
                .expectHeader().valueEquals("Content-Disposition", "inline; filename=\"contract.pdf\"");
    }

    @Test
    void localFileStorageAdapter_storesThroughLocalService() {
        LocalFileStorageAdapter adapter = new LocalFileStorageAdapter(local);
        when(local.store(any(), eq("document"))).thenReturn(Mono.just(
                new LocalFileStorageService.StoredFile("x.pdf", "/api/v1/files/x.pdf", "doc.pdf", "application/pdf", 3)));
        StepVerifier.create(adapter.upload(null, "document", "t"))
                .assertNext(r -> assertEquals("/api/v1/files/x.pdf", r.fileUrl())).verifyComplete();
        StepVerifier.create(adapter.download(UUID.randomUUID(), "t")).expectError(UnsupportedOperationException.class).verify();
        StepVerifier.create(adapter.getMetadata(UUID.randomUUID(), "t")).verifyComplete();
        assertEquals(false, adapter.isKernelMode());
    }
}
