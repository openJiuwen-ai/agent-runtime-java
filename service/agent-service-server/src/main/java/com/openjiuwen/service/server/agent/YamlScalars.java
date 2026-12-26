/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import org.yaml.snakeyaml.Yaml;

import java.util.Map;

/**
 * Renders one scalar value the way it is written after {@code key:} in a block-style YAML document.
 *
 * <p>The value is unquoted only when YAML, reading it in the position of a mapping value, gives back
 * exactly the same string. Anything else is single-quoted: {@code ${API_KEY}}, a number- or boolean-looking
 * name, a value with {@code " #"} inside, which would otherwise start a comment. Numbers and booleans are
 * written as they are. A string with a line break is double-quoted, as only that style can carry one.
 *
 * <p>Shared by the two line-level editors of {@code config.yaml}: the one for {@code models.defaults} and
 * the one for the {@code permissions} section.
 *
 * @since 2026-12-24
 */
final class YamlScalars {
    /** Loads a candidate value in the position of a mapping value to find out whether YAML reads it back unchanged. */
    private static final Yaml PLAIN_CHECKER = new Yaml();

    private YamlScalars() {
    }

    /**
     * Renders one scalar value.
     *
     * @param value a string, number or boolean
     * @return the text to write after the key's colon
     * @throws ConfigWriteException when the value is of a type that cannot be written as a scalar
     */
    static String format(Object value) {
        if (value instanceof Number || value instanceof Boolean) {
            return value.toString();
        }
        if (!(value instanceof String)) {
            throw new ConfigWriteException("unsupported scalar type: "
                + (value == null ? "null" : value.getClass().getName()));
        }
        String text = (String) value;
        if (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
            // A line break inside a single-quoted scalar is folded to a space; only the double-quoted
            // style can carry one.
            return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r\n", "\\n").replace("\r", "\\r").replace("\n", "\\n") + "\"";
        }
        if (isPlain(text)) {
            return text;
        }
        return "'" + text.replace("'", "''") + "'";
    }

    private static boolean isPlain(String text) {
        if (text.isEmpty()) {
            return false;
        }
        try {
            Object loaded = PLAIN_CHECKER.load("k: " + text);
            return loaded instanceof Map<?, ?> map && text.equals(map.get("k"));
        } catch (RuntimeException error) {
            return false;
        }
    }
}
