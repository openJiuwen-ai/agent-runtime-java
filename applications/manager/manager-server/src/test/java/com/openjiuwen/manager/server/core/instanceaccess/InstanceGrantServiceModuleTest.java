/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceaccess;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

/**
 * Tests of the pure module functions of manager_server/core/instance_access/instance_grant_service.py
 * ({@code normalize_login_policy}, {@code _login_policy_of}, {@code _grant_expired}, {@code _active},
 * {@code grant_out}).
 *
 * @since 2026-12-18
 */
class InstanceGrantServiceModuleTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-01T12:00:00Z"), ZoneOffset.UTC);

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> out = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            out.put((String) kv[i], kv[i + 1]);
        }
        return out;
    }

    @Test
    void normalizeLoginPolicy_variants_lowercasesOrThrows() {
        // Given / When / Then
        assertThat(InstanceGrantServiceModule.normalizeLoginPolicy(" ALLOW ")).isEqualTo("allow");
        assertThat(InstanceGrantServiceModule.normalizeLoginPolicy(null)).isEqualTo("allow");
        assertThat(InstanceGrantServiceModule.normalizeLoginPolicy(null, "deny")).isEqualTo("deny");
        assertThatThrownBy(() -> InstanceGrantServiceModule.normalizeLoginPolicy(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("login_policy must be one of ['allow', 'deny']");
    }

    @Test
    void grantExpired_values_followPythonRules() {
        // Given / When / Then
        assertThat(InstanceGrantServiceModule.grantExpired(null, CLOCK)).isFalse();
        assertThat(InstanceGrantServiceModule.grantExpired(LocalDateTime.of(2001, 1, 1, 0, 0), CLOCK)).isTrue();
        assertThat(InstanceGrantServiceModule.grantExpired(LocalDateTime.of(2999, 1, 1, 0, 0), CLOCK)).isFalse();
        assertThat(InstanceGrantServiceModule.grantExpired("2001-01-01T00:00:00Z", CLOCK)).isTrue();
        assertThat(InstanceGrantServiceModule.grantExpired("2999-01-01 00:00:00", CLOCK)).isFalse();
        // Unparsable text and non-datetime values never expire (Python returns False).
        assertThat(InstanceGrantServiceModule.grantExpired("garbage", CLOCK)).isFalse();
        assertThat(InstanceGrantServiceModule.grantExpired(42, CLOCK)).isFalse();
    }

    @Test
    void active_enabledColumn_missingCountsAsEnabledNullAsDisabled() {
        // Given / When / Then
        assertThat(InstanceGrantServiceModule.active(row(), CLOCK)).isTrue();
        assertThat(InstanceGrantServiceModule.active(row("enabled", null), CLOCK)).isFalse();
        assertThat(InstanceGrantServiceModule.active(row("enabled", 0), CLOCK)).isFalse();
        assertThat(InstanceGrantServiceModule.active(row("enabled", true, "expires_at",
                LocalDateTime.of(2001, 1, 1, 0, 0)), CLOCK)).isFalse();
    }

    @Test
    void grantExpired_boundaryAgainstClock_expiresAtOrBeforeNow() {
        // Given the clock at 2026-06-01T12:00:00Z
        // When / Then: an expiry equal to now is expired, one second later is not; naive values are UTC
        assertThat(InstanceGrantServiceModule.grantExpired("2026-06-01T12:00:00Z", CLOCK)).isTrue();
        assertThat(InstanceGrantServiceModule.grantExpired("2026-06-01T12:00:01", CLOCK)).isFalse();
        assertThat(InstanceGrantServiceModule.grantExpired("2026-06-01T13:00:00+02:00", CLOCK)).isTrue();
        assertThat(InstanceGrantServiceModule.grantExpired(LocalDateTime.of(2026, 6, 1, 12, 0, 1), CLOCK)).isFalse();
    }

    @Test
    void grantOut_invalidStoredPolicy_fallsBackToAllowAndFormatsDates() {
        // Given a row with an unknown policy and naive datetimes
        Map<String, Object> row = row("id", 7, "cluster_id", "c1", "subject_type", "user", "subject_id", "u1",
                "login_policy", "weird", "expires_at", LocalDateTime.of(2030, 1, 2, 3, 4, 5),
                "created_at", LocalDateTime.of(2026, 1, 1, 0, 0), "data", Map.of("k", "v"));

        // When
        Map<String, Object> out = InstanceGrantServiceModule.grantOut(row);

        // Then
        assertThat(out.get("login_policy")).isEqualTo("allow");
        assertThat(out.get("expires_at")).isEqualTo("2030-01-02T03:04:05Z");
        assertThat(out.get("created_at")).isEqualTo("2026-01-01T00:00:00Z");
        assertThat(out.get("updated_at")).isNull();
        assertThat(out.get("enabled")).isEqualTo(true);
        assertThat(out.get("granted_by")).isNull();
        assertThat(out.get("data")).isEqualTo(Map.of("k", "v"));
    }
}
