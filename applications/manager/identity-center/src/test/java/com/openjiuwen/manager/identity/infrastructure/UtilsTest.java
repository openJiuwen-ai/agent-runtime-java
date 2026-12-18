/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests for {@link Utils} (port of identity_center/infrastructure/utils.py).
 *
 * @since 2026-12-18
 */
class UtilsTest {
    @Test
    void isoDatetime_null_returnsNull() {
        // Given / When / Then: Python returns None
        assertThat(Utils.isoDatetime(null)).isNull();
    }

    @Test
    void isoDatetime_naiveValue_isTakenAsUtcWithZ() {
        // Given: a naive datetime as read from the database
        LocalDateTime naive = LocalDateTime.of(2026, 12, 18, 10, 20, 30, 123_456_000);

        // When / Then
        assertThat(Utils.isoDatetime(naive)).isEqualTo("2026-12-18T10:20:30.123456Z");
    }

    @Test
    void isoDatetime_awareValue_isConvertedToUtc() {
        // Given: +08:00 without a fraction
        OffsetDateTime aware = OffsetDateTime.of(2026, 12, 18, 18, 0, 0, 0, ZoneOffset.ofHours(8));

        // When / Then: no fraction printed, like isoformat()
        assertThat(Utils.isoDatetime(aware)).isEqualTo("2026-12-18T10:00:00Z");
        assertThat(Utils.isoDatetime(Instant.parse("2026-12-18T10:00:00.000001Z")))
                .isEqualTo("2026-12-18T10:00:00.000001Z");
    }

    @Test
    void isoDatetime_unsupportedType_raises() {
        // Given / When / Then
        assertThatThrownBy(() -> Utils.isoDatetime("2026-12-18")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void utcNow_clock_isUtcWithMicrosecondPrecision() {
        // Given
        Clock clock = Clock.fixed(Instant.parse("2026-12-18T10:00:00.123456789Z"), ZoneOffset.UTC);

        // When
        OffsetDateTime now = Utils.utcNow(clock);

        // Then
        assertThat(now.getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(now.getNano()).isEqualTo(123_456_000);
    }

    @Test
    void newId_isUuid4Text() {
        // Given / When
        String id = Utils.newId();

        // Then
        assertThat(UUID.fromString(id).version()).isEqualTo(4);
        assertThat(UUID.fromString(Utils.newUuid4()).version()).isEqualTo(4);
    }

    @Test
    void stripOptional_blankOrNull_returnsNull() {
        // Given / When / Then
        assertThat(Utils.stripOptional(null)).isNull();
        assertThat(Utils.stripOptional("   ")).isNull();
        assertThat(Utils.stripOptional("  a b ")).isEqualTo("a b");
    }

    @Test
    void validateIdentityId_validValue_returnsStripped() {
        // Given / When / Then
        assertThat(Utils.validateIdentityId("  user_1-A ")).isEqualTo("user_1-A");
        assertThat(Utils.validateIdentityId("x".repeat(64), "user_id")).hasSize(64);
    }

    @Test
    void validateIdentityId_blank_isRequired() {
        // Given / When / Then
        assertThatThrownBy(() -> Utils.validateIdentityId("  ", "group_id"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("group_id is required");
    }

    @Test
    void validateIdentityId_tooLong_isRejected() {
        // Given / When / Then
        assertThatThrownBy(() -> Utils.validateIdentityId("x".repeat(65)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("id must be at most 64 characters");
    }

    @ParameterizedTest
    @ValueSource(strings = {"a b", "a.b", "\u7528\u6237", "a/b", "a\nb"})
    void validateIdentityId_otherCharacters_areRejected(String value) {
        // Given / When / Then
        assertThatThrownBy(() -> Utils.validateIdentityId(value, "user_id"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("user_id may only contain letters, digits, underscore and hyphen");
    }

    @Test
    void identityIdPattern_matchesTableRule() {
        // Given / When / Then
        assertThat(Utils.IDENTITY_ID_MAX_LENGTH).isEqualTo(64);
        assertThat(Utils.IDENTITY_ID_PATTERN_STR).isEqualTo("^[A-Za-z0-9_-]+$");
        assertThat(Utils.IDENTITY_ID_PATTERN.matcher("ok_1-2").matches()).isTrue();
    }

    @Test
    void pyStrip_pythonWhitespace_isRemoved() {
        // Given: characters Python str.isspace() accepts but String.strip() keeps
        String value = "\u00a0\u0085\u2007 admin\u202f\u001c";

        // When / Then
        assertThat(Utils.pyStrip(value)).isEqualTo("admin");
        assertThat(Utils.pyStrip("\u200badmin")).isEqualTo("\u200badmin");
    }

    @Test
    void validateIdentityId_noBreakSpaces_areStrippedLikePython() {
        // Given / When / Then
        assertThat(Utils.validateIdentityId("\u00a0user-1\u00a0", "user_id")).isEqualTo("user-1");
        assertThat(Utils.stripOptional("\u00a0\u2007")).isNull();
    }
}
