/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests of {@link PodStatusCache} (manager_server/core/instance/pod_status_cache.py has no dedicated Python test;
 * these pin its staleness and copy semantics with an injected clock).
 *
 * @since 2026-12-18
 */
class PodStatusCacheTest {
    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");

    @AfterEach
    void tearDown() {
        PodStatusCache.clear();
        PodStatusCache.setClock(Clock.systemUTC());
    }

    @Test
    void updatePodStatusSnapshot_noSnapshotTime_usesNowAndMergesData() {
        // Given
        PodStatusCache.setClock(Clock.fixed(NOW, ZoneOffset.UTC));

        // When
        Map<String, Object> stored = PodStatusCache.updatePodStatusSnapshot(" jid-1 ", null,
                Map.of("total", 2, "source", "override"));

        // Then
        assertThat(stored).containsEntry("cluster_id", "jid-1").containsEntry("snapshot_time", "2026-03-01T10:00:00Z")
                .containsEntry("received_at", "2026-03-01T10:00:00Z").containsEntry("total", 2)
                .containsEntry("source", "override");
    }

    @Test
    void getPodStatusSnapshot_ageAboveThreshold_stale() {
        // Given
        PodStatusCache.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        PodStatusCache.updatePodStatusSnapshot("jid-1", "2026-03-01T09:58:00Z", Map.of());

        // When
        Map<String, Object> fresh = PodStatusCache.getPodStatusSnapshot("jid-1", 300).orElseThrow();
        Map<String, Object> stale = PodStatusCache.getPodStatusSnapshot("jid-1").orElseThrow();

        // Then
        assertThat(fresh).containsEntry("snapshot_age_seconds", 120L).containsEntry("stale", false);
        assertThat(stale).containsEntry("stale", true);
    }

    @Test
    void getPodStatusSnapshot_unparsableSnapshotTime_fallsBackToReceivedAt() {
        // Given
        PodStatusCache.setClock(Clock.fixed(NOW, ZoneOffset.UTC));
        PodStatusCache.updatePodStatusSnapshot("jid-1", "not-a-time", Map.of());

        // When
        Map<String, Object> snapshot = PodStatusCache.getPodStatusSnapshot("jid-1").orElseThrow();

        // Then
        assertThat(snapshot).containsEntry("snapshot_age_seconds", 0L).containsEntry("stale", false)
                .containsEntry("snapshot_time", "not-a-time");
    }

    @Test
    void getPodStatusSnapshot_returnedCopy_doesNotChangeCache() {
        // Given
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pods", new java.util.ArrayList<>(List.of("a")));
        PodStatusCache.updatePodStatusSnapshot("jid-1", null, data);

        // When
        @SuppressWarnings("unchecked")
        List<Object> pods = (List<Object>) PodStatusCache.getPodStatusSnapshot("jid-1").orElseThrow().get("pods");
        pods.add("b");

        // Then
        assertThat(PodStatusCache.getPodStatusSnapshot("jid-1").orElseThrow().get("pods")).isEqualTo(List.of("a"));
        assertThat(PodStatusCache.getPodStatusSnapshot("missing")).isEmpty();
        assertThat(PodStatusCache.getPodStatusSnapshot(" ")).isEmpty();
    }

    @Test
    void updatePodStatusSnapshot_blankClusterId_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> PodStatusCache.updatePodStatusSnapshot("  ", null, Map.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("cluster_id is required");
    }
}
