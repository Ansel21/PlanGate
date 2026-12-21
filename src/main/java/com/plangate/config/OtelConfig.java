package com.plangate.config;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.actuate.autoconfigure.metrics.export.otlp.OtlpMetricsProperties;
import org.springframework.boot.actuate.autoconfigure.tracing.otlp.OtlpTracingProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bridges standard comma-separated {@code OTEL_EXPORTER_OTLP_HEADERS} values
 * (such as Grafana Cloud {@code Authorization=Basic%20...}) into Spring Boot's
 * OTLP tracing and metrics properties without requiring YAML map syntax.
 */
@Configuration(proxyBeanMethods = false)
public class OtelConfig {

    @Bean
    static BeanPostProcessor otlpHeadersBeanPostProcessor(Environment environment) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                if (bean instanceof OtlpTracingProperties tracingProperties
                        && tracingProperties.getHeaders().isEmpty()) {
                    Map<String, String> parsed = resolveHeaders(environment);
                    if (!parsed.isEmpty()) {
                        tracingProperties.getHeaders().putAll(parsed);
                    }
                } else if (bean instanceof OtlpMetricsProperties metricsProperties
                        && (metricsProperties.getHeaders() == null || metricsProperties.getHeaders().isEmpty())) {
                    Map<String, String> parsed = resolveHeaders(environment);
                    if (!parsed.isEmpty()) {
                        metricsProperties.setHeaders(parsed);
                    }
                }
                return bean;
            }
        };
    }

    private static Map<String, String> resolveHeaders(Environment environment) {
        String rawHeaders = environment.getProperty("OTEL_EXPORTER_OTLP_HEADERS");
        if (!StringUtils.hasText(rawHeaders)) {
            return Map.of();
        }
        return parseHeaders(rawHeaders);
    }

    static Map<String, String> parseHeaders(String rawHeaders) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String entry : rawHeaders.split(",")) {
            int eq = entry.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = decodePercentEncoding(entry.substring(0, eq).trim());
            String value = decodePercentEncoding(entry.substring(eq + 1).trim());
            if (!key.isEmpty()) {
                headers.put(key, value);
            }
        }
        return headers;
    }

    private static String decodePercentEncoding(String value) {
        // Preserve literal '+' characters (common in Base64 tokens) when decoding %XX escapes.
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }
}
