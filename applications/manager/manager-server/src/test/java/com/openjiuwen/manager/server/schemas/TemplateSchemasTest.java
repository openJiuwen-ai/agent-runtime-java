/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_source_config_template_schema.py (source config template: kind whitelist and
 * download_policy.allowed_hosts validation).
 *
 * @since 2026-12-18
 */
class TemplateSchemasTest {
    private static Map<String, Object> entry(String key, Object value) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("source_id", "src-1");
        entry.put("provider_type", "http");
        entry.put("download_policy", Map.of("allowed_hosts", List.of("example.com")));
        if (key != null) {
            entry.put(key, value);
        }
        return entry;
    }

    private static Map<String, Object> createKwargs(String key, Object value) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("template_name", "enterprise-skill-hub");
        body.put("kind", "skill");
        body.put("source_entry", entry(null, null));
        if (key != null) {
            body.put(key, value);
        }
        return body;
    }

    private static Map<String, Object> hosts(Object allowedHosts) {
        Map<String, Object> policy = new HashMap<>();
        policy.put("allowed_hosts", allowedHosts);
        return policy;
    }

    @Test
    void validateSourceKind_mixedCase_normalized() {
        assertThat(TemplateSchemas.validateSourceKind("SKILL")).isEqualTo("skill");
        assertThat(TemplateSchemas.validateSourceKind(" Connector ")).isEqualTo("connector");
    }

    @Test
    void validateSourceKind_unknown_rejected() {
        assertThatThrownBy(() -> TemplateSchemas.validateSourceKind("marketplace"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("kind must be one of: connector, plugin, skill");
    }

    @Test
    void validateSourceEntry_missingIds_rejected() {
        assertThatThrownBy(() -> TemplateSchemas.validateSourceEntry(entry("source_id", "")))
            .hasMessage("source_entry.source_id is required");
        assertThatThrownBy(() -> TemplateSchemas.validateSourceEntry(entry("provider_type", "  ")))
            .hasMessage("source_entry.provider_type is required");
    }

    @Test
    void validateSourceEntry_invalidAllowedHosts_rejected() {
        List<Object> policies = new ArrayList<>(Arrays.asList(
            null, hosts(null), hosts(List.of()), hosts(List.of("  ", "")), hosts("example.com")));
        for (Object policy : policies) {
            assertThatThrownBy(() -> TemplateSchemas.validateSourceEntry(entry("download_policy", policy)))
                .as("download_policy=%s", policy)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("allowed_hosts");
        }
    }

    @Test
    void validateSourceEntry_missingDownloadPolicy_rejected() {
        Map<String, Object> payload = entry(null, null);
        payload.remove("download_policy");
        assertThatThrownBy(() -> TemplateSchemas.validateSourceEntry(payload))
            .hasMessage("source_entry.download_policy.allowed_hosts is required");
    }

    @Test
    @SuppressWarnings("unchecked")
    void validateSourceEntry_hosts_keptCleaned() {
        Map<String, Object> normalized = TemplateSchemas.validateSourceEntry(
            entry("download_policy", hosts(List.of(" example.com ", "cdn.example.com"))));
        assertThat(((Map<String, Object>) normalized.get("download_policy")).get("allowed_hosts"))
            .isEqualTo(List.of("example.com", "cdn.example.com"));
    }

    @Test
    void createBody_invalidKindOrHosts_rejected() {
        assertThatThrownBy(() -> SourceConfigTemplateCreateBody.modelValidate(createKwargs("kind", "unknown")))
            .isInstanceOf(TemplateSchemaValidationError.class);
        assertThatThrownBy(() -> SourceConfigTemplateCreateBody.modelValidate(
            createKwargs("source_entry", entry("download_policy", hosts(List.of())))))
            .isInstanceOf(TemplateSchemaValidationError.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void createBody_validPayload_accepted() {
        SourceConfigTemplateCreateBody body = SourceConfigTemplateCreateBody.modelValidate(
            createKwargs("kind", "PLUGIN"));
        assertThat(body.kind()).isEqualTo("plugin");
        assertThat(((Map<String, Object>) body.sourceEntry().get("download_policy")).get("allowed_hosts"))
            .isEqualTo(List.of("example.com"));
    }

    @Test
    void validateSourceEntry_allowInsecureHttp_mustBeBool() {
        assertThatThrownBy(() -> TemplateSchemas.validateSourceEntry(entry("allow_insecure_http", "true")))
            .hasMessage("source_entry.allow_insecure_http must be a boolean");
        assertThat(TemplateSchemas.validateSourceEntry(entry("allow_insecure_http", true))
            .get("allow_insecure_http")).isEqualTo(true);
    }

    @Test
    void updateBody_fieldsPresent_validated() {
        SourceConfigTemplateUpdateBody ok = SourceConfigTemplateUpdateBody.modelValidate(
            Map.of("template_name", "renamed"));
        assertThat(ok.sourceEntry()).isNull();

        assertThatThrownBy(() -> SourceConfigTemplateUpdateBody.modelValidate(Map.of("kind", "bad-kind")))
            .isInstanceOf(TemplateSchemaValidationError.class);
        assertThatThrownBy(() -> SourceConfigTemplateUpdateBody.modelValidate(
            Map.of("source_entry", entry("download_policy", hosts(List.of())))))
            .isInstanceOf(TemplateSchemaValidationError.class);
    }

    @Test
    void listQuery_kind_normalizedBlankUnsetUnknownRejected() {
        assertThat(SourceConfigTemplateListQuery.modelValidate(Map.of("kind", " SKILL ")).kind()).isEqualTo("skill");
        assertThatThrownBy(() -> SourceConfigTemplateListQuery.modelValidate(Map.of("kind", "marketplace")))
            .isInstanceOf(TemplateSchemaValidationError.class);
        assertThat(SourceConfigTemplateListQuery.modelValidate(Map.of("kind", "  ")).kind()).isNull();
    }
}
