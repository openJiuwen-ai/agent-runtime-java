/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.agentruntime.ConfigSyncBusy;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Port of tests/session_manager/test_periodic_refresh.py.
 *
 * <p>PeriodicRefresher: due slot / idempotency / per-template refresh / crossing midnight / busy retry. The
 * Python stub store is a Mockito mock of {@link ConfigStore}; the "now" function interprets a naive wall-clock
 * time in the zone it is asked for (Python {@code now.replace(tzinfo=tz)}).
 *
 * @since 2026-12-18
 */
class PeriodicRefresherTest {
    private SmRedisFixture fixture;

    private SessionState smState;

    @BeforeEach
    void setUp() throws IOException {
        fixture = SmRedisFixture.start();
        smState = new SessionState(fixture.redis(), new SMKeys("test_sm"));
    }

    @AfterEach
    void tearDown() throws IOException {
        fixture.close();
    }

    /** Python {@code _StubStore}: records config_refresh_template calls, optionally raising. */
    private static final class StubStore {
        final List<String> calls = new ArrayList<>();

        final ConfigStore store = mock(ConfigStore.class);

        RuntimeException exc;

        StubStore(List<Template> templates, RuntimeException exc) {
            this.exc = exc;
            Map<String, Template> byId = new LinkedHashMap<>();
            for (Template t : templates) {
                byId.put(t.templateId(), t);
            }
            when(store.routingSnapshotView()).thenReturn(new RoutingSnapshot(0L, byId, List.of()));
            when(store.configRefreshTemplate(anyString())).thenAnswer(inv -> {
                String templateId = inv.getArgument(0);
                calls.add(templateId);
                if (this.exc != null) {
                    throw this.exc;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("scopes_refreshed", 1);
                out.put("pods_sunset", 1);
                out.put("template_id", templateId);
                return out;
            });
        }
    }

    private static Template template(String id, boolean enabled, List<String> times, String tz) {
        Map<String, Object> kwargs = new LinkedHashMap<>();
        kwargs.put("template_id", id);
        kwargs.put("periodic_refresh_enabled", enabled);
        kwargs.put("periodic_refresh_times", times);
        kwargs.put("periodic_refresh_timezone", tz);
        return Template.fromKwargs(kwargs);
    }

    private PeriodicRefresher make(StubStore store, LocalDateTime now) {
        return new PeriodicRefresher(store.store, smState, zone -> now.atZone(zone));
    }

    @Test
    void refreshOnce_disabledTemplate_noCall() {
        // Given
        StubStore store = new StubStore(List.of(template("a", false, List.of("00:00"), "UTC")), null);
        PeriodicRefresher r = make(store, LocalDateTime.of(2026, 12, 2, 0, 0, 30));
        // When
        r.refreshOnce();
        // Then
        assertThat(store.calls).isEmpty();
    }

    @Test
    void refreshOnce_onlyEnabledTemplate_firesOnceThenIdempotentSameDay() {
        // Given
        StubStore store = new StubStore(List.of(
            template("keep", false, List.of("00:00"), "UTC"),
            template("roll", true, List.of("00:00"), "UTC")), null);
        PeriodicRefresher r = make(store, LocalDateTime.of(2026, 12, 2, 0, 0, 30));
        // When
        r.refreshOnce();
        // Then
        assertThat(store.calls).containsExactly("roll");
        // When: same day again
        r.refreshOnce();
        // Then: idempotent within the day
        assertThat(store.calls).containsExactly("roll");
        assertThat(smState.redis().opsForHash().get(smState.k().periodicRefreshRuns(), "roll|00:00"))
            .isEqualTo("2026-12-02");
    }

    @Test
    void refreshOnce_slotNotYetDue_noCall() {
        // Given
        StubStore store = new StubStore(List.of(template("t", true, List.of("23:59"), "UTC")), null);
        PeriodicRefresher r = make(store, LocalDateTime.of(2026, 12, 2, 23, 58, 30));
        // When
        r.refreshOnce();
        // Then
        assertThat(store.calls).isEmpty();
    }

    @Test
    void refreshOnce_busy_retriesNextTickWithoutMarker() {
        // Given
        StubStore store = new StubStore(List.of(template("t", true, List.of("01:00"), "UTC")),
            new ConfigSyncBusy("draining"));
        PeriodicRefresher r = make(store, LocalDateTime.of(2026, 12, 2, 1, 0, 10));
        // When
        r.refreshOnce();
        // Then
        assertThat(store.calls).containsExactly("t");
        // When: the store is no longer busy
        store.exc = null;
        r.refreshOnce();
        // Then
        assertThat(store.calls).containsExactly("t", "t");
    }

    @Test
    void refreshOnce_crossMidnightWithinWindow_retriesPreviousDaySlot() {
        // Given: busy at 23:45:10
        StubStore store = new StubStore(List.of(template("t", true, List.of("23:45"), "UTC")),
            new ConfigSyncBusy("busy"));
        PeriodicRefresher night = make(store, LocalDateTime.of(2026, 12, 1, 23, 45, 10));
        night.refreshOnce();
        store.exc = null;
        // When: retried after midnight, still inside the one-hour window
        PeriodicRefresher after = make(store, LocalDateTime.of(2026, 12, 2, 0, 10, 0));
        after.refreshOnce();
        // Then: the run is owned by the previous day
        assertThat(store.calls).containsExactly("t", "t");
        assertThat(smState.redis().opsForHash().get(smState.k().periodicRefreshRuns(), "t|23:45"))
            .isEqualTo("2026-12-01");
    }

    @Test
    void refreshOnce_slotOverdueBeyondMaxDelay_givesUp() {
        // Given: slot 01:00, now 02:00:01 (more than PERIODIC_REFRESH_MAX_DELAY_SEC later)
        StubStore store = new StubStore(List.of(template("t", true, List.of("01:00"), "UTC")), null);
        PeriodicRefresher r = make(store, LocalDateTime.of(2026, 12, 2, 2, 0, 1));
        // When
        r.refreshOnce();
        // Then
        assertThat(store.calls).isEmpty();
    }

    @Test
    void resolveTz_localOrUnknown_raises() {
        // Given / When / Then
        assertThat(PeriodicRefresher.resolveTz("utc")).isEqualTo(ZoneOffset.UTC);
        assertThatThrownBy(() -> PeriodicRefresher.resolveTz("local"))
            .hasMessage("periodic refresh tz 'local' is not allowed; use IANA or UTC");
        assertThatThrownBy(() -> PeriodicRefresher.resolveTz("Mars/Base"))
            .hasMessage("periodic refresh tz 'Mars/Base' cannot be resolved: install tzdata");
    }
}
