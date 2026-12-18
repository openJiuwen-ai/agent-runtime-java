/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/**
 * Port of manager_server/tests/unit_tests/manager/test_skill_prebuilt_template_ref.py and
 * test_template_ref_slot_contract.py plus the normalisation rules of manager_server/infrastructure/template_ref.py.
 *
 * @since 2026-12-18
 */
class TemplateRefTest {
    @Test
    void normalizeTemplateRef_skillSlots_keptAndServiceConfigDropped() {
        // Given
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("skill_prebuilt", List.of("tpl-c"));
        raw.put("skill_whitelist", List.of("old-1"));
        raw.put("default_model", List.of("mdl-1"));
        raw.put("service_config", List.of("svc-1"));

        // When
        Map<String, List<String>> out = TemplateRef.normalizeTemplateRef(raw);

        // Then
        assertThat(out.get("skill_prebuilt")).containsExactly("tpl-c");
        assertThat(out.get("skill_whitelist")).containsExactly("old-1");
        assertThat(out.get("default_model")).containsExactly("mdl-1");
        assertThat(out).doesNotContainKey("service_config");
    }

    @Test
    void normalizeTemplateRef_legacyStringsAndDuplicates_normalized() {
        // Given: historical single-string slots, blanks, None entries and duplicates
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put(" mcp ", Arrays.asList(" a ", null, "b", "a", ""));
        raw.put("skill_prebuilt", " tpl ");
        raw.put("a2ui", "  ");
        raw.put("", List.of("x"));
        raw.put("advanced_config", null);

        // When
        Map<String, List<String>> out = TemplateRef.normalizeTemplateRef(raw);

        // Then
        assertThat(out).containsOnlyKeys("mcp", "skill_prebuilt");
        assertThat(out.get("mcp")).containsExactly("a", "b");
        assertThat(out.get("skill_prebuilt")).containsExactly("tpl");
        assertThat(new ArrayList<>(out.keySet())).containsExactly("mcp", "skill_prebuilt");
    }

    @Test
    void normalizeTemplateRef_nullOrNonObject_handled() {
        // Given / When / Then
        assertThat(TemplateRef.normalizeTemplateRef(null)).isEmpty();
        assertThat(TemplateRef.normalizeTemplateRefOptional(null)).isNull();
        assertThatThrownBy(() -> TemplateRef.normalizeTemplateRef(List.of("x")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("template_ref must be a JSON object");
    }

    @Test
    void normalizeTemplateRef_singleValueSlotWithTwoRefs_throws() {
        // Given
        String slot = TemplateRef.SINGLE_VALUE_TEMPLATE_REF_SLOTS.iterator().next();
        Map<String, Object> raw = Map.of(slot, List.of("a", "b"));

        // When / Then
        assertThatThrownBy(() -> TemplateRef.normalizeTemplateRef(raw))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("template_ref slot '" + slot + "' allows at most one reference, got 2");
    }

    @Test
    void mergeTemplateRef_patchSlots_replaceWholeSlot() {
        // Given
        Map<String, List<String>> base = new LinkedHashMap<>();
        base.put("mcp", List.of("a", "b"));
        base.put("skill_prebuilt", List.of("s"));

        // When
        Map<String, List<String>> merged = TemplateRef.mergeTemplateRef(base, Map.of("mcp", List.of("c")));

        // Then
        assertThat(merged.get("mcp")).containsExactly("c");
        assertThat(merged.get("skill_prebuilt")).containsExactly("s");
    }

    @Test
    void applyTemplateRefToUpdates_legacyFlatKeys_dropped() {
        // Given
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("name", "n");
        updates.put("mcp", List.of("legacy"));
        updates.put("template_ref", Map.of("mcp", "x"));

        // When
        Map<String, Object> out = TemplateRef.applyTemplateRefToUpdates(updates);

        // Then
        assertThat(out).containsOnlyKeys("name", "template_ref");
        assertThat(out.get("template_ref")).isEqualTo(Map.of("mcp", List.of("x")));
        assertThat(TemplateRef.applyTemplateRefToUpdates(Map.of("mcp", List.of("legacy"), "name", "n")))
            .containsOnlyKeys("name");
    }

    @Test
    void readTemplateRefFromRow_missingOrNonMapColumn_returnsEmpty() {
        // Given / When / Then
        assertThat(TemplateRef.readTemplateRefFromRow(Map.of("template_ref", Map.of("mcp", List.of("a")))))
            .isEqualTo(Map.of("mcp", List.of("a")));
        assertThat(TemplateRef.readTemplateRefFromRow(Map.of("template_ref", "x"))).isEmpty();
        assertThat(TemplateRef.readTemplateRefFromRow(Map.of())).isEmpty();
    }

    private static Set<String> typescriptStringSet(String source, String constant) {
        Matcher match = Pattern.compile("export const " + constant
            + " = (?:new Set<string>\\()?\\[(.*?)\\](?:\\)| as const);", Pattern.DOTALL).matcher(source);
        assertThat(match.find()).as("could not parse %s", constant).isTrue();
        Set<String> out = new HashSet<>();
        Matcher item = Pattern.compile("['\"]([^'\"]+)['\"]").matcher(match.group(1));
        while (item.find()) {
            out.add(item.group(1));
        }
        return out;
    }

    @Test
    void templateRefSlots_frontendSerializer_matchesBackendContract() throws IOException {
        // Given: the frontend serializer shipped with manager-web (module dir is the working directory)
        Path source = Path.of("..", "manager-web", "frontend", "src", "utils", "templateRef.ts");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(source));
        String text = Files.readString(source, StandardCharsets.UTF_8);

        // When / Then (test_frontend_and_backend_template_ref_slots_match)
        assertThat(typescriptStringSet(text, "TEMPLATE_REF_SLOTS"))
            .isEqualTo(Set.copyOf(TemplateSlotSchemas.TEMPLATE_REF_SLOTS));
        assertThat(typescriptStringSet(text, "SINGLE_VALUE_TEMPLATE_REF_SLOTS"))
            .isEqualTo(Set.copyOf(TemplateSlotSchemas.SINGLE_VALUE_TEMPLATE_REF_SLOTS));
        // The Python test hard-codes {default_model, skill_prebuilt, extension_config, mcp}; that list is stale
        // upstream (both the frontend and the backend also treat source_config as multi-value), so the contract
        // is checked as "every slot that is not single-value".
        Set<String> multi = new HashSet<>(TemplateSlotSchemas.TEMPLATE_REF_SLOTS);
        multi.removeAll(TemplateSlotSchemas.SINGLE_VALUE_TEMPLATE_REF_SLOTS);
        assertThat(typescriptStringSet(text, "MULTI_VALUE_TEMPLATE_REF_SLOTS")).isEqualTo(multi)
            .contains("default_model", "skill_prebuilt", "extension_config", "mcp");
        assertThat(TemplateSlotSchemas.SINGLE_VALUE_TEMPLATE_REF_SLOTS).doesNotContain("default_model");
    }
}
