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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.manager.server.schemas.SourceConfigTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateOut;
import com.openjiuwen.manager.server.schemas.SourceConfigTemplateUpdateBody;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_source_config_display_name.py (plaza display-name rules) and of the
 * source-config case of test_template_disable_guard.py (disabling a referenced template is rejected before any
 * gateway push or DB write).
 *
 * @since 2026-12-18
 */
class SourceConfigTemplateServiceTest {
    private static final String TABLE = "source_config_template";

    private final PushTemplateToGateway push = mock(PushTemplateToGateway.class);

    private static Map<String, Object> entry(Object... overrides) {
        Map<String, Object> base = map(
                "source_id", "openjiuwen-hub",
                "provider_type", "openjiuwen-hub",
                "download_policy", map("allowed_hosts", List.of("example.com")),
                "options", map());
        return with(base, overrides);
    }

    private static Map<String, Object> templateRow(String templateId, Map<String, Object> sourceEntry) {
        return map(
                "template_id", templateId,
                "template_name", "连接器源",
                "description", null,
                "kind", "connector",
                "enabled", true,
                "source_entry", sourceEntry,
                "data", null,
                "created_at", null,
                "updated_at", null);
    }

    private SourceConfigTemplateService service(MemoryDbHandler handler) {
        return new SourceConfigTemplateService(handler, push);
    }

    @Test
    void effectivePlazaDisplayName_explicitOption_usesStrippedOption() {
        // Given / When / Then
        assertThat(SourceConfigTemplate.effectivePlazaDisplayName(
                entry("options", map("display_name", " 连接器源1 ")), "connector")).isEqualTo("连接器源1");
    }

    @Test
    void effectivePlazaDisplayName_noOption_fallsBackToProviderDefault() {
        // Given / When / Then
        assertThat(SourceConfigTemplate.effectivePlazaDisplayName(entry("options", map()), "connector"))
                .isEqualTo("OpenJiuwen Hub");
        assertThat(SourceConfigTemplate.effectivePlazaDisplayName(
                entry("source_id", "swarmskillhub", "provider_type", "swarmskillhub", "options", map()), "skill"))
                .isEqualTo("SwarmSkillHub");
    }

    @Test
    void effectivePlazaDisplayName_unknownProvider_fallsBackToSourceId() {
        // Given / When / Then
        assertThat(SourceConfigTemplate.effectivePlazaDisplayName(
                entry("source_id", "custom-src", "provider_type", "custom-provider", "options", map()), "plugin"))
                .isEqualTo("custom-src");
        assertThat(SourceConfigTemplate.effectivePlazaDisplayName("not-a-dict", "plugin")).isEmpty();
    }

    @Test
    void assertExplicitDisplayName_missingOption_throws() {
        // Given / When / Then
        assertThatThrownBy(() -> SourceConfigTemplate.assertExplicitDisplayName(entry("options", map())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("options.display_name is required");
        SourceConfigTemplate.assertExplicitDisplayName(entry("options", map("display_name", "连接器源1")));
    }

    @Test
    void create_duplicateEffectiveDisplayName_rejected() {
        // Given: the existing template shows the provider default "OpenJiuwen Hub"
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed(TABLE, templateRow("t-existing", entry("options", map())));
        SourceConfigTemplateCreateBody body = SourceConfigTemplateCreateBody.modelValidate(map(
                "template_name", "新源", "kind", "connector",
                "source_entry", entry("source_id", "openjiuwen-hub1",
                        "options", map("display_name", "openjiuwen hub"))));

        // When / Then
        assertThatThrownBy(() -> service(handler).create(body))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("plaza display name conflicts with an enabled source config template of the same kind: "
                        + "display_name='openjiuwen hub', conflict_template='连接器源', "
                        + "conflict_source_id=openjiuwen-hub");
        assertThat(handler.created).isEmpty();
    }

    @Test
    void create_distinctDisplayName_created() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed(TABLE, templateRow("t-existing", entry("options", map())));
        SourceConfigTemplateCreateBody body = SourceConfigTemplateCreateBody.modelValidate(map(
                "template_name", "新源", "kind", "connector",
                "source_entry", entry("source_id", "openjiuwen-hub1", "options", map("display_name", "连接器源1"))));

        // When
        SourceConfigTemplateOut out = service(handler).create(body);

        // Then
        assertThat(out.kind()).isEqualTo("connector");
        assertThat(handler.created).hasSize(1);
    }

    @Test
    void create_disabledTemplate_skipsUniquenessCheck() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed(TABLE, templateRow("t-existing", entry("options", map())));
        SourceConfigTemplateCreateBody body = SourceConfigTemplateCreateBody.modelValidate(map(
                "template_name", "新源", "kind", "connector", "enabled", false,
                "source_entry", entry("source_id", "openjiuwen-hub1",
                        "options", map("display_name", "OpenJiuwen Hub"))));

        // When
        service(handler).create(body);

        // Then
        assertThat(handler.created).hasSize(1);
    }

    @Test
    void update_sameTemplate_excludedFromUniquenessCheck() {
        // Given
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed(TABLE, templateRow("t-self", entry("options", map("display_name", "连接器源"))));

        // When
        service(handler).update("t-self", SourceConfigTemplateUpdateBody.modelValidate(map(
                "source_entry", entry("options", map("display_name", "连接器源")))));

        // Then
        assertThat(handler.updated).hasSize(1);
    }

    @Test
    void update_enableLegacyRowWithoutDisplayName_rejected() {
        // Given: a legacy disabled row without options.display_name
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed(TABLE, with(templateRow("t-legacy", entry("options", map())), "enabled", false));

        // When / Then
        assertThatThrownBy(() -> service(handler).update("t-legacy",
                SourceConfigTemplateUpdateBody.modelValidate(map("enabled", true))))
                .hasMessage("source_entry.options.display_name is required");
        verify(push, never()).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
    }

    @Test
    void update_disableReferenced_rejectedBeforePushAndDb() {
        // Given
        doThrow(new TemplateInUseError("agent_templates_referenced", 1,
                "cannot disable template: 1 template reference(s) exist, "
                        + "remove references from agent templates first"))
                .when(push).assertTemplateNotReferenced(any(), anyString(), anyString(), anyString());
        MemoryDbHandler handler = new MemoryDbHandler()
                .seed(TABLE, templateRow("src-tpl-1", entry("options", map("display_name", "源"))));

        // When / Then
        assertThatThrownBy(() -> service(handler).update("src-tpl-1",
                SourceConfigTemplateUpdateBody.modelValidate(map("enabled", false))))
                .isInstanceOfSatisfying(TemplateInUseError.class, err -> assertThat(err.getCount()).isEqualTo(1))
                .hasMessageContaining("cannot disable template");
        verify(push).assertTemplateNotReferenced(handler, "src-tpl-1", "source_config_templates", "disable");
        verify(push, never()).updateTemplateOnReferencingGateways(any(), anyString(), anyString(), anyMap());
        assertThat(handler.updated).isEmpty();
    }
}
