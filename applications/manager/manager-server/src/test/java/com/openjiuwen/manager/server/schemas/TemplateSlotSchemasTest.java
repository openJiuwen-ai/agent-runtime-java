/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of tests/unit_tests/manager/test_template_ref_slot_contract.py: the frontend serializer
 * ({@code manager-web/frontend/src/utils/templateRef.ts}) and the backend template-ref slot sets stay aligned.
 *
 * @since 2026-12-18
 */
class TemplateSlotSchemasTest {
    /**
     * Frontend MULTI_VALUE slots must equal the backend "not single value" slots; default_model is multi-select.
     * The Python test hard-codes four slots and misses {@code source_config}, which both the Python frontend and
     * the Python backend treat as multi-valued (the upstream test is stale against its own sources); the set below
     * is the one the Python sources define.
     */
    private static final Set<String> EXPECTED_MULTI_VALUE_SLOTS =
        Set.of("default_model", "skill_prebuilt", "extension_config", "mcp", "source_config");

    private static Set<String> typescriptStringSet(String source, String constant) {
        Matcher match = Pattern.compile(
            "export const " + constant + " = (?:new Set<string>\\()?\\[(.*?)\\](?:\\)| as const);",
            Pattern.DOTALL).matcher(source);
        assertThat(match.find()).as("could not parse %s", constant).isTrue();
        Set<String> out = new TreeSet<>();
        Matcher item = Pattern.compile("['\"]([^'\"]+)['\"]").matcher(match.group(1));
        while (item.find()) {
            out.add(item.group(1));
        }
        return out;
    }

    @Test
    void slots_frontendAndBackend_match() throws IOException {
        // Given the frontend source (tests run with the module directory as working directory)
        Path file = Path.of("..", "manager-web", "frontend", "src", "utils", "templateRef.ts");
        String source = Files.readString(file, StandardCharsets.UTF_8);

        // Then the slot sets agree
        assertThat(typescriptStringSet(source, "TEMPLATE_REF_SLOTS"))
            .isEqualTo(new TreeSet<>(TemplateSlotSchemas.TEMPLATE_REF_SLOTS));
        assertThat(typescriptStringSet(source, "SINGLE_VALUE_TEMPLATE_REF_SLOTS"))
            .isEqualTo(new TreeSet<>(TemplateSlotSchemas.SINGLE_VALUE_TEMPLATE_REF_SLOTS));
        assertThat(typescriptStringSet(source, "MULTI_VALUE_TEMPLATE_REF_SLOTS"))
            .isEqualTo(new TreeSet<>(EXPECTED_MULTI_VALUE_SLOTS));
        assertThat(TemplateSlotSchemas.SINGLE_VALUE_TEMPLATE_REF_SLOTS).doesNotContain("default_model");
    }

    @Test
    void slots_backendSets_matchPythonConstants() {
        assertThat(TemplateSlotSchemas.TEMPLATE_REF_SLOTS).containsExactly(
            "default_model", "video_model", "audio_model", "vision_model", "image_gen_model", "skill_prebuilt",
            "extension_config", "mcp", "source_config", "embedding_model", "permissions", "execution_guard",
            "advanced_config", "a2ui", "recommendation", "react", "a2a_access_policy", "expert_package");
        assertThat(TemplateSlotSchemas.SINGLE_VALUE_TEMPLATE_REF_SLOTS).containsExactlyInAnyOrder(
            "video_model", "audio_model", "vision_model", "image_gen_model", "embedding_model", "permissions",
            "execution_guard", "advanced_config", "a2ui", "recommendation", "react", "a2a_access_policy",
            "expert_package");
        Set<String> multi = new TreeSet<>(TemplateSlotSchemas.TEMPLATE_REF_SLOTS);
        multi.removeAll(TemplateSlotSchemas.SINGLE_VALUE_TEMPLATE_REF_SLOTS);
        assertThat(multi).isEqualTo(new TreeSet<>(EXPECTED_MULTI_VALUE_SLOTS));
    }
}
