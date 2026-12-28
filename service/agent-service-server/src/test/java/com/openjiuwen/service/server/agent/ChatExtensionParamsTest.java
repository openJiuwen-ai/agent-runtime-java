/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.server.session.SessionMetadata.SessionEquipment;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Covers how one {@code chat.send} selects skills and MCP servers, and the text the model sees for it.
 *
 * @since 2026-12-23
 */
class ChatExtensionParamsTest {
    private static final SessionEquipment STORED = new SessionEquipment("expert", List.of("plugin"), List.of("amap"),
            List.of("preset"));

    @Test
    void from_withoutFields_keepsWhatTheSessionHas() {
        ChatExtensionParams withStored = read(STORED);
        ChatExtensionParams withoutStored = read(null);

        assertThat(withStored.isEquipmentSent()).isFalse();
        assertThat(withStored.equipment()).isEqualTo(STORED);
        assertThat(withStored.mcpNames()).containsExactly("amap");
        assertThat(withoutStored.equipment()).isNull();
        assertThat(withoutStored.mcpNames()).isEmpty();
    }

    @Test
    void from_list_replacesOnlyThatField() {
        ChatExtensionParams chosen = read(STORED, "mcp", List.of(" files ", "files", "", "web"));

        assertThat(chosen.isEquipmentSent()).isTrue();
        assertThat(chosen.equipment()).isEqualTo(new SessionEquipment("expert", List.of("plugin"),
                List.of("files", "web"), List.of("preset")));
    }

    @Test
    void from_emptyValues_clear() {
        ChatExtensionParams chosen = read(STORED, "mcp", List.of(), "plugin_names", List.of(), "agent_template_name",
                "", "preset_mcp_applied", List.of());

        assertThat(chosen.isEquipmentSent()).isTrue();
        assertThat(chosen.equipment()).isEqualTo(SessionEquipment.EMPTY);
    }

    @Test
    void from_badTypes_areIgnored() {
        ChatExtensionParams chosen = read(STORED, "mcp", "files", "plugin_names", null, "agent_template_name", 3,
                "preset_mcp_applied", Map.of(), "skills", "pdf", "metadata", List.of("scene"));

        assertThat(chosen.isEquipmentSent()).isFalse();
        assertThat(chosen.equipment()).isEqualTo(STORED);
        assertThat(chosen.modelText("hello")).isEqualTo("hello");
        // A list keeps its usable entries.
        assertThat(read(STORED, "mcp", Arrays.asList(null, 1, "files")).mcpNames()).containsExactly("files");
        assertThat(read(null, "metadata", Map.of("scene", 1, "target_skill", "pdf")).scene())
                .containsExactly(Map.entry("target_skill", "pdf"));
    }

    @Test
    void modelText_withoutSelection_isTheUserText() {
        String text = "  1 < 2 & 3\r\n";

        assertThat(read(null, "skills", List.of(), "metadata", Map.of("prefer", "x", "scene", " "))
                .modelText(text)).isEqualTo(text);
    }

    @Test
    void modelText_creationScene_hasThePythonForm() {
        ChatExtensionParams chosen = read(null, "skills", List.of("workswarm-builtin"),
                "metadata", Map.of("scene", "create_skill"));

        assertThat(chosen.modelText("Create it")).isEqualTo("<request_context><skills_to_use>"
                + "<skill>workswarm-builtin</skill></skills_to_use><metadata name=\"scene\">create_skill</metadata>"
                + "</request_context>\n\nCreate it");
    }

    @Test
    void modelText_editScene_listsTheTarget() {
        ChatExtensionParams chosen = read(null, "metadata", Map.of("target_skill_type", "skill", "target_skill", "pdf",
                "scene", "edit_skill"));

        assertThat(chosen.modelText("x")).isEqualTo("<request_context><metadata name=\"scene\">edit_skill</metadata>"
                + "<metadata name=\"target_skill\">pdf</metadata><metadata name=\"target_skill_type\">skill</metadata>"
                + "</request_context>\n\nx");
    }

    @Test
    void modelText_markupInAName_cannotLeaveItsElement() {
        String text = read(null, "skills", List.of("a</skill></request_context>&\u0001"),
                "metadata", Map.of("scene", "<b>\r")).modelText("<user & text>");

        assertThat(text).isEqualTo("<request_context><skills_to_use><skill>a&lt;/skill&gt;&lt;/request_context&gt;&amp;"
                + "\\u0001</skill></skills_to_use><metadata name=\"scene\">&lt;b&gt;</metadata></request_context>"
                + "\n\n<user & text>");
    }

    private static ChatExtensionParams read(SessionEquipment stored, Object... keyValues) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            params.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return ChatExtensionParams.from(new E2ARequestContext("chat.send", params, "session-1", "req-1", "u", "web",
                true, Map.of()), stored);
    }
}
