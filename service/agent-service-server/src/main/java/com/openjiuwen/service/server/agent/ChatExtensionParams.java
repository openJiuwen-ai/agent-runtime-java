/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.server.session.SessionMetadata.SessionEquipment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What one {@code chat.send} says about skills and MCP servers.
 *
 * <p>The equipment belongs to the session: a field the client left out keeps the stored value, an empty value clears
 * it. The skills and the scene belong to this message only. A field of the wrong type is ignored with a warning, as if
 * it had not been sent; a chat message is not refused because of it.
 *
 * @param equipment equipment after this message, {@code null} when neither the session nor the message has any
 * @param isEquipmentSent whether the message carried at least one usable equipment field
 * @param skills names of the skills chosen for this message
 * @param scene skill creation fields of this message, in the order the model sees them
 * @since 2026-12-23
 */
record ChatExtensionParams(SessionEquipment equipment, boolean isEquipmentSent, List<String> skills,
        Map<String, String> scene) {

    private static final Logger log = LoggerFactory.getLogger(ChatExtensionParams.class);
    private static final String KEY_SKILLS = "skills";
    private static final String KEY_METADATA = "metadata";
    private static final List<String> SCENE_KEYS = List.of("scene", "target_skill", "target_skill_type");

    /**
     * Reads the fields of one message.
     *
     * @param request the {@code chat.send} request
     * @param stored equipment recorded for the session, may be {@code null}
     * @return the fields
     */
    static ChatExtensionParams from(E2ARequestContext request, SessionEquipment stored) {
        Map<String, Object> params = request.params();
        SessionEquipment base = stored == null ? SessionEquipment.EMPTY : stored;
        String template = usable(request, SessionEquipment.KEY_AGENT_TEMPLATE_NAME, String.class);
        List<String> plugins = names(request, SessionEquipment.KEY_PLUGIN_NAMES);
        List<String> mcp = names(request, SessionEquipment.KEY_MCP);
        List<String> presets = names(request, SessionEquipment.KEY_PRESET_MCP_APPLIED);
        boolean isSent = template != null || plugins != null || mcp != null || presets != null;
        SessionEquipment equipment = !isSent ? stored : new SessionEquipment(
                template == null ? base.agentTemplateName() : template,
                plugins == null ? base.pluginNames() : plugins,
                mcp == null ? base.mcp() : mcp,
                presets == null ? base.presetMcpApplied() : presets);
        List<String> skills = names(request, KEY_SKILLS);
        return new ChatExtensionParams(equipment, isSent, skills == null ? List.of() : skills,
                scene(request, params.get(KEY_METADATA)));
    }

    /**
     * Returns names of the MCP servers this turn uses.
     *
     * @return names of the MCP servers this turn uses
     */
    List<String> mcpNames() {
        return equipment == null ? List.of() : equipment.mcp();
    }

    /**
     * Builds the user message the model sees: the user's text, preceded by a block that names the chosen skills and the
     * scene. The block has the form Python writes, because the instructions of the shipped skills refer to it.
     *
     * @param userText text the user typed
     * @return the text for the model, the unchanged {@code userText} when the message chose nothing
     */
    String modelText(String userText) {
        if (skills.isEmpty() && scene.isEmpty()) {
            return userText;
        }
        StringBuilder block = new StringBuilder("<request_context>");
        if (!skills.isEmpty()) {
            block.append("<skills_to_use>");
            skills.forEach(skill -> block.append("<skill>").append(escape(skill)).append("</skill>"));
            block.append("</skills_to_use>");
        }
        scene.forEach((name, value) -> block.append("<metadata name=\"").append(name).append("\">")
                .append(escape(value)).append("</metadata>"));
        return block.append("</request_context>\n\n").append(userText).toString();
    }

    private static Map<String, String> scene(E2ARequestContext request, Object metadata) {
        Map<String, String> scene = new LinkedHashMap<>();
        if (metadata == null) {
            return scene;
        }
        if (!(metadata instanceof Map<?, ?> values)) {
            warnIgnored(request, KEY_METADATA);
            return scene;
        }
        for (String key : SCENE_KEYS) {
            Object value = values.get(key);
            if (value != null && !(value instanceof String)) {
                warnIgnored(request, KEY_METADATA + "." + key);
                continue;
            }
            String text = value == null ? "" : ((String) value).strip();
            if (!text.isEmpty()) {
                scene.put(key, text);
            }
        }
        return scene;
    }

    /**
     * Returns the usable names of a list, or {@code null} when the field is absent or not a list.
     *
     * @param request the request whose params are read
     * @param key the key of the list
     * @return the usable names of the list, or {@code null} when the field is absent or not a list
     */
    private static List<String> names(E2ARequestContext request, String key) {
        List<?> items = usable(request, key, List.class);
        if (items == null) {
            return null;
        }
        List<String> names = items.stream().filter(String.class::isInstance).map(String.class::cast)
                .map(String::strip).filter(name -> !name.isEmpty()).distinct().toList();
        if (!items.stream().allMatch(String.class::isInstance)) {
            warnIgnored(request, key + "[]");
        }
        return names;
    }

    private static <T> T usable(E2ARequestContext request, String key, Class<T> type) {
        if (!request.params().containsKey(key)) {
            return null;
        }
        Object value = request.params().get(key);
        if (!type.isInstance(value)) {
            warnIgnored(request, key);
            return null;
        }
        return type.cast(value);
    }

    private static void warnIgnored(E2ARequestContext request, String field) {
        log.warn("chat.send field has an unusable type and is ignored, field={} session_id={} request_id={}", field,
                request.sessionId(), request.requestId());
    }

    /**
     * Escapes text for XML. Control characters that XML 1.0 forbids are written as a backslash escape, as Python does.
     *
     * @param text the text that is escaped
     * @return the text with the characters XML forbids escaped
     */
    private static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '\r' -> out.append("&#13;");
                case '\t', '\n' -> out.append(ch);
                default -> {
                    if (ch < ' ') {
                        out.append(String.format("\\u%04x", (int) ch));
                    } else {
                        out.append(ch);
                    }
                }
            }
        }
        return out.toString();
    }
}
