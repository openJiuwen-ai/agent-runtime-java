/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.openjiuwen.manager.server.App;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

/**
 * Tests for {@link CommonSchemas.LenientDateTimeDeserializer}, the single pydantic {@code datetime} parser of the
 * request models.
 *
 * @since 2026-12-18
 */
class LenientDateTimeDeserializerTest {
    private static ObjectMapper appMapper() {
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new App().managerJacksonCustomizer().customize(builder);
        return builder.build();
    }

    private static OffsetDateTime utc(int year, int month, int day, int hour, int minute, int second, int micro) {
        return OffsetDateTime.of(year, month, day, hour, minute, second, micro * 1_000, ZoneOffset.UTC);
    }

    @Test
    void parse_acceptedForms_matchPydantic() {
        // Given: forms speedate accepts in lax mode
        Map<String, OffsetDateTime> cases = new LinkedHashMap<>();
        cases.put("2026-03-04T05:06:07Z", utc(2026, 3, 4, 5, 6, 7, 0));
        cases.put("2026-03-04t05:06:07z", utc(2026, 3, 4, 5, 6, 7, 0));
        cases.put("2026-03-04 05:06", utc(2026, 3, 4, 5, 6, 0, 0));
        cases.put("2026-03-04_05:06:07", utc(2026, 3, 4, 5, 6, 7, 0));
        cases.put("2026-03-04T05:06:07.123", utc(2026, 3, 4, 5, 6, 7, 123_000));
        cases.put("2026-03-04T05:06:07,5", utc(2026, 3, 4, 5, 6, 7, 500_000));
        cases.put("2026-03-04T05:06:07.123456789", utc(2026, 3, 4, 5, 6, 7, 123_456));
        cases.put("2026-03-04", utc(2026, 3, 4, 0, 0, 0, 0));
        cases.put("2026-03-04T05:06:07+08:00",
            OffsetDateTime.of(2026, 3, 4, 5, 6, 7, 0, ZoneOffset.ofHours(8)));
        cases.put("2026-03-04T05:06:07+0530",
            OffsetDateTime.of(2026, 3, 4, 5, 6, 7, 0, ZoneOffset.ofHoursMinutes(5, 30)));
        cases.put("2026-03-04T05:06:07-02",
            OffsetDateTime.of(2026, 3, 4, 5, 6, 7, 0, ZoneOffset.ofHours(-2)));
        cases.put("1700000000", OffsetDateTime.parse("2023-11-14T22:13:20Z"));
        cases.put("1700000000.5", OffsetDateTime.parse("2023-11-14T22:13:20.5Z"));
        cases.put("1700000000000", OffsetDateTime.parse("2023-11-14T22:13:20Z"));
        cases.put("-1", OffsetDateTime.parse("1969-12-31T23:59:59Z"));

        for (Map.Entry<String, OffsetDateTime> entry : cases.entrySet()) {
            // When
            OffsetDateTime parsed = CommonSchemas.LenientDateTimeDeserializer.parse(entry.getKey());

            // Then
            assertThat(parsed).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    @Test
    void parse_offsetBeyondJavaRange_keepsInstant() {
        // Given: Python accepts offsets up to 23:59, java.time only up to 18:00
        String text = "2026-03-04T20:00:00+20:00";

        // When
        OffsetDateTime parsed = CommonSchemas.LenientDateTimeDeserializer.parse(text);

        // Then
        assertThat(parsed).isEqualTo(utc(2026, 3, 4, 0, 0, 0, 0));
    }

    @Test
    void parse_rejectedForms_throw() {
        // Given: inputs pydantic rejects (whitespace is not stripped, no trailing text, valid calendar only)
        List<String> rejected = List.of(" 2026-03-04T05:06:07", "2026-03-04T05:06:07 ", "2026-03-04T25:00",
            "2026-02-30", "2026-3-4", "2026-03-04T05", "2026-03-04T05:06:07.", "2026-03-04X05:06",
            "2026-03-04T05:06:07+24:00", "not a date", "", "0000-01-01", "2026-03-04T05:06:07Zjunk");

        for (String text : rejected) {
            // When / Then
            assertThatThrownBy(() -> CommonSchemas.LenientDateTimeDeserializer.parse(text))
                .as(text)
                .isInstanceOf(DateTimeException.class);
        }
    }

    @Test
    void fromTimestamp_millisecondsAndRange() {
        // Given / When / Then: above 2e10 is milliseconds; beyond year 9999 is an error
        assertThat(CommonSchemas.LenientDateTimeDeserializer.fromTimestamp(new BigDecimal("20000000001")))
            .isEqualTo(OffsetDateTime.parse("1970-08-20T11:33:20.001Z"));
        assertThatThrownBy(() -> CommonSchemas.LenientDateTimeDeserializer.fromTimestamp(
            new BigDecimal("300000000000000")))
            .isInstanceOf(DateTimeException.class);
    }

    @Test
    void deserialize_jsonNumberAndString_bothBodyCopiesShareParser() throws Exception {
        // Given: one body formerly used the instance-resource copy, the other the common copy
        ObjectMapper mapper = appMapper();

        // When
        CreateInstanceAgentResourceBody resource = mapper.readValue(
            "{\"ref_template_id\": \"t\", \"match_exprs\": [[]], \"resource_name\": \"r\", "
                + "\"expires_at\": 1700000000}", CreateInstanceAgentResourceBody.class);
        InstanceBindBody bind = mapper.readValue(
            "{\"ids\": [\"u\"], \"expires_at\": \"2023-11-14T22:13:20z\"}", InstanceBindBody.class);

        // Then
        assertThat(resource.expiresAt()).isEqualTo(OffsetDateTime.parse("2023-11-14T22:13:20Z"));
        assertThat(bind.expiresAt()).isEqualTo(resource.expiresAt());
    }

    @Test
    void deserialize_invalidString_invalidFormat() {
        // Given
        ObjectMapper mapper = appMapper();

        // When / Then
        assertThatThrownBy(() -> mapper.readValue("{\"user_ids\": [\"u\"], \"expires_at\": \"tomorrow\"}",
            RoleUserAssignBody.class))
            .isInstanceOf(InvalidFormatException.class)
            .satisfies(exc -> assertThat(((InvalidFormatException) exc).getTargetType())
                .isEqualTo(OffsetDateTime.class));
    }
}
