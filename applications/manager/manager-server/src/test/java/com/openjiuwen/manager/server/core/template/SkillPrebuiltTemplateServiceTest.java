/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.map;
import static com.openjiuwen.manager.server.core.template.TemplateTestSupport.with;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.schemas.SkillPrebuiltTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.SkillPrebuiltTemplateOut;
import com.openjiuwen.manager.server.schemas.SkillPrebuiltTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSchemaValidationError;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Optional;

/**
 * Port of tests/unit_tests/manager/test_skill_prebuilt_schema.py (provider / URL install-path validation of the
 * bodies the service consumes) plus the service-level rules of skill_prebuilt_template.py: blank ids become null,
 * the merged install path is re-validated with the create body, and create strips optional ids.
 *
 * @since 2026-12-18
 */
class SkillPrebuiltTemplateServiceTest {
    private static final String TABLE = "skill_prebuilt_template";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    private static Map<String, Object> urlRow(Object... overrides) {
        Map<String, Object> base = map(
                "id", 1L,
                "template_id", "sk-1",
                "template_name", "weather",
                "description", null,
                "skill_id", "search/weather",
                "package_url", "https://artifacts.example.com/skills/weather.zip",
                "source_id", null,
                "version_id", null,
                "enabled", true,
                "data", null,
                "created_at", null,
                "updated_at", null);
        return with(base, overrides);
    }

    private static String httpUrlOfLength(int n) {
        String prefix = "https://example.com/";
        return prefix + "a".repeat(n - prefix.length());
    }

    @Test
    void createBody_urlMode_acceptsPackageUrl() {
        // Given / When
        SkillPrebuiltTemplateCreateBody body = SkillPrebuiltTemplateCreateBody.modelValidate(map(
                "template_name", "weather", "skill_id", "search/weather",
                "package_url", "https://artifacts.example.com/skills/weather.zip"));

        // Then
        assertThat(body.packageUrl()).startsWith("https://");
        assertThat(body.sourceId()).isNull();
    }

    @Test
    void createBody_providerMode_keepsSourceAndVersion() {
        // Given / When
        SkillPrebuiltTemplateCreateBody body = SkillPrebuiltTemplateCreateBody.modelValidate(map(
                "template_name", "spi-skill", "skill_id", "crm/lead", "source_id", "skillhub", "version_id", "1.2.3"));

        // Then
        assertThat(body.sourceId()).isEqualTo("skillhub");
        assertThat(body.versionId()).isEqualTo("1.2.3");
        assertThat(body.packageUrl()).isNull();
    }

    @Test
    void createBody_partialProviderIds_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> SkillPrebuiltTemplateCreateBody.modelValidate(map(
                "template_name", "bad", "skill_id", "x", "source_id", "skillhub")))
                .isInstanceOf(TemplateSchemaValidationError.class)
                .hasMessageContaining("provider path requires source_id and version_id");
    }

    @Test
    void createBody_noInstallPath_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> SkillPrebuiltTemplateCreateBody.modelValidate(map(
                "template_name", "empty", "skill_id", "x")))
                .isInstanceOf(TemplateSchemaValidationError.class)
                .hasMessageContaining("cannot infer install path");
    }

    @Test
    void createBody_bothPaths_accepted() {
        // Given / When
        SkillPrebuiltTemplateCreateBody body = SkillPrebuiltTemplateCreateBody.modelValidate(map(
                "template_name", "both", "skill_id", "crm/lead",
                "package_url", "https://artifacts.example.com/skills/lead.zip",
                "source_id", "skillhub", "version_id", "2.0.0"));

        // Then
        assertThat(body.sourceId()).isEqualTo("skillhub");
        assertThat(body.packageUrl()).isNotNull();
    }

    @Test
    void updateBody_blankOrWhitespacePackageUrl_becomesNull() {
        // Given / When
        SkillPrebuiltTemplateUpdateBody blank = SkillPrebuiltTemplateUpdateBody.modelValidate(map(
                "template_name", "employment-rights-team", "skill_id", "c0f2e4ba2d7d4cb2b6050de03b92db5b",
                "source_id", "swarmskillhub", "version_id", "v1.0.0", "package_url", ""));
        SkillPrebuiltTemplateUpdateBody whitespace = SkillPrebuiltTemplateUpdateBody.modelValidate(
                map("package_url", "   "));

        // Then
        assertThat(blank.packageUrl()).isNull();
        assertThat(whitespace.packageUrl()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://example.com/x.zip", "not-a-url", "https://", "http://"})
    void updateBody_invalidPackageUrl_rejected(String packageUrl) {
        // Given / When / Then
        assertThatThrownBy(() -> SkillPrebuiltTemplateUpdateBody.modelValidate(map("package_url", packageUrl)))
                .isInstanceOf(TemplateSchemaValidationError.class)
                .hasMessageContaining("valid http");
    }

    @Test
    void updateBody_packageUrlLength_limitedTo2048() {
        // Given
        String ok = httpUrlOfLength(2048);
        String tooLong = httpUrlOfLength(2049);

        // When / Then
        assertThat(SkillPrebuiltTemplateUpdateBody.modelValidate(map("package_url", ok)).packageUrl()).isEqualTo(ok);
        assertThatThrownBy(() -> SkillPrebuiltTemplateUpdateBody.modelValidate(map("package_url", tooLong)))
                .isInstanceOf(TemplateSchemaValidationError.class)
                .hasMessageContaining("at most 2048");
    }

    @Test
    void create_paddedProviderIds_storedStripped() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler();
        SkillPrebuiltTemplateService service = new SkillPrebuiltTemplateService(handler, push);

        // When
        SkillPrebuiltTemplateOut out = service.create(SkillPrebuiltTemplateCreateBody.modelValidate(map(
                "template_name", "spi", "skill_id", "crm/lead", "source_id", " skillhub ", "version_id", " 1.0 ")));

        // Then
        Map<String, Object> payload = handler.created.get(0).payload();
        assertThat(payload).containsEntry("source_id", "skillhub").containsEntry("version_id", "1.0")
                .containsEntry("package_url", null);
        assertThat(out.sourceId()).isEqualTo("skillhub");
    }

    @Test
    void update_providerIdsOnUrlTemplate_switchesInstallPath() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, urlRow());
        SkillPrebuiltTemplateService service = new SkillPrebuiltTemplateService(handler, push);

        // When: the frontend sends an empty package_url with the provider ids
        Optional<SkillPrebuiltTemplateOut> out = service.update("sk-1", map(
                "source_id", "skillhub", "version_id", "1.0", "package_url", ""));

        // Then
        Map<String, Object> stored = handler.updated.get(0).payload();
        assertThat(stored).containsEntry("package_url", null).containsEntry("source_id", "skillhub");
        assertThat(out.get().packageUrl()).isNull();
    }

    @Test
    void update_mergedInstallPathIncomplete_rejectedBeforeGateway() {
        // Given: clearing the URL of a URL-mode template without provider ids leaves no install path
        MemoryDbHandler handler = new MemoryDbHandler().seed(TABLE, urlRow());
        SkillPrebuiltTemplateService service = new SkillPrebuiltTemplateService(handler, push);

        // When / Then
        assertThatThrownBy(() -> service.update("sk-1", map("package_url", "")))
                .isInstanceOf(TemplateSchemaValidationError.class)
                .hasMessageContaining("cannot infer install path");
        assertThatThrownBy(() -> service.update("sk-1", map("source_id", "skillhub")))
                .isInstanceOf(TemplateSchemaValidationError.class)
                .hasMessageContaining("provider path requires source_id and version_id");
        verify(push, never()).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
        assertThat(handler.updated).isEmpty();
    }
}
