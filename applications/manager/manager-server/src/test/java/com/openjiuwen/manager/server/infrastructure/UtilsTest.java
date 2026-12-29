/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

/**
 * Tests of {@link Utils} (manager_server/infrastructure/utils.py): ISO formatting as Python
 * {@code datetime.isoformat()} and the strip helpers.
 *
 * @since 2026-12-18
 */
class UtilsTest {
    @Test
    void isoDatetime_utcValues_endWithZ() {
        // Given
        OffsetDateTime aware = OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC);
        LocalDateTime naive = LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_000);

        // When / Then
        assertThat(Utils.isoDatetime(null)).isNull();
        assertThat(Utils.isoDatetime(aware)).isEqualTo("2026-01-02T03:04:05Z");
        assertThat(Utils.isoDatetime(naive)).isEqualTo("2026-01-02T03:04:05.123456Z");
        assertThat(Utils.isoDatetime(OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.ofHours(8))))
            .isEqualTo("2026-01-02T03:04:05+08:00");
    }

    @Test
    void formatTs_values_matchPythonIsoformat() {
        // Given
        OffsetDateTime aware = OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC);

        // When / Then
        assertThat(Utils.formatTs(null)).isEmpty();
        assertThat(Utils.formatTs(aware)).isEqualTo("2026-01-02T03:04:05+00:00");
        assertThat(Utils.formatTs("raw")).isEqualTo("raw");
        assertThat(Utils.formatTs(true)).isEqualTo("True");
    }

    @Test
    void utcNow_fixedClock_returnsUtcInstant() {
        // Given
        Clock clock = Clock.fixed(Instant.parse("2026-12-18T10:00:00Z"), ZoneOffset.ofHours(3));

        // When
        OffsetDateTime now = Utils.utcNow(clock);

        // Then
        assertThat(now.getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(now.toInstant()).isEqualTo(Instant.parse("2026-12-18T10:00:00Z"));
    }

    @Test
    void stripOptional_blank_returnsNull() {
        // Given / When / Then
        assertThat(Utils.stripOptional(null)).isNull();
        assertThat(Utils.stripOptional("  ")).isNull();
        assertThat(Utils.stripOptional(" a ")).isEqualTo("a");
        assertThat(Utils.newUuid4()).matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    }
}
