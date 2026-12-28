/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads loosely typed values of hubs, templates and requests the way the Python kernel does.
 *
 * @since 2026-12-28
 */
final class HubValues {
    private static final Set<String> TRUE_TEXTS = Set.of("1", "true", "yes", "on");

    private HubValues() {
    }

    /**
     * Returns a value as text.
     *
     * @param value any value
     * @return the text without surrounding blanks, empty for null, {@code false} and zero
     */
    static String text(Object value) {
        return isTruthy(value) ? String.valueOf(value).strip() : "";
    }

    /**
     * Returns the first value that counts as given.
     *
     * @param values values by key
     * @param keys keys in order of preference
     * @return its text, empty when there is none
     */
    static String firstText(Map<?, ?> values, String... keys) {
        for (String key : keys) {
            String text = text(values.get(key));
            if (!text.isEmpty()) {
                return text;
            }
        }
        return "";
    }

    /**
     * Returns the value of the first key, or that of the second one when the first is absent.
     *
     * @param values values by key
     * @param key preferred key; it wins also when its value is null
     * @param otherKey key to read when {@code key} is absent
     * @return the value, may be null
     */
    static Object either(Map<?, ?> values, String key, String otherKey) {
        return values.containsKey(key) ? values.get(key) : values.get(otherKey);
    }

    /**
     * Reads a flag that may arrive as text.
     *
     * @param value the value
     * @param isSetByDefault result for null
     * @return the flag
     */
    static boolean flag(Object value, boolean isSetByDefault) {
        if (value == null) {
            return isSetByDefault;
        }
        return value instanceof Boolean isSet ? isSet : TRUE_TEXTS.contains(text(value).toLowerCase(Locale.ROOT));
    }

    /**
     * Reads a whole number.
     *
     * @param value a number, also as text
     * @return the number, without its fraction
     * @throws NumberFormatException when the value is no number
     */
    static long integer(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(value instanceof String text ? text.strip() : "");
    }

    /**
     * Tells whether Python takes a value for true.
     *
     * @param value any value
     * @return false for null, {@code false}, zero and everything empty
     */
    static boolean isTruthy(Object value) {
        if (value instanceof Boolean isSet) {
            return isSet;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0;
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        if (value instanceof Iterable<?> values) {
            return values.iterator().hasNext();
        }
        return value != null && !"".equals(value);
    }
}
