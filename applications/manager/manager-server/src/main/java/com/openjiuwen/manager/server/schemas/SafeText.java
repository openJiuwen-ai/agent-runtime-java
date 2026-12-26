/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Port of manager_server/schemas/safe_text.py.
 *
 * <p>Unified safety check for free-text fields of templates and policies: rejects XSS and typical SQL injection
 * fragments. Failures throw {@link IllegalArgumentException} carrying the exact Python {@code ValueError} message.
 * The Pydantic mixin {@code SafeTextMixin} is ported as the interface {@link SafeTextMixin}.
 *
 * @since 2026-12-18
 */
public final class SafeText {
    /**
     * Top-level field names (snake_case wire names) covered by the unified check: display names and identifiers;
     * {@code api_key}, URLs, paths and JSON blobs are deliberately excluded.
     */
    public static final Set<String> SAFE_TEXT_FIELD_NAMES = Collections.unmodifiableSet(new LinkedHashSet<>(List.of(
        "template_name",
        "policy_name",
        "policy_desc",
        "description",
        "namespace",
        "pod_name",
        "skill_id",
        "model_id",
        "model_provider",
        "agent_runtime")));

    private static final int FLAGS = Pattern.UNICODE_CHARACTER_CLASS;

    /** Control characters (tab, newline and carriage return are allowed). */
    private static final Pattern CONTROL_RE = Pattern.compile("[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f]");

    /** HTML tags. */
    private static final Pattern HTML_TAG_RE = Pattern.compile("<[^>]*>");

    /** Script URIs. */
    private static final Pattern SCRIPT_URI_RE = Pattern.compile(
        "\\b(javascript|vbscript|data\\s*:\\s*text\\s*/\\s*html)\\s*:", FLAGS | Pattern.CASE_INSENSITIVE);

    /** Inline event handlers such as {@code onclick=}. */
    private static final Pattern EVENT_HANDLER_RE = Pattern.compile(
        "\\bon[a-z]+\\s*=", FLAGS | Pattern.CASE_INSENSITIVE);

    /** Typical SQL injection fragments (written so that plain English such as "select a model" is not hit). */
    private static final Pattern SQLI_RE = Pattern.compile(
        "("
            + "'\\s*(or|and)\\s+('?\\d+'?\\s*=\\s*'?\\d+'?|true|false)"
            + "|;\\s*(drop|delete|update|insert|alter|truncate|exec|execute|create)\\b"
            + "|\\bunion\\b\\s+(all\\s+)?\\bselect\\b"
            + "|/\\*"
            + "|\\*/"
            + "|('|;)(\\s)*--"
            + "|\\bxp_cmdshell\\b"
            + "|\\binformation_schema\\b"
            + ")",
        FLAGS | Pattern.CASE_INSENSITIVE);

    private SafeText() {
    }

    /**
     * Tells whether the string contains no XSS or typical SQL injection fragment.
     *
     * @param value text to check
     * @return {@code true} when {@link #assertSafeText(String)} would accept it
     */
    public static boolean isSafeText(String value) {
        try {
            assertSafeText(value);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /**
     * Validates free text; throws when a malicious fragment is found.
     *
     * @param value text to check
     * @return the same value
     * @throws IllegalArgumentException with the Python error message when the text is unsafe
     */
    public static String assertSafeText(String value) {
        if (CONTROL_RE.matcher(value).find()) {
            throw new IllegalArgumentException("contains illegal control characters");
        }
        if (value.contains("<") || value.contains(">") || HTML_TAG_RE.matcher(value).find()) {
            throw new IllegalArgumentException("HTML / script content is not allowed");
        }
        if (SCRIPT_URI_RE.matcher(value).find() || EVENT_HANDLER_RE.matcher(value).find()) {
            throw new IllegalArgumentException("unsafe script URI or event handler is not allowed");
        }
        if (SQLI_RE.matcher(value).find()) {
            throw new IllegalArgumentException("potentially malicious SQL fragment is not allowed");
        }
        return value;
    }

    private static void checkValue(Object value) {
        if (value instanceof String text) {
            assertSafeText(text);
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String text) {
                    assertSafeText(text);
                }
            }
        }
    }

    /**
     * Applies the unified check to the safe-text fields of a request model.
     *
     * <p>Python only checks fields in {@code model_fields_set}; unset fields hold safe defaults (or {@code None}),
     * so checking every non-null value is equivalent. The model may be a record, a bean with getters, or a
     * {@code Map} keyed by snake_case wire names. {@code hook_config.handler} is checked when {@code hook_config} is
     * a model with a string {@code handler} (as in Python, a plain dict {@code hook_config} is not inspected).
     *
     * @param model the request model
     * @throws IllegalArgumentException with the Python error message when a field is unsafe
     */
    public static void enforceSafeTextOnModel(Object model) {
        if (model == null) {
            return;
        }
        for (String name : SAFE_TEXT_FIELD_NAMES) {
            readField(model, name).ifPresent(SafeText::checkValue);
        }
        Optional<Object> hook = readField(model, "hook_config");
        if (hook.isPresent() && !(hook.get() instanceof Map<?, ?>)) {
            Optional<Object> handler = readField(hook.get(), "handler");
            if (handler.isPresent() && handler.get() instanceof String text) {
                assertSafeText(text);
            }
        }
    }

    /**
     * Reads an attribute by its snake_case Python name, like {@code getattr(model, name, None)}.
     *
     * @param model record, bean or map
     * @param snakeName Python attribute name
     * @return the non-null value, or empty when missing or null
     */
    static Optional<Object> readField(Object model, String snakeName) {
        if (model instanceof Map<?, ?> map) {
            return Optional.ofNullable(map.get(snakeName));
        }
        String camel = snakeToCamel(snakeName);
        Class<?> type = model.getClass();
        if (type.isRecord()) {
            for (RecordComponent component : type.getRecordComponents()) {
                if (component.getName().equals(camel)) {
                    return invoke(component.getAccessor(), model);
                }
            }
            return Optional.empty();
        }
        String pascal = Character.toUpperCase(camel.charAt(0)) + camel.substring(1);
        for (String candidate : List.of(camel, "get" + pascal, "is" + pascal)) {
            try {
                Method method = type.getMethod(candidate);
                if (!Modifier.isStatic(method.getModifiers())) {
                    return invoke(method, model);
                }
            } catch (NoSuchMethodException ex) {
                // Not this accessor style; try the next candidate.
                continue;
            }
        }
        return Optional.empty();
    }

    private static Optional<Object> invoke(Method accessor, Object target) {
        try {
            accessor.setAccessible(true);
            return Optional.ofNullable(accessor.invoke(target));
        } catch (IllegalAccessException ex) {
            throw new IllegalStateException("cannot read " + accessor.getName(), ex);
        } catch (InvocationTargetException ex) {
            throw new IllegalStateException("cannot read " + accessor.getName(), ex.getCause());
        }
    }

    private static String snakeToCamel(String snake) {
        StringBuilder out = new StringBuilder(snake.length());
        boolean upper = false;
        for (char ch : snake.toCharArray()) {
            if (ch == '_') {
                upper = true;
            } else {
                out.append(upper ? Character.toUpperCase(ch) : ch);
                upper = false;
            }
        }
        return out.toString();
    }
}
