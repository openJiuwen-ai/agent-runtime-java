/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.infrastructure.DevMode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Tests of {@link ConfigHostProbe}. Ports tests/unit_tests/manager/test_config_host_probe.py and the
 * config_host_probe cases of test_local_offline_mode.py. The mocked {@code httpx.AsyncClient} becomes a loopback
 * HTTP stub; the mocked {@code probe_config_host} becomes a Mockito spy.
 *
 * @since 2026-12-18
 */
class ConfigHostProbeTest {
    private static ConfigHostProbe probe(boolean offline) {
        DevMode devMode = mock(DevMode.class);
        when(devMode.offlineDevEnabled()).thenReturn(offline);
        return new ConfigHostProbe(devMode);
    }

    @Test
    void probeConfigHost_gatewayOk_requestsApiHealth() {
        // Given
        try (HealthStubServer server = new HealthStubServer(200, "{\"code\":200}")) {
            // When
            probe(false).probeConfigHost(server.baseUrl() + "/", "gateway");

            // Then
            assertThat(server.paths).containsExactly("/api/health");
        }
    }

    @Test
    void probeConfigHost_runtimeOkFalse_rejectedNotReady() {
        // Given
        try (HealthStubServer server = new HealthStubServer(200, "{\"ok\":false}")) {
            // When / Then
            assertThatThrownBy(() -> probe(false).probeConfigHost(server.baseUrl(), "runtime"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not ready")
                    .hasMessageEndingWith("/healthz body={'ok': False}");
            assertThat(server.paths).containsExactly("/healthz");
        }
    }

    @Test
    void probeConfigHost_errorStatus_rejectedWithDetail() {
        // Given
        try (HealthStubServer server = new HealthStubServer(503, "{\"detail\":\"warming up\"}")) {
            // When / Then
            assertThatThrownBy(() -> probe(false).probeConfigHost(server.baseUrl(), "gateway"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("gateway health check rejected status=503 url=" + server.baseUrl()
                            + "/api/health detail='warming up'");
        }
    }

    @Test
    void requireConfigHostsReachable_runtimeOnly_probesRuntime() {
        // Given
        ConfigHostProbe probe = spy(probe(false));
        doNothing().when(probe).probeConfigHost(anyString(), anyString(), anyDouble());

        // When
        probe.requireConfigHostsReachable(null, "http://rt.example:8090");

        // Then
        verify(probe, times(1)).probeConfigHost("http://rt.example:8090", "runtime", 5.0);
        verify(probe, never()).probeConfigHost(anyString(), org.mockito.ArgumentMatchers.eq("gateway"),
                anyDouble());
    }

    @Test
    void probeConfigHost_nonHttpUrl_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> probe(false).probeConfigHost("gw.example:8080", "gateway"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("gateway host must be an http(s) URL, got 'gw.example:8080'");
    }

    @Test
    void requireConfigHostsReachable_offline_validatesWithoutNetwork() {
        // Given
        ConfigHostProbe probe = spy(probe(true));

        // When / Then
        assertThatCode(() -> probe.requireConfigHostsReachable("http://gateway.default:19000",
                "https://runtime.default:8091")).doesNotThrowAnyException();
        assertThat(probe.checkConfigHostAlive("http://gateway.default:19000", "gateway")).isFalse();
        verify(probe, never()).probeConfigHost(anyString(), anyString(), anyDouble());
    }

    @ParameterizedTest
    @CsvSource({
        "gateway, gateway.default:19000",
        "gateway, file:///tmp/config",
        "gateway, http://",
        "runtime, gateway.default:19000",
        "runtime, file:///tmp/config",
        "runtime, http://",
    })
    void requireConfigHostsReachable_offlineInvalidUrl_rejected(String side, String host) {
        // Given
        ConfigHostProbe probe = spy(probe(true));

        // When / Then
        assertThatThrownBy(() -> {
            if ("gateway".equals(side)) {
                probe.requireConfigHostsReachable(host, null);
            } else {
                probe.requireConfigHostsReachable(null, host);
            }
        }).isInstanceOf(IllegalArgumentException.class).hasMessage(side + " host must be an http(s) URL");
        verify(probe, never()).probeConfigHost(anyString(), anyString(), anyDouble());
    }

    @Test
    void requireConfigHostsReachable_strictMode_preservesReachabilityFailure() {
        // Given
        ConfigHostProbe probe = spy(probe(false));
        doThrow(new IllegalArgumentException("gateway health check failed"))
                .when(probe).probeConfigHost(anyString(), anyString(), anyDouble());

        // When / Then
        assertThatThrownBy(() -> probe.requireConfigHostsReachable("http://gateway.default:19000", null))
                .hasMessage("gateway health check failed");
        verify(probe, times(1)).probeConfigHost("http://gateway.default:19000", "gateway", 5.0);
    }

    @Test
    void checkConfigHostAlive_unreachable_falseWithoutRaising() {
        // Given: a stub that was closed, so the port refuses connections
        String base;
        try (HealthStubServer server = new HealthStubServer(200, "{}")) {
            base = server.baseUrl();
        }

        // When / Then
        assertThat(probe(false).checkConfigHostAlive(base, "gateway", 1.0)).isFalse();
    }
}
