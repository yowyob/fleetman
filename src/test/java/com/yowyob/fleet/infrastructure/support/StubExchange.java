package com.yowyob.fleet.infrastructure.support;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * WebClient backed by an in-memory {@link ExchangeFunction}: no network. Responses are chosen by the
 * first registered "METHOD path-fragment" key matching the request; every request is recorded.
 */
public final class StubExchange implements ExchangeFunction {

    private record Canned(HttpStatus status, MediaType type, byte[] body) {}

    private final Map<String, Canned> responses = new LinkedHashMap<>();
    public final List<ClientRequest> requests = new ArrayList<>();

    public StubExchange on(String methodAndPathFragment, HttpStatus status, String json) {
        responses.put(methodAndPathFragment, new Canned(status, MediaType.APPLICATION_JSON,
                json == null ? new byte[0] : json.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return this;
    }

    public StubExchange onBytes(String methodAndPathFragment, MediaType type, byte[] body) {
        responses.put(methodAndPathFragment, new Canned(HttpStatus.OK, type, body));
        return this;
    }

    public WebClient webClient() {
        return WebClient.builder().baseUrl("http://kernel.test").exchangeFunction(this).build();
    }

    public ClientRequest last() {
        return requests.get(requests.size() - 1);
    }

    @Override
    public Mono<ClientResponse> exchange(ClientRequest request) {
        requests.add(request);
        String key = request.method().name() + " " + request.url().getPath()
                + (request.url().getQuery() != null ? "?" + request.url().getQuery() : "");
        Canned canned = responses.entrySet().stream()
                .filter(e -> {
                    String[] parts = e.getKey().split(" ", 2);
                    return key.startsWith(parts[0] + " ") && key.contains(parts[1]);
                })
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(new Canned(HttpStatus.NOT_FOUND, MediaType.APPLICATION_JSON, "{}".getBytes()));
        return Mono.just(ClientResponse.create(canned.status())
                .header(HttpHeaders.CONTENT_TYPE, canned.type().toString())
                .body(reactor.core.publisher.Flux.just(
                        org.springframework.core.io.buffer.DefaultDataBufferFactory.sharedInstance.wrap(canned.body())))
                .build());
    }
}
