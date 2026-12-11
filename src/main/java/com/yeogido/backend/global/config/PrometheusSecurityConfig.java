package com.yeogido.backend.global.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@Profile("prod")
class PrometheusSecurityConfig {

    @Bean
    @Order(1)
    SecurityFilterChain prometheusSecurityFilterChain(HttpSecurity http,
            @Value("${OBSERVABILITY_PROMETHEUS_PASSWORD:}") String password) throws Exception {
        byte[] expectedPassword = password.getBytes(StandardCharsets.UTF_8);
        return http.securityMatcher("/actuator/prometheus")
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authenticationManager(authentication -> {
                    byte[] supplied = authentication.getCredentials().toString().getBytes(StandardCharsets.UTF_8);
                    if (expectedPassword.length == 0 || !"alloy".equals(authentication.getName())
                            || !MessageDigest.isEqual(expectedPassword, supplied)) {
                        throw new BadCredentialsException("Invalid metrics credentials");
                    }
                    return UsernamePasswordAuthenticationToken.authenticated("alloy", null, List.of());
                })
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus").authenticated()
                        .anyRequest().denyAll())
                .httpBasic(Customizer.withDefaults())
                .build();
    }
}
