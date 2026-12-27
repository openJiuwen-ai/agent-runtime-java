/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.session;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * One project entry persisted in {@code projects.json}, in the shape the Python kernel writes.
 *
 * <p>Nine of the fields are typed. Every other field the file carries, such as {@code additional_dirs},
 * is kept in {@link #extras} and written back unchanged, so a file shared with the Python kernel never
 * loses a field this instance does not interpret (design D14).
 *
 * @param projectId {@code proj_} followed by 8 hex digits
 * @param name display name
 * @param projectDir absolute directory, empty for a project without one
 * @param isPinned whether the project is pinned
 * @param pinOrder position among the pinned projects, 1-based, 0 when not pinned
 * @param isHidden whether the project is soft-deleted
 * @param createdAt epoch seconds of creation
 * @param updatedAt epoch seconds of the last modification
 * @param workMode {@code work} or {@code code}
 * @param git latest non-secret Git snapshot, empty in phase one
 * @param extras fields of the entry this instance does not interpret
 * @since 2026-12-21
 */
public record ProjectMetadata(String projectId, String name, String projectDir, boolean isPinned, int pinOrder,
        boolean isHidden, double createdAt, double updatedAt, String workMode, Map<String, Object> git,
        Map<String, Object> extras) {

    /** Field names this record interprets; everything else goes to {@link #extras}. */
    private static final Set<String> OWN_FIELDS = Set.of("project_id", "name", "project_dir", "pinned",
            "pin_order", "hidden", "created_at", "updated_at", "work_mode", "git");

    /**
     * Normalizes mutable input and makes nested metadata immutable.
     */
    public ProjectMetadata {
        projectId = text(projectId);
        name = text(name);
        projectDir = text(projectDir);
        pinOrder = isPinned ? Math.max(1, pinOrder) : 0;
        workMode = WorkMode.normalizeWorkMode(workMode);
        git = copy(git);
        extras = copy(extras);
    }

    /**
     * Converts to the persisted shape shared with the Python kernel.
     *
     * @return a mutable map ready for serialization
     */
    public Map<String, Object> toMap() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("project_id", projectId);
        value.put("name", name);
        value.put("project_dir", projectDir);
        value.put("pinned", isPinned);
        value.put("pin_order", pinOrder);
        value.put("hidden", isHidden);
        value.put("created_at", createdAt);
        value.put("updated_at", updatedAt);
        value.put("work_mode", workMode);
        value.put("git", git);
        value.putAll(extras);
        return value;
    }

    /**
     * Parses one persisted project entry.
     *
     * @param isValue the persisted map
     * @return the project
     */
    public static ProjectMetadata fromMap(Map<String, Object> value) {
        Map<String, Object> extras = new LinkedHashMap<>();
        value.forEach((key, field) -> {
            if (!OWN_FIELDS.contains(key)) {
                extras.put(key, field);
            }
        });
        return new ProjectMetadata(text(value.get("project_id")), text(value.get("name")),
                text(value.get("project_dir")), bool(value.get("pinned")), integer(value.get("pin_order")),
                bool(value.get("hidden")), number(value.get("created_at")), number(value.get("updated_at")),
                WorkMode.normalizeWorkMode(value.get("work_mode")), map(value.get("git")), extras);
    }

    /**
     * Returns a copy with a changed display name.
     *
     * @param isValue the new display name
     * @param now the stamp of the change
     * @return a copy with the changed display name
     */
    public ProjectMetadata withName(String value, double now) {
        return new ProjectMetadata(projectId, value, projectDir, isPinned, pinOrder, isHidden,
                createdAt, now, workMode, git, extras);
    }

    /**
     * Returns a copy with a changed visibility.
     *
     * @param isValue the new visibility
     * @param now the stamp of the change
     * @return a copy with the changed visibility
     */
    public ProjectMetadata withHidden(boolean isValue, double now) {
        return new ProjectMetadata(projectId, name, projectDir, isValue ? false : isPinned,
                isValue ? 0 : pinOrder, isValue, createdAt, now, workMode, git, extras);
    }

    /**
     * Returns a copy with a changed pin state.
     *
     * @param isValue the new pin state
     * @param order the position among the pinned projects, when the project is pinned
     * @param now the stamp of the change
     * @return a copy with the changed pin state
     */
    public ProjectMetadata withPin(boolean isValue, int order, double now) {
        return new ProjectMetadata(projectId, name, projectDir, isValue, isValue ? order : 0,
                isHidden, createdAt, now, workMode, git, extras);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static boolean bool(Object value) {
        return value instanceof Boolean isParsed ? isParsed : Boolean.parseBoolean(text(value));
    }

    private static int integer(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static double number(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0.0D;
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private static Map<String, Object> copy(Map<String, Object> source) {
        return source == null || source.isEmpty()
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
