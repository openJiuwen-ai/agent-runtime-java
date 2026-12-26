/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unit tests for the in-place rewrite of the {@code permissions} section of {@code config.yaml}: what stays
 * as it was, what is rendered, and which documents are refused.
 */
class PermissionSectionWriterTest {
    @Test
    void theSectionIsReplacedAndEveryLineOutsideItStays() {
        String original = String.join("\n",
                "# gateway configuration",
                "models:",
                "  defaults:",
                "    - name: demo",
                "permissions:",
                "  tools:",
                "    bash: deny",
                "locale: zh-CN",
                "");

        String rewritten = PermissionSectionWriter.replace(original, Map.of("tools", Map.of("bash", "ask")));

        assertEquals(String.join("\n",
                "# gateway configuration",
                "models:",
                "  defaults:",
                "    - name: demo",
                "permissions:",
                "  tools:",
                "    bash: ask",
                "locale: zh-CN",
                ""), rewritten);
    }

    @Test
    void aDocumentWithoutTheSectionGetsItAppendedAfterABlankLine() {
        String rewritten = PermissionSectionWriter.replace("models:\n  defaults: []\n",
                Map.of("tools", Map.of("bash", "ask")));

        assertEquals("models:\n  defaults: []\n\npermissions:\n  tools:\n    bash: ask\n", rewritten);
    }

    @Test
    void anEmptySectionHasOnlyItsKeyLineReplaced() {
        String rewritten = PermissionSectionWriter.replace("models: {}\npermissions: {}\nlocale: en\n",
                Map.of("tools", Map.of("bash", "ask")));

        assertEquals("models: {}\npermissions:\n  tools:\n    bash: ask\nlocale: en\n", rewritten);
    }

    @Test
    void anEmptyReplacementKeepsTheKeyWithAnEmptyMapping() {
        String rewritten = PermissionSectionWriter.replace("permissions:\n  tools:\n    bash: deny\n",
                Map.of());

        assertEquals("permissions: {}\n", rewritten);
    }

    @Test
    void aCommentBlockAboveTheNextKeyStaysWithThatKey() {
        String original = String.join("\n",
                "permissions:",
                "  tools:",
                "    bash: deny",
                "",
                "# the language of the answers",
                "locale: zh-CN",
                "");

        String rewritten = PermissionSectionWriter.replace(original, Map.of("tools", Map.of("bash", "allow")));

        assertEquals(String.join("\n",
                "permissions:",
                "  tools:",
                "    bash: allow",
                "",
                "# the language of the answers",
                "locale: zh-CN",
                ""), rewritten);
    }

    @Test
    void rulesRenderAsBlockStyleItemsAndReloadAsTheSameMaps() {
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("id", "ui_rule_1");
        rule.put("tools", List.of("bash"));
        rule.put("pattern", "rm -rf");
        rule.put("severity", "HIGH");
        rule.put("action", "ask");

        String rewritten = PermissionSectionWriter.replace("permissions: {}\n",
                Map.of("rules", List.of(rule)));

        assertEquals(String.join("\n",
                "permissions:",
                "  rules:",
                "    - id: ui_rule_1",
                "      tools:",
                "        - bash",
                "      pattern: rm -rf",
                "      severity: HIGH",
                "      action: ask",
                ""), rewritten);
        Object reloaded = new Yaml(new LoaderOptions()).load(rewritten);
        @SuppressWarnings("unchecked")
        Map<String, Object> section = (Map<String, Object>) ((Map<?, ?>) reloaded).get("permissions");
        assertEquals(List.of(rule), section.get("rules"));
    }

    @Test
    void aDefaultValueIsQuotedSoItReloadsAsAString() {
        String rewritten = PermissionSectionWriter.replace("permissions: {}\n",
                Map.of("defaults", Map.of("*", "ask")));

        // A bare asterisk would be a YAML alias; quoted, it reloads as the key "*".
        Object reloaded = new Yaml(new LoaderOptions()).load(rewritten);
        @SuppressWarnings("unchecked")
        Map<String, Object> section = (Map<String, Object>) ((Map<?, ?>) reloaded).get("permissions");
        assertEquals(Map.of("*", "ask"), section.get("defaults"));
    }

    @Test
    void aCarriageReturnLineEndingIsKept() {
        String rewritten = PermissionSectionWriter.replace("models: {}\r\npermissions: {}\r\n",
                Map.of("tools", Map.of("bash", "ask")));

        assertEquals("models: {}\r\npermissions:\r\n  tools:\r\n    bash: ask\r\n", rewritten);
    }

    @Test
    void aDocumentThatIsNotAMappingIsRefused() {
        assertThrows(ConfigWriteException.class,
                () -> PermissionSectionWriter.replace("- a\n- b\n", Map.of("tools", Map.of())));
    }

    @Test
    void aSectionWithAnAnchorIsRefused() {
        String anchored = "permissions:\n  tools: &base\n    bash: deny\n";

        assertThrows(ConfigWriteException.class,
                () -> PermissionSectionWriter.replace(anchored, Map.of("tools", Map.of("bash", "ask"))));
    }

    @Test
    void aSectionInFlowStyleIsRefused() {
        String flow = "permissions: {tools: {bash: deny}}\n";

        assertThrows(ConfigWriteException.class,
                () -> PermissionSectionWriter.replace(flow, Map.of("tools", Map.of("bash", "ask"))));
    }

    @Test
    void sectionOfReadsTheSectionAloneAndIsOtherwiseEmpty() {
        Map<String, Object> section = PermissionSectionWriter.sectionOf(
                "models:\n  defaults: []\npermissions:\n  tools:\n    bash: deny\n");

        assertEquals(Map.of("tools", Map.of("bash", "deny")), section);
        assertTrue(PermissionSectionWriter.sectionOf("models: {}\n").isEmpty());
        assertTrue(PermissionSectionWriter.sectionOf("").isEmpty());
    }

    @Test
    void sectionOfRefusesTextThatIsNotValidYaml() {
        assertThrows(ConfigWriteException.class,
                () -> PermissionSectionWriter.sectionOf("permissions: [unclosed\n"));
    }
}
