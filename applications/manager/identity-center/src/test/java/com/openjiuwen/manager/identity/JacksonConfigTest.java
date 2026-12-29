/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;

/**
 * Tests for {@link JacksonConfig} (JSON rendering and parsing of the FastAPI app in identity_center/app.py).
 *
 * @since 2026-12-18
 */
class JacksonConfigTest {
    private ObjectMapper json;

    /** Request model with a plain bool, an optional bool and a string. */
    record Probe(boolean isAdmin, Boolean flag, String displayName) {
    }

    @BeforeEach
    void setUp() {
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new JacksonConfig().identityJacksonCustomizer().customize(builder);
        json = builder.build();
    }

    @Test
    void write_record_usesSnakeCaseAndKeepsNulls() throws Exception {
        // Given
        Probe probe = new Probe(true, null, "A");

        // When / Then: pydantic keeps None fields unless exclude_none
        assertThat(json.writeValueAsString(probe))
                .isEqualTo("{\"is_admin\":true,\"flag\":null,\"display_name\":\"A\"}");
    }

    @Test
    void write_datetimes_likePythonIsoformat() throws Exception {
        // Given
        Map<String, Object> values = Map.of(
                "naive", LocalDateTime.of(2026, 12, 18, 10, 20, 30, 123_456_789),
                "aware", OffsetDateTime.of(2026, 12, 18, 10, 20, 30, 0, ZoneOffset.UTC));

        // When
        String text = json.writeValueAsString(values);

        // Then: microseconds only when non-zero, +00:00 instead of Z
        assertThat(text).contains("\"naive\":\"2026-12-18T10:20:30.123456\"")
                .contains("\"aware\":\"2026-12-18T10:20:30+00:00\"");
    }

    @Test
    void read_unknownFields_areIgnored() throws Exception {
        // Given / When
        Probe probe = json.readValue("{\"display_name\":\"A\",\"other\":1}", Probe.class);

        // Then: absent plain bool takes its default
        assertThat(probe.displayName()).isEqualTo("A");
        assertThat(probe.isAdmin()).isFalse();
        assertThat(probe.flag()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "1.5", "true"})
    void read_nonStringForString_isRejected(String value) {
        // Given / When / Then: pydantic string_type
        assertThatThrownBy(() -> json.readValue("{\"display_name\":" + value + "}", Probe.class))
                .isInstanceOf(MismatchedInputException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "1", "1.0", "\"yes\"", "\"Y\"", "\"on\"", "\"t\"", "\"TRUE\"", "\"1\""})
    void read_truthyBool_parsesLikePydantic(String value) throws Exception {
        // Given / When
        Probe probe = json.readValue("{\"is_admin\":" + value + ",\"flag\":" + value + "}", Probe.class);

        // Then
        assertThat(probe.isAdmin()).isTrue();
        assertThat(probe.flag()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "0", "0.0", "\"no\"", "\"N\"", "\"off\"", "\"f\"", "\"False\"", "\"0\""})
    void read_falsyBool_parsesLikePydantic(String value) throws Exception {
        // Given / When
        Probe probe = json.readValue("{\"flag\":" + value + "}", Probe.class);

        // Then
        assertThat(probe.flag()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "-1", "\"maybe\"", "\" true\"", "\"\"", "0.5"})
    void read_invalidBool_isRejectedWithValue(String value) {
        // Given / When / Then
        assertThatThrownBy(() -> json.readValue("{\"flag\":" + value + "}", Probe.class))
                .isInstanceOf(InvalidFormatException.class);
    }

    @Test
    void read_boolFromArray_isMismatchedInput() {
        // Given / When / Then
        assertThatThrownBy(() -> json.readValue("{\"flag\":[]}", Probe.class))
                .isInstanceOf(MismatchedInputException.class);
    }

    @Test
    void read_nullForOptionalBool_isNull() throws Exception {
        // Given / When
        Probe probe = json.readValue("{\"flag\":null}", Probe.class);

        // Then
        assertThat(probe.flag()).isNull();
    }
}
