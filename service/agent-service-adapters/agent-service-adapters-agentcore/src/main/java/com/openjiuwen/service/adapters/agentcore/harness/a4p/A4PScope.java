/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Intent action scope normalization and matching, ported from Python {@code a4p.intent.scope}.
 *
 * @since 2026-12-30
 */
public final class A4PScope {
    private A4PScope() {
    }

    /**
     * Normalizes one action spec.
     *
     * @param value action value
     * @return normalized action spec
     */
    public static Map<String, Object> normalizeActionSpec(Object value) {
        if (!(value instanceof Map<?, ?> raw)) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID",
                    "Intent actions must be objects with name and params");
        }
        String name = A4PJson.text(raw.get("name")).strip();
        if (name.isEmpty()) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID", "Intent action name missing");
        }
        Object allowExtraRaw = raw.get("allowExtraParams");
        boolean isAllowExtra = false;
        if (allowExtraRaw != null) {
            if (!(allowExtraRaw instanceof Boolean isFlag)) {
                throw new A4PException("A4P_ACTION_SCOPE_INVALID",
                        "Intent action allowExtraParams must be a boolean");
            }
            isAllowExtra = isFlag;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("params", normalizeParamsConstraint(raw.get("params")));
        out.put("allowExtraParams", isAllowExtra);
        return out;
    }

    /**
     * Normalizes a list of action specs.
     *
     * @param actions raw actions list
     * @return normalized actions
     */
    public static List<Map<String, Object>> normalizeActionSpecs(Object actions) {
        if (!(actions instanceof List<?> list)) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID", "Intent actions must be a list");
        }
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (Object item : list) {
            out.add(normalizeActionSpec(item));
        }
        if (out.isEmpty()) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID", "Intent actions must not be empty");
        }
        return out;
    }

    /**
     * Normalizes a params constraint: {@code "*"}, null/empty or a map.
     *
     * @param value raw constraint
     * @return {@code "*"} or a copied map
     */
    public static Object normalizeParamsConstraint(Object value) {
        if ("*".equals(value)) {
            return "*";
        }
        if (value == null) {
            return new LinkedHashMap<String, Object>();
        }
        if (value instanceof Map<?, ?> map) {
            return A4PJson.copyMap(A4PJson.stringMap(map));
        }
        throw new A4PException("A4P_ACTION_SCOPE_INVALID", "Action params must be an object or '*'");
    }

    /**
     * Normalizes an execution policy.
     *
     * @param policy raw policy, may be null
     * @return normalized policy, or an empty map when absent
     */
    public static Map<String, Object> normalizeExecutionPolicy(Object policy) {
        if (policy == null) {
            return Map.of();
        }
        if (!(policy instanceof Map<?, ?> map)) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID", "Intent executionPolicy must be an object");
        }
        return Map.of("maxExecutions", positiveInt(map.get("maxExecutions"), "executionPolicy.maxExecutions"));
    }

    /**
     * Normalizes an intent scope.
     *
     * @param intent raw intent scope
     * @return normalized intent scope
     */
    public static Map<String, Object> normalizeIntentScope(Object intent) {
        Map<String, Object> raw = A4PJson.stringMap(intent);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("actions", normalizeActionSpecs(raw.get("actions")));
        if (raw.containsKey("executionPolicy")) {
            Map<String, Object> policy = normalizeExecutionPolicy(raw.get("executionPolicy"));
            if (policy.isEmpty()) {
                throw new A4PException("A4P_ACTION_SCOPE_INVALID", "executionPolicy must include maxExecutions");
            }
            out.put("executionPolicy", policy);
        }
        return out;
    }

    private static int positiveInt(Object value, String fieldName) {
        if (value instanceof Boolean || !(value instanceof Number number)) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID", fieldName + " must be a positive integer");
        }
        int result = number.intValue();
        if (number instanceof Double || number instanceof Float) {
            double raw = number.doubleValue();
            if (raw != Math.rint(raw)) {
                throw new A4PException("A4P_ACTION_SCOPE_INVALID", fieldName + " must be a positive integer");
            }
        }
        if (result <= 0) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID", fieldName + " must be a positive integer");
        }
        return result;
    }

    /**
     * Result of matching an action and its params against an intent scope.
     *
     * @param isValid whether the action matches
     * @param reason mismatch reason when invalid
     */
    public record Match(boolean isValid, String reason) {
        /** Matching result. */
        public static final Match OK = new Match(true, "");

        /**
         * Creates a failed match.
         *
         * @param reason failure reason
         * @return failed match
         */
        public static Match fail(String reason) {
            return new Match(false, reason);
        }
    }

    /**
     * Matches an action and its params against an intent scope.
     *
     * @param intent intent scope map
     * @param action action name
     * @param params actual params
     * @return match result
     */
    public static Match paramsMatchIntentScope(Map<String, Object> intent, String action,
            Map<String, Object> params) {
        String expectedAction = A4PJson.text(action).strip();
        if (expectedAction.isEmpty()) {
            return Match.fail("Expected action missing");
        }
        List<Map<String, Object>> actions;
        try {
            actions = normalizeActionSpecs(intent == null ? null : intent.get("actions"));
        } catch (A4PException error) {
            return Match.fail(error.getMessage());
        }
        Map<String, Object> actualParams = params == null ? Map.of() : params;
        String firstMismatch = "";
        for (Map<String, Object> allowed : actions) {
            if (!expectedAction.equals(allowed.get("name"))) {
                continue;
            }
            Optional<String> mismatch = mismatchForAction(expectedAction, allowed, actualParams);
            if (mismatch.isEmpty()) {
                return Match.OK;
            }
            if (firstMismatch.isEmpty()) {
                firstMismatch = mismatch.get();
            }
        }
        if (!firstMismatch.isEmpty()) {
            return Match.fail(firstMismatch);
        }
        return Match.fail("Action '" + expectedAction + "' not in token actions: " + actionNames(actions));
    }

    private static Optional<String> mismatchForAction(String expectedAction, Map<String, Object> allowed,
            Map<String, Object> actualParams) {
        Object constraint = allowed.get("params");
        if ("*".equals(constraint)) {
            return Optional.empty();
        }
        if (!(constraint instanceof Map<?, ?> constraintMap)) {
            return Optional.of("Intent params constraint invalid");
        }
        Optional<String> mismatch = extraParamsMismatch(expectedAction, allowed, constraintMap, actualParams);
        if (mismatch.isPresent()) {
            return mismatch;
        }
        return paramValueMismatch(expectedAction, constraintMap, actualParams);
    }

    private static Optional<String> extraParamsMismatch(String expectedAction, Map<String, Object> allowed,
            Map<?, ?> constraintMap, Map<String, Object> actualParams) {
        boolean isAllowExtra = Boolean.TRUE.equals(allowed.get("allowExtraParams"));
        if (isAllowExtra) {
            return Optional.empty();
        }
        Set<String> extra = new TreeSet<>(actualParams.keySet());
        Set<String> allowedKeys = new LinkedHashSet<>();
        for (Object key : constraintMap.keySet()) {
            allowedKeys.add(String.valueOf(key));
        }
        extra.removeAll(allowedKeys);
        if (extra.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of("Unexpected params for action '" + expectedAction + "': " + extra);
    }

    private static Optional<String> paramValueMismatch(String expectedAction, Map<?, ?> constraintMap,
            Map<String, Object> actualParams) {
        for (Map.Entry<?, ?> entry : constraintMap.entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (!actualParams.containsKey(key)) {
                return Optional.of("Required param '" + key + "' missing for action '" + expectedAction + "'");
            }
            if (!paramValueMatches(actualParams.get(key), entry.getValue())) {
                return Optional.of("Param '" + key + "' mismatch for action '" + expectedAction + "'");
            }
        }
        return Optional.empty();
    }

    private static List<String> actionNames(List<Map<String, Object>> actions) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> item : actions) {
            names.add(String.valueOf(item.get("name")));
        }
        return names;
    }

    private static boolean paramValueMatches(Object actualValue, Object expectedValue) {
        if ("*".equals(expectedValue)) {
            return true;
        }
        if (expectedValue instanceof String expected && actualValue instanceof String actual) {
            return fnmatchCase(actual, expected);
        }
        if (actualValue instanceof Number left && expectedValue instanceof Number right) {
            return new BigDecimal(left.toString()).compareTo(new BigDecimal(right.toString())) == 0;
        }
        return Objects.equals(actualValue, expectedValue);
    }

    /**
     * Matches a string with Python {@code fnmatch.fnmatchcase} semantics.
     *
     * @param value value
     * @param pattern glob pattern
     * @return whether the value matches
     */
    public static boolean fnmatchCase(String value, String pattern) {
        return Pattern.compile(translate(pattern), Pattern.DOTALL).matcher(value).matches();
    }

    /**
     * Translates a Python fnmatch pattern to a Java regular expression.
     *
     * @param pattern glob pattern
     * @return regex text
     */
    public static String translate(String pattern) {
        StringBuilder out = new StringBuilder("(?s:");
        int i = 0;
        int length = pattern.length();
        while (i < length) {
            char c = pattern.charAt(i);
            i++;
            if (c == '*') {
                out.append(".*");
            } else if (c == '?') {
                out.append('.');
            } else if (c == '[') {
                i = appendBracket(pattern, i, length, out);
            } else {
                if ("\\.^$+{}()|[]".indexOf(c) >= 0) {
                    out.append('\\');
                }
                out.append(c);
            }
        }
        return out.append(")\\Z").toString();
    }

    private static int appendBracket(String pattern, int start, int length, StringBuilder out) {
        int j = start;
        if (j < length && pattern.charAt(j) == '!') {
            j++;
        }
        if (j < length && pattern.charAt(j) == ']') {
            j++;
        }
        while (j < length && pattern.charAt(j) != ']') {
            j++;
        }
        if (j >= length) {
            out.append("\\[");
            return start;
        }
        String stuff = pattern.substring(start, j).replace("\\", "\\\\");
        if (stuff.startsWith("!")) {
            out.append('[').append('^').append(stuff.substring(1)).append(']');
        } else if (stuff.startsWith("^")) {
            out.append('[').append('\\').append(stuff).append(']');
        } else {
            out.append('[').append(stuff).append(']');
        }
        return j + 1;
    }
}
