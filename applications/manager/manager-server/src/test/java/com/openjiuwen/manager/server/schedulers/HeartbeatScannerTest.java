/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schedulers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.server.core.instance.ConfigHostProbe;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Tests of {@link HeartbeatScanner}. Ports {@code test_offline_scanner_skips_without_claiming_online}
 * (tests/unit_tests/manager/test_local_offline_mode.py) and pins the probe statistics of
 * {@code scan_instance_health_once} (exercised by test_instance_routers.py {@code test_instance_health_probe}).
 *
 * @since 2026-12-18
 */
class HeartbeatScannerTest {
    private final ConfigHostProbe probe = mock(ConfigHostProbe.class);
    private final InstanceServiceModule module = mock(InstanceServiceModule.class);
    private final DevMode devMode = mock(DevMode.class);
    private HeartbeatScanner scanner;

    @SuppressWarnings("unchecked")
    private HeartbeatScanner scanner(boolean offline) {
        when(devMode.offlineDevEnabled()).thenReturn(offline);
        ObjectProvider<InstanceServiceModule> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(module);
        scanner = new HeartbeatScanner(probe, provider, devMode, new Settings(key -> null));
        return scanner;
    }

    @AfterEach
    void tearDown() {
        if (scanner != null) {
            scanner.stop();
        }
    }

    private static Map<String, Object> row(String clusterId, String gatewayHost, String runtimeHost) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", clusterId);
        row.put("gateway_host", gatewayHost);
        row.put("runtime_host", runtimeHost);
        return row;
    }

    @Test
    void scanInstanceHealthOnce_offline_skipsWithoutClaimingOnline() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenReturn(List.of(
                row("cluster-1", "http://gw", "http://rt"), row("cluster-2", "http://gw2", null)));

        // When
        Map<String, Integer> stats = scanner(true).scanInstanceHealthOnce(handler);

        // Then
        assertThat(stats).isEqualTo(Map.of("probed", 0, "alive", 0, "dead", 0, "skipped", 3));
        verify(probe, never()).checkConfigHostAlive(anyString(), anyString(), anyDouble());
        verify(module, never()).applyHealthProbeResult(any(), anyString(), anyString(), anyBoolean());
        verify(handler, never()).update(anyString(), anyMap(), anyMap());
    }

    @Test
    void scanInstanceHealthOnce_mixedResults_countsAliveAndDead() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenReturn(List.of(
                row("cluster-1", "http://gw/", "http://rt"), row("cluster-2", "http://gw2", ""),
                row(" ", "http://ignored", "http://ignored")));
        when(probe.checkConfigHostAlive(eq("http://gw"), eq("gateway"), anyDouble())).thenReturn(true);
        when(probe.checkConfigHostAlive(eq("http://rt"), eq("runtime"), anyDouble())).thenReturn(false);
        when(probe.checkConfigHostAlive(eq("http://gw2"), eq("gateway"), anyDouble())).thenReturn(true);

        // When
        Map<String, Integer> stats = scanner(false).scanInstanceHealthOnce(handler);

        // Then
        assertThat(stats).isEqualTo(Map.of("probed", 3, "alive", 2, "dead", 1, "skipped", 0));
        verify(probe).checkConfigHostAlive("http://gw", "gateway", 5.0);
        verify(module).applyHealthProbeResult(handler, "cluster-1", "gateway", true);
        verify(module).applyHealthProbeResult(handler, "cluster-1", "runtime", false);
        verify(module).applyHealthProbeResult(handler, "cluster-2", "gateway", true);
        verify(probe, never()).checkConfigHostAlive(eq("http://ignored"), anyString(), anyDouble());
    }

    @Test
    void scanInstanceHealthOnce_probeTaskFails_failureNotCounted() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenReturn(List.of(
                row("cluster-1", "http://gw", "http://rt")));
        when(probe.checkConfigHostAlive(anyString(), anyString(), anyDouble())).thenReturn(true);
        when(module.applyHealthProbeResult(any(), eq("cluster-1"), eq("runtime"), anyBoolean()))
                .thenThrow(new IllegalStateException("db down"));

        // When
        Map<String, Integer> stats = scanner(false).scanInstanceHealthOnce(handler);

        // Then
        assertThat(stats).isEqualTo(Map.of("probed", 1, "alive", 1, "dead", 0, "skipped", 0));
    }

    @Test
    void scanInstanceHealthOnce_noInstances_zeroStats() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.listRecords(anyString(), anyMap(), anyInt(), anyInt())).thenReturn(List.of());

        // When / Then
        assertThat(scanner(false).scanInstanceHealthOnce(handler))
                .containsExactly(Map.entry("probed", 0), Map.entry("alive", 0), Map.entry("dead", 0),
                        Map.entry("skipped", 0));
    }
}
