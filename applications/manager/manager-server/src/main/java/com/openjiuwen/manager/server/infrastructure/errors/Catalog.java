/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Port of manager_server/infrastructure/errors/catalog.py.
 *
 * <p>Business error codes ({@link ErrorCodes}) and their multi-language message catalog. Messages use Python
 * {@code str.format} placeholders ({@code {resource_id}}); a missing parameter keeps the placeholder verbatim
 * (Python {@code _SafeMap}) instead of failing.
 *
 * @since 2026-12-18
 */
public final class Catalog {
    /** locale -> { code -> template }. */
    static final Map<String, Map<String, String>> MESSAGES = Map.of(
        "zh", Map.of(
            ErrorCodes.RESOURCE_ID_ALREADY_EXISTS, "资源 ID 已存在：{resource_id}",
            ErrorCodes.RESOURCE_ID_INVALID,
            "资源 ID 格式无效：{resource_id}（仅英文字母、数字、下划线和连字符，最长 100）",
            ErrorCodes.INSTANCE_AGENT_RESOURCE_NOT_FOUND, "Agent 资源不存在：{resource_id}",
            ErrorCodes.INSTANCE_SERVICE_RESOURCE_NOT_FOUND, "运行时资源不存在：{resource_id}",
            ErrorCodes.SKILL_PREBUILT_TEMPLATE_NOT_FOUND, "预置技能模板不存在或已被删除，请刷新列表后重试"),
        "en", Map.of(
            ErrorCodes.RESOURCE_ID_ALREADY_EXISTS, "Resource ID already exists: {resource_id}",
            ErrorCodes.RESOURCE_ID_INVALID,
            "Invalid resource ID: {resource_id} "
                + "(letters, digits, underscore and hyphen only; max 100 characters)",
            ErrorCodes.INSTANCE_AGENT_RESOURCE_NOT_FOUND, "Agent resource not found: {resource_id}",
            ErrorCodes.INSTANCE_SERVICE_RESOURCE_NOT_FOUND, "Runtime resource not found: {resource_id}",
            ErrorCodes.SKILL_PREBUILT_TEMPLATE_NOT_FOUND,
            "Preset skill template not found or deleted. Refresh the list and try again."));

    private static final List<String> FALLBACK_LOCALES = List.of("en", "zh");

    private Catalog() {
    }

    /**
     * Renders an error message in a language; an unknown code / language falls back in order en, zh, then the
     * code itself.
     *
     * @param code error code
     * @param locale language ({@code zh*} / {@code en*}); {@code null} means en
     * @param params interpolation parameters; may be {@code null}
     * @return rendered message
     */
    public static String formatErrorMessage(String code, String locale, Map<String, ?> params) {
        String lang = (locale == null || locale.isEmpty() ? "en" : locale).toLowerCase(Locale.ROOT);
        if (lang.startsWith("zh")) {
            lang = "zh";
        } else if (lang.startsWith("en")) {
            lang = "en";
        }
        Map<String, String> catalog = MESSAGES.get(lang);
        String template = catalog != null ? catalog.get(code) : null;
        if (template == null || template.isEmpty()) {
            for (String fallback : FALLBACK_LOCALES) {
                template = MESSAGES.getOrDefault(fallback, Map.of()).get(code);
                if (template != null && !template.isEmpty()) {
                    break;
                }
            }
        }
        if (template == null || template.isEmpty()) {
            return code;
        }
        try {
            return formatMap(template, params == null ? Map.of() : params);
        } catch (IllegalArgumentException ex) {
            // Mirrors the Python "except Exception: return template": a broken template still yields text.
            return template;
        }
    }

    /**
     * Same as {@link #formatErrorMessage(String, String, Map)} without parameters.
     *
     * @param code error code
     * @param locale language
     * @return rendered message
     */
    public static String formatErrorMessage(String code, String locale) {
        return formatErrorMessage(code, locale, null);
    }

    /**
     * Python {@code str.format_map} with a {@code _SafeMap}: {@code {{}} / {@code }}} are literal braces,
     * {@code {name}} is replaced by {@code str(params[name])}, a missing key keeps {@code {name}}.
     */
    private static String formatMap(String template, Map<String, ?> params) {
        StringBuilder out = new StringBuilder(template.length() + 16);
        int i = 0;
        int n = template.length();
        while (i < n) {
            char c = template.charAt(i);
            if (c == '{') {
                if (i + 1 < n && template.charAt(i + 1) == '{') {
                    out.append('{');
                    i += 2;
                    continue;
                }
                int end = template.indexOf('}', i + 1);
                if (end < 0) {
                    throw new IllegalArgumentException("Single '{' encountered in format string");
                }
                String field = template.substring(i + 1, end);
                String key = field;
                int cut = indexOfAny(field, "!:");
                if (cut >= 0) {
                    key = field.substring(0, cut);
                }
                if (params.containsKey(key)) {
                    out.append(pyStr(params.get(key)));
                } else {
                    out.append('{').append(key).append('}');
                }
                i = end + 1;
            } else if (c == '}') {
                if (i + 1 < n && template.charAt(i + 1) == '}') {
                    out.append('}');
                    i += 2;
                    continue;
                }
                throw new IllegalArgumentException("Single '}' encountered in format string");
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static int indexOfAny(String text, String chars) {
        for (int i = 0; i < text.length(); i++) {
            if (chars.indexOf(text.charAt(i)) >= 0) {
                return i;
            }
        }
        return -1;
    }

    private static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean b) {
            return b ? "True" : "False";
        }
        return String.valueOf(value);
    }
}
