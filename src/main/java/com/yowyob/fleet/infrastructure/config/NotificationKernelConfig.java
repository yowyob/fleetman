package com.yowyob.fleet.infrastructure.config;

import com.yowyob.fleet.domain.ports.out.ExternalNotificationPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.KernelNotificationAdapter;
import com.yowyob.fleet.infrastructure.adapters.outbound.external.client.KernelNotificationApiClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

@Slf4j
@Configuration
public class NotificationKernelConfig {

    @Bean
    @ConditionalOnProperty(name = "application.auth.mode", havingValue = "fake", matchIfMissing = false)
    public ExternalNotificationPort fakeExternalNotificationPort() {
        // Simulated authentication has no Kernel credentials: sending through the Kernel could only fail,
        // after a login attempt per message (seen in the load tests). Emails are logged instead.
        return (recipientEmail, subject, body) -> {
            log.debug("[FAKE] Kernel email not sent to {}: {}", recipientEmail, subject);
            return Mono.empty();
        };
    }

    @Bean
    @ConditionalOnExpression("'${application.auth.mode:kernel}' != 'fake'")
    public ExternalNotificationPort externalNotificationPort(
            KernelNotificationApiClient kernelNotificationApiClient,
            KernelTokenHolder kernelTokenHolder,
            KernelCallSupport kernelCallSupport,
            @Value("${application.kernel.tenant-id}") String tenantId,
            @Value("${application.kernel.organization-id}") String organizationId) {
        return new KernelNotificationAdapter(
                kernelNotificationApiClient,
                kernelTokenHolder,
                kernelCallSupport,
                tenantId,
                organizationId);
    }
}
