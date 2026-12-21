package com.plangate.config;

import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * Configures Spring AI's RestClient to use HTTP/1.1 with explicit timeouts,
 * avoiding HTTP/2 GOAWAY / premature "EOF reached while reading" errors on cloud VMs.
 */
@Configuration
public class LlmHttpConfig {

    @Bean
    public RestClientCustomizer llmRestClientCustomizer() {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(15))
                .build();

        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(60));

        return builder -> builder.requestFactory(requestFactory);
    }
}
