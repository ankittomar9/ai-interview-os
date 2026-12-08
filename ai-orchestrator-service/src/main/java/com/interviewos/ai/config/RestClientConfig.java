package com.interviewos.ai.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;

/**
 * Configuration bean providing a tuned RestClient builder with timeouts.
 * Works seamlessly with Java 21 Virtual Threads.
 */
@Configuration
public class RestClientConfig {

    // QB-59: align HTTP read timeout with FE budgets (default 90s, env-overridable)
    @Bean
    public RestClient.Builder restClientBuilder(
            @Value("${ai.http.read-timeout-seconds:${AI_HTTP_READ_TIMEOUT_SECONDS:90}}") int readTimeoutSeconds
    ) {
        int effectiveReadSeconds = readTimeoutSeconds > 0 ? readTimeoutSeconds : 90;
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(15));
        requestFactory.setReadTimeout(Duration.ofSeconds(effectiveReadSeconds));

        return RestClient.builder()
                .requestFactory(requestFactory);
    }
}