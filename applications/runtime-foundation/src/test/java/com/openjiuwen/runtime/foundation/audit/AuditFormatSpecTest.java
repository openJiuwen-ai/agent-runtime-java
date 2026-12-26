/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Port of foundation/audit/tests/test_audit_format_spec.py (FormatSpec / configuration pre-check)
 * plus the validation cases of test_audit_boundaries.py.
 *
 * @since 2026-12-18
 */
class AuditFormatSpecTest {
    @Test
    void defaultFormat_designLists_matchPython() {
        // Given / When
        FormatSpec fmt = Schema.defaultFormat();

        // Then
        assertThat(fmt.schemaVersion()).isEqualTo("1.0.0");
        assertThat(fmt.headerFields().get(0)).isEqualTo("schema_version");
        assertThat(fmt.headerFields()).contains("timestamp");
        assertThat(fmt.contentFields()).contains("UID");
        assertThat(fmt.requiredFields()).contains("RSPCD");
        assertThat(fmt.placeholder()).isEqualTo("-");
    }

    @Test
    void defaultConfig_validate_passesGate() {
        // Given / When
        AuditLogConfig cfg = Config.defaultConfig();

        // Then
        assertThat(cfg.otel().enabled()).isTrue();
        assertThat(cfg.otel().protocol()).isEqualTo("grpc");
        assertThat(cfg.ntp().servers()).isEmpty();
        cfg.validate();
    }

    @Test
    void validateFormat_requiredNotEnabled_raisesSubset() {
        // Given
        FormatSpec fmt = new FormatSpec().withRequiredFields(List.of("timestamp", "level", "NOT_IN_LIST"));

        // When / Then
        assertThatThrownBy(() -> Validator.validateFormat(fmt))
            .isInstanceOf(SchemaValidationError.class).hasMessageContaining("subset");
    }

    @Test
    void fromDict_invalidSemver_raisesSemver() {
        // Given
        Map<String, Object> format = new HashMap<>();
        format.put("schema_version", "v1");
        format.put("header_fields", Constants.DEFAULT_HEADER_FIELDS);
        format.put("content_fields", Constants.DEFAULT_CONTENT_FIELDS);
        format.put("required_fields", Constants.DEFAULT_REQUIRED_FIELDS);

        // When / Then
        assertThatThrownBy(() -> AuditLogConfig.fromDict(Map.of("format", format)))
            .isInstanceOf(SchemaValidationError.class).hasMessageContaining("semver");
    }

    @Test
    void fromDict_invalidOtelProtocol_raisesProtocol() {
        // Given
        Map<String, Object> otel = Map.of("enabled", true, "endpoint", "http://x", "protocol", "udp");

        // When / Then
        assertThatThrownBy(() -> AuditLogConfig.fromDict(Map.of("otel", otel)))
            .isInstanceOf(SchemaValidationError.class).hasMessageContaining("protocol");
    }

    @Test
    void validateFormat_emptyPlaceholder_raisesPlaceholder() {
        assertThatThrownBy(() -> Validator.validateFormat(new FormatSpec().withPlaceholder("")))
            .isInstanceOf(SchemaValidationError.class).hasMessageContaining("placeholder");
    }

    @Test
    void validateFormat_duplicateHeaders_raisesDuplicates() {
        // Given
        FormatSpec fmt = new FormatSpec().withHeaderFields(List.of("timestamp", "timestamp", "level"));

        // When / Then
        assertThatThrownBy(() -> Validator.validateFormat(fmt))
            .isInstanceOf(SchemaValidationError.class).hasMessageContaining("duplicates");
    }

    @Test
    void fromDict_otelEnabledBlankEndpoint_raisesEndpoint() {
        // Given
        Map<String, Object> otel = Map.of("enabled", true, "endpoint", "  ", "protocol", "grpc");

        // When / Then
        assertThatThrownBy(() -> AuditLogConfig.fromDict(Map.of("otel", otel)))
            .isInstanceOf(SchemaValidationError.class).hasMessageContaining("endpoint");
    }

    @Test
    void validateFormat_nonDefaultTimestampFormat_raisesTimestampFormat() {
        // Given
        FormatSpec fmt = new FormatSpec("1.0.0", List.of("timestamp", "level"), List.of("UID"),
            List.of("timestamp", "level"), "-", "iso8601");

        // When / Then
        assertThatThrownBy(() -> Validator.validateFormat(fmt))
            .isInstanceOf(SchemaValidationError.class).hasMessageContaining("timestamp_format");
    }

    @Test
    void validateFormat_emptyHeaderFields_raisesHeaderFields() {
        // Given
        FormatSpec fmt = new FormatSpec("1.0.0", List.of(), List.of("UID"), List.of("UID"), "-",
            Constants.TIMESTAMP_FORMAT_DEFAULT);

        // When / Then
        assertThatThrownBy(() -> Validator.validateFormat(fmt))
            .isInstanceOf(SchemaValidationError.class).hasMessageContaining("header_fields");
    }

    @Test
    void fromDict_attributeMaxLengthNotNumeric_fallsBackToDefault() {
        // Given / When
        AuditLogConfig cfg = AuditLogConfig.fromDict(Map.of("attribute_value_max_length", "abc"));

        // Then
        assertThat(cfg.attributeValueMaxLength()).isEqualTo(Constants.ATTRIBUTE_VALUE_MAX_LENGTH_DEFAULT);
        assertThat(AuditLogConfig.fromDict(Map.of("attribute_value_max_length", 0)).attributeValueMaxLength())
            .isEqualTo(1);
    }

    @Test
    void fromDict_ntpBlock_dropsBlankServersAndCoercesTypes() {
        // Given
        Map<String, Object> ntp = Map.of("servers", List.of("ntp1", " ", "ntp2"), "max_offset_ms", "250",
            "failover", 0);

        // When
        AuditLogConfig cfg = AuditLogConfig.fromDict(Map.of("ntp", ntp, "service", "  "));

        // Then
        assertThat(cfg.ntp().servers()).containsExactly("ntp1", "ntp2");
        assertThat(cfg.ntp().maxOffsetMs()).isEqualTo(250);
        assertThat(cfg.ntp().failover()).isFalse();
        assertThat(cfg.service()).isNull();
    }

    @Test
    void fromDict_ntpNonNumericOffset_raisesIllegalArgument() {
        assertThatThrownBy(() -> AuditLogConfig.fromDict(Map.of("ntp", Map.of("max_offset_ms", "x"))))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enabledFields_overlappingLists_keepsOrderWithoutDuplicates() {
        // Given
        FormatSpec fmt = new FormatSpec().withHeaderFields(List.of("a", "b")).withContentFields(List.of("b", "c"));

        // When / Then
        assertThat(fmt.enabledFields()).containsExactly("a", "b", "c");
    }
}
