package com.yowyob.fleet.infrastructure.config;

import com.yowyob.fleet.domain.ports.out.SsoKernelPort;
import com.yowyob.fleet.domain.ports.out.SsoPendingStorePort;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.KernelSsoAdapter;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.RedisSsoPendingStore;
import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;

/**
 * Câblage du SSO Yowyob One ID.
 *
 * Deux bases d'URL du noyau :
 * - application.sso.kernel-base-url (racine) pour POST /oauth2/token, publié ainsi par
 *   /.well-known/openid-configuration ;
 * - application.kernel.url (…/kernel-api, la base de tous nos clients Kernel, dont l'auth) pour
 *   /api/auth/logout, /api/auth/me/contexts et /api/auth/switch-context. Hypothèse : ces routes
 *   sont servies sous /kernel-api comme /api/auth/refresh ; le SDK les appelle à la racine.
 * Ces clients n'envoient PAS de X-Tenant-Id par défaut : le contexte est celui du jeton.
 */
@Configuration
@EnableConfigurationProperties(SsoProperties.class)
public class SsoConfig {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Bean
    public SsoKernelPort ssoKernelPort(
            SsoProperties properties,
            @Value("${application.kernel.url:https://kernel-core-dev.yowyob.com/kernel-api}") String kernelApiUrl,
            @Value("${application.kernel.client-id:}") String clientId,
            @Value("${application.kernel.api-key:}") String clientSecret) {
        String root = properties.getKernelBaseUrl() == null || properties.getKernelBaseUrl().isBlank()
                ? "https://kernel-core-dev.yowyob.com"
                : properties.getKernelBaseUrl();
        return new KernelSsoAdapter(client(root), client(kernelApiUrl), clientId, clientSecret);
    }

    @Bean
    public SsoPendingStorePort ssoPendingStorePort(ReactiveRedisConnectionFactory factory) {
        return new RedisSsoPendingStore(new ReactiveStringRedisTemplate(factory));
    }

    private static WebClient client(String baseUrl) {
        HttpClient http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) TIMEOUT.toMillis())
                .responseTimeout(TIMEOUT);
        return WebClient.builder()
                .baseUrl(baseUrl)
                .clientConnector(new ReactorClientHttpConnector(http))
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }
}
