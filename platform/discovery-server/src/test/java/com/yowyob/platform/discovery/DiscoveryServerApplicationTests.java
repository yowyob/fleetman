package com.yowyob.platform.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import com.netflix.eureka.EurekaServerContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DiscoveryServerApplicationTests {

    @Autowired
    private EurekaServerContext eurekaServerContext;

    @Test
    void contextLoadsWithEurekaServer() {
        assertThat(eurekaServerContext).isNotNull();
        assertThat(eurekaServerContext.getRegistry()).isNotNull();
    }
}
