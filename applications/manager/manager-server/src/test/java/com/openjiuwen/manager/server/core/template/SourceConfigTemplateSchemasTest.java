/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.schemas.SourceConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateListQuery;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSchemaValidationError;
import com.openjiuwen.manager.server.schemas.TemplateSchemas;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Port of tests/unit_tests/manager/test_source_config_template_schema.py: the kind whitelist and the
 * {@code download_policy.allowed_hosts} validation of the bodies the source config template service consumes.
 *
 * @since 2026-12-18
 */
class SourceConfigTemplateSchemasTest {
    private static Map<String, Object> entry(Object... overrides) {
        Map<String, Object> base = map(
                "source_id", "src-1",
                "provider_type", "http",
                "download_policy", map("allowed_hosts", List.of("example.com")));
        return with(base, overrides);
    }

    private static Map<String, Object> createKwargs(Object... overrides) {
        Map<String, Object> base = map(
                "template_name", "enterprise-skill-hub",
                "kind", "skill",
                "source_entry", entry());
        return with(base, overrides);
    }

    static Stream<Object> invalidDownloadPolicies() {
        return Stream.of(
                null,
                map("allowed_hosts", null),
                map("allowed_hosts", List.of()),
                map("allowed_hosts", Arrays.asList("  ", "")),
                map("allowed_hosts", "example.com"));
    }

    @Test
    void validateSourceKind_mixedCase_normalized() {
        // Given / When / Then
        assertThat(TemplateSchemas.validateSourceKind("SKILL")).isEqualTo("skill");
        assertThat(TemplateSchemas.validateSourceKind(" Connector ")).isEqualTo("connector");
    }

    @Test
    void validateSourceKind_unknown_throws() {
        // Given / When / Then
        assertThatThrownBy(() -> TemplateSchemas.validateSourceKind("marketplace"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("kind must be one of");
    }

    @Test
    void validateSourceEntry_blankIds_throws() {
        // Given / When / Then
        assertThatThrownBy(() -> TemplateSchemas.validateSourceEntry(entry("source_id", "")))
                .hasMessageContaining("source_id is required");
        assertThatThrownBy(() -> TemplateSchemas.validateSourceEntry(entry("provider_type", "  ")))
                .hasMessageContaining("provider_type is required");
    }

    @ParameterizedTest
    @MethodSource("invalidDownloadPolicies")
    void validateSourceEntry_invalidAllowedHosts_throws(Object downloadPolicy) {
        // Given / When / Then
        assertThatThrownBy(() -> TemplateSchemas.validateSourceEntry(entry("download_policy", downloadPolicy)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("allowed_hosts");
    }

    @Test
    void validateSourceEntry_missingDownloadPolicy_throws() {
        // Given
        Map<String, Object> payload = entry();
        payload.remove("download_policy");

        // When / Then
        assertThatThrownBy(() -> TemplateSchemas.validateSourceEntry(payload)).hasMessageContaining("allowed_hosts");
    }

    @Test
    @SuppressWarnings("unchecked")
    void validateSourceEntry_paddedHosts_keepsCleanedHosts() {
        // Given / When
        Map<String, Object> normalized = TemplateSchemas.validateSourceEntry(
                entry("download_policy", map("allowed_hosts", List.of(" example.com ", "cdn.example.com"))));

        // Then
        assertThat(((Map<String, Object>) normalized.get("download_policy")).get("allowed_hosts"))
                .isEqualTo(List.of("example.com", "cdn.example.com"));
    }

    @Test
    void createBody_invalidKindOrHosts_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> SourceConfigTemplateCreateBody.modelValidate(createKwargs("kind", "unknown")))
                .isInstanceOf(TemplateSchemaValidationError.class);
        assertThatThrownBy(() -> SourceConfigTemplateCreateBody.modelValidate(createKwargs(
                "source_entry", entry("download_policy", map("allowed_hosts", List.of())))))
                .isInstanceOf(TemplateSchemaValidationError.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void createBody_validPayload_normalizesKind() {
        // Given / When
        SourceConfigTemplateCreateBody body = SourceConfigTemplateCreateBody.modelValidate(
                createKwargs("kind", "PLUGIN"));

        // Then
        assertThat(body.kind()).isEqualTo("plugin");
        assertThat(((Map<String, Object>) body.sourceEntry().get("download_policy")).get("allowed_hosts"))
                .isEqualTo(List.of("example.com"));
    }

    @Test
    void validateSourceEntry_allowInsecureHttp_mustBeBoolean() {
        // Given / When / Then
        assertThatThrownBy(() -> TemplateSchemas.validateSourceEntry(entry("allow_insecure_http", "true")))
                .hasMessageContaining("allow_insecure_http must be a boolean");
        assertThat(TemplateSchemas.validateSourceEntry(entry("allow_insecure_http", true)))
                .containsEntry("allow_insecure_http", true);
    }

    @Test
    void updateBody_presentFields_validated() {
        // Given / When
        SourceConfigTemplateUpdateBody ok = SourceConfigTemplateUpdateBody.modelValidate(
                map("template_name", "renamed"));

        // Then
        assertThat(ok.sourceEntry()).isNull();
        assertThatThrownBy(() -> SourceConfigTemplateUpdateBody.modelValidate(map("kind", "bad-kind")))
                .isInstanceOf(TemplateSchemaValidationError.class);
        assertThatThrownBy(() -> SourceConfigTemplateUpdateBody.modelValidate(map(
                "source_entry", entry("download_policy", map("allowed_hosts", List.of())))))
                .isInstanceOf(TemplateSchemaValidationError.class);
    }

    @Test
    void listQuery_kind_normalizedOrRejectedOrUnset() {
        // Given / When / Then
        assertThat(SourceConfigTemplateListQuery.modelValidate(map("kind", " SKILL ")).kind()).isEqualTo("skill");
        assertThatThrownBy(() -> SourceConfigTemplateListQuery.modelValidate(map("kind", "marketplace")))
                .isInstanceOf(TemplateSchemaValidationError.class);
        assertThat(SourceConfigTemplateListQuery.modelValidate(map("kind", "  ")).kind()).isNull();
    }
}
