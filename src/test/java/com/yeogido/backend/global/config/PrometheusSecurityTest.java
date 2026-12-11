package com.yeogido.backend.global.config;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(classes = PrometheusSecurityTest.TestApplication.class, properties = {
        "OBSERVABILITY_PROMETHEUS_PASSWORD=test-scrape-password",
        "management.health.redis.enabled=false",
        "management.health.mail.enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("prod")
class PrometheusSecurityTest {

    @Autowired
    MockMvc mvc;

    @Test
    void keepsPrometheusDisabledByDefault() throws Exception {
        mvc.perform(get("/actuator/prometheus").header("Authorization", basic("alloy:test-scrape-password")))
                .andExpect(status().isNotFound());
    }

    @Nested
    @TestPropertySource(properties = "OBSERVABILITY_PROMETHEUS_ENABLED=true")
    class EnabledExporter {

        @Autowired
        MockMvc enabledMvc;

        @Test
        void requiresValidCredentialsAndExposesJvmMetrics() throws Exception {
            enabledMvc.perform(get("/actuator/prometheus"))
                    .andExpect(status().isUnauthorized());
            enabledMvc.perform(get("/actuator/prometheus").header("Authorization", basic("alloy:wrong")))
                    .andExpect(status().isUnauthorized());
            enabledMvc.perform(get("/actuator/prometheus").header("Authorization", basic("alloy:test-scrape-password")))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("jvm_memory_used_bytes")));
        }
    }

    private static String basic(String credentials) {
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
    @Import(PrometheusSecurityConfig.class)
    static class TestApplication {
    }
}
