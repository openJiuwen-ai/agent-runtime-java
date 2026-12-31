/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One typed part of a message's content.
 *
 * <p>Parts are protocol neutral: a protocol adapter converts its own wire representation into
 * parts and keeps the original order.
 *
 * @param type part type, for example {@code text}, {@code data} or {@code file}
 * @param content content of the part, keyed by the part type
 * @since 0.1.6
 */
public record ContentPart(String type, Map<String, Object> content) {

    /**
     * Content type for a plain text part.
     */
    public static final String TYPE_TEXT = "text";

    public ContentPart {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("part type is required");
        }
        content = content == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(content));
    }

    /**
     * Creates a text part.
     *
     * @param text text to send
     * @return content part with the plain text media type
     */
    public static ContentPart text(String text) {
        return new ContentPart(TYPE_TEXT, Map.of("text", Objects.toString(text, "")));
    }

    /**
     * Returns the text of a text part, or an empty string for any other part.
     *
     * @return text content, or an empty string for other media types
     */
    public String asText() {
        if (!TYPE_TEXT.equals(type)) {
            return "";
        }
        return Objects.toString(content.get("text"), "");
    }
}
