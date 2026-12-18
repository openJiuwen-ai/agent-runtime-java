/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of manager_server/core/template/runtime_validation.py.
 *
 * <p>Classifies the English validation sentences of foundation into localizable error codes (for display in the
 * management plane). foundation {@code config_contract} keeps English {@code message}s (logs / Runtime
 * integration); when a pre-check fails the Manager first extracts a stable {@code code} + parameters, and the
 * frontend localizes them the same way as {@code TemplateInUse}. Cascading noise (the "not present" sentences
 * emitted after a container is dropped because it failed validation) is suppressed so only the root cause is
 * kept.
 *
 * <p>The user-facing {@code message} texts are kept verbatim (Chinese) for wire parity with the Python service.
 *
 * @since 2026-12-18
 */
public final class RuntimeValidation {
    // Stable substrings of foundation messages (must be updated together with the foundation sentences).
    private static final Pattern DUP_ENV = Pattern.compile(
            "\\.name ['\"](?<name>[^'\"]+)['\"] duplicates an earlier env entry");

    private static final Pattern VOL_UNUSED = Pattern.compile(
            "volumes not mounted by any container:\\s*(?<names>.+?)\\s*$");

    private static final Pattern VOL_UNDEF = Pattern.compile(
            "\\.name ['\"](?<name>[^'\"]+)['\"] is not defined in the template volumes");

    private static final List<String> CASCADE_MARKERS = List.of(
            "not present in the containers section",
            "not referenced by any template");

    private RuntimeValidation() {
    }

    /**
     * Python {@code _parse_name_list}: parses a list of names printed by foundation, either as a Python literal
     * ({@code ['a', 'b']}, {@code ('a',)}) or as a plain bracketed list ({@code [a, b]}).
     *
     * @param raw raw text
     * @return names
     */
    static List<String> parseNameList(String raw) {
        String text = pyStrip(raw);
        Optional<List<Object>> literal = PyLiteral.parseSequence(text);
        if (literal.isPresent()) {
            List<String> out = new ArrayList<>();
            for (Object item : literal.get()) {
                String value = PyLiteral.pyStr(item);
                if (!pyStrip(value).isEmpty()) {
                    out.add(value);
                }
            }
            return out;
        }
        if (text.startsWith("[") && text.endsWith("]")) {
            String inner = pyStrip(text.substring(1, text.length() - 1));
            if (inner.isEmpty()) {
                return new ArrayList<>();
            }
            List<String> out = new ArrayList<>();
            for (String part : inner.split(",", -1)) {
                if (!pyStrip(part).isEmpty()) {
                    out.add(stripQuotes(pyStrip(part)));
                }
            }
            return out;
        }
        List<String> out = new ArrayList<>();
        if (!text.isEmpty()) {
            out.add(text);
        }
        return out;
    }

    private static boolean isCascade(String message) {
        String text = pyStrip(message);
        for (String marker : CASCADE_MARKERS) {
            if (text.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Python {@code classify_message}: one English validation sentence to a structured error; empty when the
     * sentence is not recognized.
     *
     * <p>The {@code message} carries a Chinese action hint: Manager Web prefers the {@code message} field of a
     * structured detail; the frontend may additionally localize by {@code code}.
     *
     * @param message foundation validation sentence (may be null)
     * @return the classified error, or empty
     */
    public static Optional<TemplateValidationError> classifyMessage(String message) {
        String text = pyStrip(message == null ? "" : message);
        if (text.isEmpty()) {
            return Optional.empty();
        }
        Matcher match = DUP_ENV.matcher(text);
        if (match.find()) {
            String name = match.group("name");
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("name", name);
            return Optional.of(new TemplateValidationError(
                    "duplicate_env_name",
                    "环境变量「" + name + "」重复了，请只保留一项后再保存。",
                    fields));
        }
        match = VOL_UNUSED.matcher(text);
        if (match.find()) {
            List<String> names = parseNameList(match.group("names"));
            String joined = names.isEmpty() ? "" : String.join(", ", names);
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("names", names);
            fields.put("name", joined);
            return Optional.of(new TemplateValidationError(
                    "volumes_not_mounted",
                    "卷「" + joined + "」已声明但未被任何容器挂载。"
                            + "请在主容器或 Sandbox 的 volumeMounts 中按名称引用，或从 volumes 中删除。",
                    fields));
        }
        match = VOL_UNDEF.matcher(text);
        if (match.find()) {
            String name = match.group("name");
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("name", name);
            return Optional.of(new TemplateValidationError(
                    "volume_mount_undefined",
                    "挂载名「" + name + "」未在运行时模板的 volumes 中定义。"
                            + "请先在 volumes 中声明同名卷，或删掉该 volumeMount。",
                    fields));
        }
        return Optional.empty();
    }

    /**
     * Python {@code raise_from_validation_errors} without a template id.
     *
     * @param errors foundation errors ({@code path} / {@code message} dicts)
     */
    public static void raiseFromValidationErrors(List<? extends Map<String, ?>> errors) {
        raiseFromValidationErrors(errors, "");
    }

    /**
     * Python {@code raise_from_validation_errors}: throws when there are errors, preferring a localizable root
     * cause.
     *
     * <p>When a root cause exists, cascading not-present / not-referenced sentences do not enter the thrown
     * message (avoids noise). When only such cascade sentences exist (for example an isolated unreferenced
     * container in a full projection), the original text is kept so no information is lost.
     *
     * @param errors foundation errors ({@code path} / {@code message} dicts)
     * @param templateId template id used in the fallback message, may be null or empty
     * @throws TemplateValidationError the first classified root cause
     * @throws IllegalArgumentException the joined unclassified messages
     */
    public static void raiseFromValidationErrors(List<? extends Map<String, ?>> errors, String templateId) {
        if (errors == null || errors.isEmpty()) {
            return;
        }
        List<TemplateValidationError> primary = new ArrayList<>();
        List<String> leftovers = new ArrayList<>();
        for (Map<String, ?> item : errors) {
            String path = pyStrip(strOrEmpty(item.get("path")));
            String message = pyStrip(strOrEmpty(item.get("message")));
            String blob = path.isEmpty() ? message : path + ": " + message;
            if (isCascade(message)) {
                if (!blob.isEmpty()) {
                    leftovers.add(blob);
                }
                continue;
            }
            Optional<TemplateValidationError> classified = classifyMessage(message);
            if (classified.isPresent()) {
                primary.add(classified.get());
            } else if (!blob.isEmpty()) {
                leftovers.add(blob);
            }
        }
        if (!primary.isEmpty()) {
            throw primary.get(0);
        }
        String tid = pyStrip(templateId == null ? "" : templateId);
        String detail = leftovers.isEmpty() ? "no detail reported by foundation" : String.join("; ", leftovers);
        String prefix = tid.isEmpty()
                ? "runtime config validation failed: "
                : "runtime config validation failed template_id=" + tid + ": ";
        throw new IllegalArgumentException(prefix + detail);
    }

    /**
     * Python {@code maybe_classify_value_error}: upgrades an English sentence passed through by Runtime (or an
     * old long pre-check sentence) to a {@link TemplateValidationError} when possible.
     *
     * @param exc the value error
     * @return the classified error, or {@code exc} itself
     */
    public static IllegalArgumentException maybeClassifyValueError(IllegalArgumentException exc) {
        if (exc instanceof TemplateValidationError) {
            return exc;
        }
        Optional<TemplateValidationError> classified = classifyMessage(Objects.toString(exc.getMessage(), ""));
        if (classified.isPresent()) {
            return classified.get();
        }
        return exc;
    }

    /**
     * Python {@code validation_http_detail}: the HTTP {@code detail} object so the frontend can localize by
     * code.
     *
     * @param exc validation error
     * @return detail map: {@code code}, {@code message} and the interpolation fields
     */
    public static Map<String, Object> validationHttpDetail(TemplateValidationError exc) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", exc.getCode());
        detail.put("message", Objects.toString(exc.getMessage(), ""));
        detail.putAll(exc.getFields());
        return detail;
    }

    private static String strOrEmpty(Object value) {
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        return text.isEmpty() ? "" : text;
    }

    private static String stripQuotes(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && (value.charAt(start) == '\'' || value.charAt(start) == '"')) {
            start++;
        }
        while (end > start && (value.charAt(end - 1) == '\'' || value.charAt(end - 1) == '"')) {
            end--;
        }
        return value.substring(start, end);
    }

    /** Python {@code str.strip()} without arguments: strips Unicode whitespace. */
    static String pyStrip(String value) {
        return value == null ? "" : value.strip();
    }

    /**
     * Minimal Python literal reader covering what {@code ast.literal_eval} accepts for a flat list or tuple of
     * scalars (strings, numbers, {@code True}/{@code False}/{@code None}).
     */
    private static final class PyLiteral {
        private final String src;

        private int pos;

        private PyLiteral(String src) {
            this.src = src;
        }

        /**
         * Parses {@code text} and returns its items when it is a list or tuple literal; empty when the text is
         * not a valid literal or is a literal of another type.
         */
        static Optional<List<Object>> parseSequence(String text) {
            PyLiteral parser = new PyLiteral(text);
            try {
                parser.skipWs();
                Optional<List<Object>> result = parser.parseTopLevel();
                parser.skipWs();
                if (parser.pos != parser.src.length()) {
                    return Optional.empty();
                }
                return result;
            } catch (IllegalArgumentException | IndexOutOfBoundsException ex) {
                // Python catches SyntaxError/ValueError from literal_eval and falls back to plain parsing.
                return Optional.empty();
            }
        }

        static String pyStr(Object item) {
            if (item == null) {
                return "None";
            }
            if (item instanceof Boolean) {
                return (Boolean) item ? "True" : "False";
            }
            return String.valueOf(item);
        }

        private Optional<List<Object>> parseTopLevel() {
            if (src.isEmpty()) {
                throw new IllegalArgumentException("empty literal");
            }
            Object first = parseValue();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ',') {
                // A bare tuple: "'a', 'b'".
                List<Object> items = new ArrayList<>();
                items.add(first);
                while (pos < src.length() && src.charAt(pos) == ',') {
                    pos++;
                    skipWs();
                    if (pos >= src.length()) {
                        break;
                    }
                    items.add(parseValue());
                    skipWs();
                }
                return Optional.of(items);
            }
            if (first instanceof PySeq) {
                return Optional.of(((PySeq) first).items);
            }
            return Optional.empty();
        }

        /** A parsed list or tuple literal. */
        private static final class PySeq {
            private final List<Object> items;

            private final boolean tuple;

            private PySeq(List<Object> items, boolean tuple) {
                this.items = items;
                this.tuple = tuple;
            }

            /** Python {@code repr} of the sequence, used when a nested sequence is turned into a string. */
            @Override
            public String toString() {
                StringBuilder sb = new StringBuilder(tuple ? "(" : "[");
                for (int i = 0; i < items.size(); i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    Object item = items.get(i);
                    sb.append(item instanceof String ? "'" + item + "'" : pyStr(item));
                }
                if (tuple && items.size() == 1) {
                    sb.append(',');
                }
                return sb.append(tuple ? ")" : "]").toString();
            }
        }

        private Object parseValue() {
            skipWs();
            char ch = src.charAt(pos);
            if (ch == '[' || ch == '(') {
                char close = ch == '[' ? ']' : ')';
                pos++;
                skipWs();
                boolean sawComma = false;
                List<Object> items = new ArrayList<>();
                while (src.charAt(pos) != close) {
                    items.add(parseValue());
                    skipWs();
                    if (src.charAt(pos) == ',') {
                        sawComma = true;
                        pos++;
                        skipWs();
                    } else if (src.charAt(pos) != close) {
                        throw new IllegalArgumentException("malformed sequence");
                    }
                }
                pos++;
                if (ch == '(' && items.size() == 1 && !sawComma) {
                    // "(x)" is just x, not a tuple.
                    return items.get(0);
                }
                return new PySeq(items, ch == '(');
            }
            if (ch == '\'' || ch == '"') {
                StringBuilder sb = new StringBuilder();
                while (pos < src.length() && (src.charAt(pos) == '\'' || src.charAt(pos) == '"')) {
                    sb.append(parseString());
                    skipWs();
                }
                return sb.toString();
            }
            int start = pos;
            while (pos < src.length() && ",)] \t\r\n".indexOf(src.charAt(pos)) < 0) {
                pos++;
            }
            String token = src.substring(start, pos);
            switch (token) {
                case "True":
                    return Boolean.TRUE;
                case "False":
                    return Boolean.FALSE;
                case "None":
                    return null;
                default:
                    return parseNumber(token);
            }
        }

        private static Object parseNumber(String token) {
            String plain = token.replace("_", "");
            if (plain.matches("[+-]?\\d+")) {
                return new BigInteger(plain);
            }
            if (plain.matches("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?")) {
                return Double.parseDouble(plain);
            }
            throw new IllegalArgumentException("malformed node or string: " + token);
        }

        private String parseString() {
            char quote = src.charAt(pos);
            pos++;
            StringBuilder sb = new StringBuilder();
            while (true) {
                char ch = src.charAt(pos);
                if (ch == quote) {
                    pos++;
                    return sb.toString();
                }
                if (ch == '\n') {
                    throw new IllegalArgumentException("unterminated string literal");
                }
                if (ch == '\\') {
                    char esc = src.charAt(pos + 1);
                    pos += 2;
                    switch (esc) {
                        case 'n':
                            sb.append('\n');
                            break;
                        case 't':
                            sb.append('\t');
                            break;
                        case 'r':
                            sb.append('\r');
                            break;
                        case '0':
                            sb.append('\0');
                            break;
                        case 'x':
                            sb.append((char) Integer.parseInt(src.substring(pos, pos + 2), 16));
                            pos += 2;
                            break;
                        case 'u':
                            sb.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        case '\\':
                        case '\'':
                        case '"':
                            sb.append(esc);
                            break;
                        default:
                            sb.append('\\').append(esc);
                            break;
                    }
                    continue;
                }
                sb.append(ch);
                pos++;
            }
        }

        private void skipWs() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
                pos++;
            }
        }
    }
}
