/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Path constraints for A4P native read and discovery tools, ported from Python {@code a4p.file_scope}.
 *
 * @since 2026-12-30
 */
public final class A4PFileScope {
    /** Native read tools and their path field. */
    public static final Map<String, String> READ_PATH_FIELDS = Map.of(
            "read_file", "file_path",
            "list_files", "path",
            "glob", "path",
            "grep", "path");
    private static final String GLOB_CHARS = "*?[";

    private A4PFileScope() {
    }

    /**
     * Validates and canonicalizes an explicit native path while preserving other arguments.
     *
     * @param action tool name
     * @param params tool params
     * @param isScope whether the call is an authorization scope
     * @return normalized params copy
     */
    public static Map<String, Object> normalizeReadPathParams(String action, Map<String, Object> params,
            boolean isScope) {
        String field = READ_PATH_FIELDS.get(action);
        Map<String, Object> copy = new LinkedHashMap<>();
        if (params != null) {
            copy.putAll(params);
        }
        if (field == null) {
            return copy;
        }
        Object rawValue = copy.get(field);
        if (!(rawValue instanceof String raw) || raw.isBlank()) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID",
                    action + " requires an explicit absolute " + field);
        }
        boolean hasGlob = raw.chars().anyMatch(ch -> GLOB_CHARS.indexOf(ch) >= 0);
        ResolvedPath resolved = hasGlob ? resolveGlobPath(action, field, raw, isScope)
                : resolveConcretePath(action, field, raw);
        validateReadPath(action, raw, resolved.canonical());
        copy.put(field, resolved.text());
        return copy;
    }

    private static ResolvedPath resolveGlobPath(String action, String field, String raw, boolean isScope) {
        int split = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
        if (split <= 0) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID",
                    action + "." + field + " must be absolute and contain no '..' segments");
        }
        String directoryText = raw.substring(0, split);
        String fileName = raw.substring(split + 1);
        if (fileName.isEmpty()) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID",
                    action + "." + field + " only permits a filename glob for read_file authorization");
        }
        Path parent;
        try {
            parent = Path.of(directoryText);
        } catch (java.nio.file.InvalidPathException error) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID",
                    action + "." + field + " is not a valid path", error);
        }
        if (!(isScope && "read_file".equals(action)) || !parent.isAbsolute()
                || containsParentSegment(parent)
                || directoryText.chars().anyMatch(ch -> GLOB_CHARS.indexOf(ch) >= 0)) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID",
                    action + "." + field + " only permits a filename glob for read_file authorization");
        }
        Path resolvedParent = resolveBestEffort(parent);
        // A Path holding a glob cannot be created on Windows; directory checks only apply to concrete paths.
        return new ResolvedPath(null, resolvedParent.resolve(fileName).toString());
    }

    private static ResolvedPath resolveConcretePath(String action, String field, String raw) {
        Path path;
        try {
            path = Path.of(raw);
        } catch (java.nio.file.InvalidPathException error) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID",
                    action + "." + field + " is not a valid path", error);
        }
        if (!path.isAbsolute() || containsParentSegment(path)) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID",
                    action + "." + field + " must be absolute and contain no '..' segments");
        }
        Path canonical = resolveBestEffort(path);
        return new ResolvedPath(canonical, canonical.toString());
    }

    private static void validateReadPath(String action, String raw, Path canonical) {
        if ("read_file".equals(action) && (raw.endsWith("/") || raw.endsWith("\\")
                || (canonical != null && Files.exists(canonical) && Files.isDirectory(canonical)))) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID",
                    "read_file.file_path must identify a file, not a directory");
        }
        if (("list_files".equals(action) || "glob".equals(action)) && canonical != null
                && Files.exists(canonical) && !Files.isDirectory(canonical)) {
            throw new A4PException("A4P_ACTION_SCOPE_INVALID", action + ".path must identify a directory");
        }
    }

    private static boolean containsParentSegment(Path path) {
        for (Path part : path) {
            if ("..".equals(part.toString())) {
                return true;
            }
        }
        return false;
    }

    private static Path resolveBestEffort(Path path) {
        try {
            if (Files.exists(path)) {
                return path.toRealPath();
            }
        } catch (IOException error) {
            return path.toAbsolutePath().normalize();
        }
        return path.toAbsolutePath().normalize();
    }

    /**
     * Applies filesystem semantics in addition to the SDK string glob match.
     *
     * @param token intent token
     * @param action tool name
     * @param params normalized params
     * @return whether the read scope matches
     */
    public static boolean readScopeMatches(Map<String, Object> token, String action,
            Map<String, Object> params) {
        String field = READ_PATH_FIELDS.get(action);
        if (field == null) {
            return true;
        }
        Path actual = Path.of(A4PJson.text(params.get(field)));
        Map<String, Object> intent = A4PJson.stringMap(token.get("intent"));
        Object rawActions = intent.get("actions");
        boolean isMatch = rawActions instanceof List<?> actions
                && matchActions(actions, action, params, actual);
        if (!isMatch) {
            return false;
        }
        if ("glob".equals(action) && !hasValidGlobParams(params)) {
            return false;
        }
        return !("glob".equals(action) || "grep".equals(action)) || searchStaysInside(actual);
    }

    private static boolean matchActions(List<?> actions, String action, Map<String, Object> params,
            Path actual) {
        String field = READ_PATH_FIELDS.get(action);
        for (Object item : actions) {
            Map<String, Object> allowed = A4PJson.stringMap(item);
            if (!action.equals(allowed.get("name"))) {
                continue;
            }
            Object constraintRaw = A4PJson.stringMap(allowed.get("params")).get(field);
            if (!(constraintRaw instanceof String constraint)
                    || !constraintMatches(action, actual, constraint)) {
                continue;
            }
            A4PScope.Match scopeMatch = A4PScope.paramsMatchIntentScope(
                    Map.of("actions", List.of(allowed)), action, params);
            if (scopeMatch.isValid()) {
                return true;
            }
        }
        return false;
    }

    private static boolean constraintMatches(String action, Path actual, String constraint) {
        if ("read_file".equals(action)) {
            int split = Math.max(constraint.lastIndexOf('/'), constraint.lastIndexOf('\\'));
            if (split <= 0 || split >= constraint.length() - 1) {
                return false;
            }
            String approvedDirectory = constraint.substring(0, split);
            String approvedName = constraint.substring(split + 1);
            Path actualParent = actual.getParent();
            return actualParent != null
                    && actualParent.toString().equals(approvedDirectory)
                    && actual.getFileName() != null
                    && A4PScope.fnmatchCase(actual.getFileName().toString(), approvedName);
        }
        return actual.toString().equals(constraint);
    }

    private static boolean hasValidGlobParams(Map<String, Object> params) {
        Object patternRaw = params.get("pattern");
        if (!(patternRaw instanceof String pattern) || pattern.isEmpty()) {
            return false;
        }
        if (pattern.contains("..") || pattern.contains("\\")) {
            return false;
        }
        for (String part : pattern.replace("{", ",").split(",")) {
            if (part.startsWith("/") || part.contains(":")) {
                return false;
            }
        }
        return true;
    }

    private static boolean searchStaysInside(Path root) {
        if (!Files.isDirectory(root)) {
            return true;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            final boolean[] inside = {true};
            stream.forEach(entry -> {
                if (!inside[0] || entry.equals(root)) {
                    return;
                }
                if (Files.isSymbolicLink(entry)) {
                    try {
                        Path target = entry.toRealPath();
                        if (!target.startsWith(root.toRealPath())) {
                            inside[0] = false;
                        }
                    } catch (IOException error) {
                        inside[0] = false;
                    }
                }
            });
            return inside[0];
        } catch (IOException error) {
            return false;
        }
    }

    private record ResolvedPath(Path canonical, String text) {
    }
}
