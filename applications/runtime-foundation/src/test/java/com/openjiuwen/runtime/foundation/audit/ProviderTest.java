/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Port of foundation/audit/tests/test_log_provider.py (install from deployment env) plus the
 * shared-provider emit path.
 *
 * @since 2026-12-18
 */
class ProviderTest {
    private final Map<String, String> env = new HashMap<>();

    private final List<String[]> created = new ArrayList<>();

    private final List<String> shutdowns = new ArrayList<>();

    private final List<Map<String, String>> emitted = new ArrayList<>();

    @BeforeEach
    void setUp() {
        Provider.shutdownInstalledProvider();
        Provider.setGlobalLoggerProvider(null);
        Provider.setProviderFactory((endpoint, headers, serviceName) -> {
            created.add(new String[] {endpoint, serviceName, String.valueOf(headers)});
            return new AuditLogProvider() {
                @Override
                public void emit(String severityText, int severityNumber, String body, Map<String, String> attrs) {
                    emitted.add(attrs);
                }

                @Override
                public void shutdown() {
                    shutdowns.add(serviceName);
                }
            };
        });
    }

    @AfterEach
    void tearDown() {
        Provider.shutdownInstalledProvider();
        Provider.setGlobalLoggerProvider(null);
        Provider.setProviderFactory(null);
    }

    private boolean install(String service) {
        return Provider.installLogProviderFromEnv(service, env::get);
    }

    @Test
    void install_flagOff_returnsFalse() {
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", "http://collector:4318");
        assertThat(install("gateway")).isFalse();
    }

    @Test
    void install_emptyEndpoint_returnsFalse() {
        env.put("OTEL_ENABLED", "true");
        assertThat(install("gateway")).isFalse();
    }

    @Test
    void install_grpcProtocol_returnsFalse() {
        env.put("OTEL_ENABLED", "true");
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", "http://collector:4318");
        env.put("OTEL_EXPORTER_OTLP_PROTOCOL", "grpc");
        assertThat(install("gateway")).isFalse();
    }

    @Test
    void install_httpProtocol_installsWithLogsPath() {
        // Given
        env.put("OTEL_ENABLED", "true");
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", "http://collector:4318");
        env.put("OTEL_EXPORTER_OTLP_PROTOCOL", "http");

        // When / Then
        assertThat(install("gateway")).isTrue();
        assertThat(created.get(0)[0]).isEqualTo("http://collector:4318/v1/logs");
        assertThat(created.get(0)[1]).isEqualTo("jiuwenclaw-gateway");
    }

    @Test
    void install_logsEndpoint_usedAsIs() {
        // Given
        env.put("OTEL_ENABLED", "true");
        env.put("OTEL_EXPORTER_OTLP_LOGS_ENDPOINT", "http://collector:4318/v1/logs/");
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", "http://ignored:4318");

        // When / Then
        assertThat(install("agentserver")).isTrue();
        assertThat(created.get(0)[0]).isEqualTo("http://collector:4318/v1/logs");
        assertThat(created.get(0)[1]).isEqualTo("jiuwenclaw-agentserver");
    }

    @Test
    void install_twice_reusesExistingProvider() {
        // Given
        env.put("OTEL_ENABLED", "1");
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", "http://collector:4318");
        env.put("OTEL_EXPORTER_OTLP_HEADERS", "a=1, b = 2,bad,=x");

        // When
        assertThat(install("gateway")).isTrue();
        assertThat(install("gateway")).isTrue();

        // Then
        assertThat(created).hasSize(1);
        assertThat(created.get(0)[2]).isEqualTo("{a=1, b=2}");
        Provider.shutdownInstalledProvider();
        assertThat(shutdowns).containsExactly("jiuwenclaw-gateway");
        Provider.shutdownInstalledProvider();
        assertThat(shutdowns).hasSize(1);
    }

    @Test
    void sharedEmitter_withInstalledProvider_forwardsAttributes() {
        // Given
        env.put("OTEL_ENABLED", "true");
        env.put("OTEL_EXPORTER_OTLP_ENDPOINT", "http://collector:4318");
        install("gateway");

        // When
        new SharedProviderEmitter().emit("info", "body", Map.of("k", "v"));

        // Then
        assertThat(emitted).containsExactly(Map.of("k", "v"));
    }

    @Test
    void sharedEmitter_withoutProvider_isNoop() {
        // When
        new SharedProviderEmitter().emit("INFO", "body", Map.of("k", "v"));

        // Then
        assertThat(emitted).isEmpty();
    }
}
