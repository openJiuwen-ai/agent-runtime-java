/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Port of manager_server/tests/unit_tests/manager/test_resource_id.py ({@code test_normalize_optional_resource_id};
 * the schema wiring case belongs to the schemas package).
 *
 * @since 2026-12-18
 */
class ResourceIdTest {
    @Test
    void normalizeOptionalResourceId_blankOrValid_normalizes() {
        // Given / When / Then
        assertThat(ResourceId.normalizeOptionalResourceId(null)).isNull();
        assertThat(ResourceId.normalizeOptionalResourceId("")).isNull();
        assertThat(ResourceId.normalizeOptionalResourceId("  ")).isNull();
        assertThat(ResourceId.normalizeOptionalResourceId("runtime-_01")).isEqualTo("runtime-_01");
        assertThat(ResourceId.normalizeOptionalResourceId(" AgentPool1 ")).isEqualTo("AgentPool1");
        assertThat(ResourceId.normalizeOptionalResourceId("a".repeat(100))).hasSize(100);
    }

    static Stream<Object> invalidValues() {
        return Stream.of("a/b", "has space", "中文", "bad.id", Map.of("a", 1), 123, "a".repeat(101), List.of("x"));
    }

    @ParameterizedTest
    @MethodSource("invalidValues")
    void normalizeOptionalResourceId_invalid_throws(Object value) {
        // Given / When / Then
        assertThatThrownBy(() -> ResourceId.normalizeOptionalResourceId(value))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("resource_id must be");
    }

    @Test
    void normalizeOptionalResourceId_nonString_reportsTypeError() {
        // Given / When / Then
        assertThatThrownBy(() -> ResourceId.normalizeOptionalResourceId(123))
            .hasMessage("resource_id must be a string");
        assertThatThrownBy(() -> ResourceId.normalizeOptionalResourceId("a/b"))
            .hasMessage("resource_id must be 1-100 characters of letters, digits, underscore or hyphen");
    }

    @Test
    void isValidResourceId_patternOnly_noStripping() {
        // Given / When / Then
        assertThat(ResourceId.isValidResourceId("abc-1_2")).isTrue();
        assertThat(ResourceId.isValidResourceId(" abc")).isFalse();
        assertThat(ResourceId.isValidResourceId("")).isFalse();
    }
}
