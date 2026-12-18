/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_skill_prebuilt_schema.py (prebuilt skill template: provider / url install
 * path validation).
 *
 * @since 2026-12-18
 */
class SkillPrebuiltTemplateCreateBodyTest {
    private static Map<String, Object> payload(String... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            out.put(keyValues[i], keyValues[i + 1]);
        }
        return out;
    }

    private static String httpUrlOfLength(int n) {
        String prefix = "https://example.com/";
        return prefix + "a".repeat(n - prefix.length());
    }

    @Test
    void modelValidate_urlMode_acceptsPackageUrl() {
        SkillPrebuiltTemplateCreateBody body = SkillPrebuiltTemplateCreateBody.modelValidate(payload(
            "template_name", "weather", "skill_id", "search/weather",
            "package_url", "https://artifacts.example.com/skills/weather.zip"));
        assertThat(body.packageUrl()).startsWith("https://");
        assertThat(body.sourceId()).isNull();
    }

    @Test
    void modelValidate_providerMode_sourceAndVersion() {
        SkillPrebuiltTemplateCreateBody body = SkillPrebuiltTemplateCreateBody.modelValidate(payload(
            "template_name", "spi-skill", "skill_id", "crm/lead", "source_id", "skillhub", "version_id", "1.2.3"));
        assertThat(body.sourceId()).isEqualTo("skillhub");
        assertThat(body.versionId()).isEqualTo("1.2.3");
        assertThat(body.packageUrl()).isNull();
    }

    @Test
    void modelValidate_providerModePartialIds_rejected() {
        assertThatThrownBy(() -> SkillPrebuiltTemplateCreateBody.modelValidate(payload(
            "template_name", "bad", "skill_id", "x", "source_id", "skillhub")))
            .isInstanceOf(TemplateSchemaValidationError.class)
            .hasMessageContaining("provider path requires source_id and version_id");
    }

    @Test
    void modelValidate_neitherPath_rejected() {
        assertThatThrownBy(() -> SkillPrebuiltTemplateCreateBody.modelValidate(payload(
            "template_name", "empty", "skill_id", "x")))
            .isInstanceOf(TemplateSchemaValidationError.class)
            .hasMessageContaining("cannot infer install path");
    }

    @Test
    void modelValidate_bothPaths_providerAccepted() {
        SkillPrebuiltTemplateCreateBody body = SkillPrebuiltTemplateCreateBody.modelValidate(payload(
            "template_name", "both", "skill_id", "crm/lead",
            "package_url", "https://artifacts.example.com/skills/lead.zip",
            "source_id", "skillhub", "version_id", "2.0.0"));
        assertThat(body.sourceId()).isEqualTo("skillhub");
        assertThat(body.packageUrl()).isNotNull();
    }

    @Test
    void updateBody_blankPackageUrl_becomesNull() {
        // The console sends '' for an empty URL when editing an SPI template: it must become None, not a 422
        SkillPrebuiltTemplateUpdateBody body = SkillPrebuiltTemplateUpdateBody.modelValidate(payload(
            "template_name", "employment-rights-team", "skill_id", "c0f2e4ba2d7d4cb2b6050de03b92db5b",
            "source_id", "swarmskillhub", "version_id", "v1.0.0", "package_url", ""));
        assertThat(body.packageUrl()).isNull();
    }

    @Test
    void updateBody_whitespacePackageUrl_becomesNull() {
        assertThat(SkillPrebuiltTemplateUpdateBody.modelValidate(payload("package_url", "   ")).packageUrl())
            .isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://example.com/x.zip", "not-a-url", "https://", "http://"})
    void updateBody_invalidPackageUrl_rejected(String packageUrl) {
        assertThatThrownBy(() -> SkillPrebuiltTemplateUpdateBody.modelValidate(payload("package_url", packageUrl)))
            .isInstanceOf(TemplateSchemaValidationError.class)
            .hasMessageContaining("valid http");
    }

    @Test
    void updateBody_packageUrl2048Chars_accepted() {
        String url = httpUrlOfLength(2048);
        assertThat(url).hasSize(2048);
        assertThat(SkillPrebuiltTemplateUpdateBody.modelValidate(payload("package_url", url)).packageUrl())
            .isEqualTo(url);
    }

    @Test
    void updateBody_packageUrlOver2048Chars_rejected() {
        String url = httpUrlOfLength(2049);
        assertThat(url).hasSize(2049);
        assertThatThrownBy(() -> SkillPrebuiltTemplateUpdateBody.modelValidate(payload("package_url", url)))
            .isInstanceOf(TemplateSchemaValidationError.class)
            .hasMessageContaining("at most 2048");
    }
}
