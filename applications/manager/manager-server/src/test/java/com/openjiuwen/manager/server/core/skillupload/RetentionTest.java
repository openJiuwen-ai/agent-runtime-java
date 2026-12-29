/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_skill_upload_retention.py.
 *
 * @since 2026-12-18
 */
class RetentionTest {
    private static final Instant NOW = Instant.parse("2026-12-18T10:00:00Z");

    private static Retention retention(String days) {
        Map<String, String> env = new HashMap<>();
        if (days != null) {
            env.put(Retention.RETENTION_DAYS_ENV, days);
        }
        return new Retention(env::get, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void retentionDays_variousValues_defaultsAndFallbacks() {
        // Given / When / Then
        assertThat(retention(null).retentionDays()).isEqualTo(7);
        assertThat(retention("3").retentionDays()).isEqualTo(3);
        assertThat(retention("365").retentionDays()).isEqualTo(365);
        assertThat(retention("0").retentionDays()).isEqualTo(7);
        assertThat(retention("not-a-number").retentionDays()).isEqualTo(7);
        assertThat(retention("  ").retentionDays()).isEqualTo(7);
        assertThat(retention(" 1_0 ").retentionDays()).isEqualTo(10);
        assertThat(retention("_10").retentionDays()).isEqualTo(7);
    }

    @Test
    void packageExpiresAt_stagedAtVariants_neverExceedsTtl() {
        // Given
        Retention retention = retention("7");
        Instant future = NOW.plus(Duration.ofDays(30));
        Instant past = NOW.minus(Duration.ofDays(3));
        Instant ttl = NOW.plus(Duration.ofDays(7));

        // When / Then
        assertThat(retention.packageExpiresAt(future.atOffset(ZoneOffset.UTC), NOW)).isEqualTo(ttl);
        assertThat(retention.packageExpiresAt(past.atOffset(ZoneOffset.UTC), NOW))
                .isEqualTo(past.plus(Duration.ofDays(7)));
        assertThat(retention.packageExpiresAt(null, NOW)).isEqualTo(ttl);
        assertThat(retention.packageExpiresAt("not-a-time", NOW)).isEqualTo(ttl);
        assertThat(retention.packageExpiresAt(OffsetDateTime.ofInstant(past, ZoneOffset.UTC).toString(), NOW))
                .isEqualTo(past.plus(Duration.ofDays(7)));
    }

    @Test
    void packageExpiresAt_noExplicitNow_usesClock() {
        // Given / When / Then
        assertThat(retention(null).packageExpiresAt(null)).isEqualTo(NOW.plus(Duration.ofDays(7)));
    }
}
