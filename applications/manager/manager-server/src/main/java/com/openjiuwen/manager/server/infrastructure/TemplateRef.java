/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/infrastructure/template_ref.py.
 *
 * <p>Normalisation of the config effective-policy {@code template_ref} field (no core/schemas dependency
 * besides the slot constants; shared by request validation and the business layer). A normalised
 * {@code template_ref} is an insertion-ordered {@code Map<String, List<String>>} ({@code {slot: [ref, ...]}}).
 * Python {@code ValueError} maps to {@link IllegalArgumentException} with the same message.
 *
 * @since 2026-12-18
 */
public final class TemplateRef {
    /** Known slot keys (same set as {@link TemplateSlotSchemas#TEMPLATE_REF_SLOTS}). */
    public static final Set<String> KNOWN_SLOT_KEYS = TemplateSlotSchemas.TEMPLATE_REF_SLOTS;

    /** Slots that allow at most one reference (re-exported from {@link TemplateSlotSchemas}). */
    public static final Set<String> SINGLE_VALUE_TEMPLATE_REF_SLOTS =
            TemplateSlotSchemas.SINGLE_VALUE_TEMPLATE_REF_SLOTS;

    private static final List<String> LEGACY_FLAT_KEYS = List.copyOf(TemplateSlotSchemas.TEMPLATE_REF_SLOTS);

    private static final String TEMPLATE_REF = "template_ref";

    private TemplateRef() {
    }

    /**
     * Dedupes the refs of one slot by reference string, keeping first-seen order.
     */
    private static List<String> dedupePreserveOrder(List<String> refs) {
        return new ArrayList<>(new LinkedHashSet<>(refs));
    }

    /**
     * Normalises the raw value of one slot to a list of reference strings (accepts the legacy single-string
     * form).
     */
    private static List<String> normalizeSlotRefs(Object raw) {
        Object v = PyCompat.plain(raw);
        List<String> out = new ArrayList<>();
        if (v == null) {
            return out;
        }
        if (v instanceof String s) {
            String text = s.strip();
            if (!text.isEmpty()) {
                out.add(text);
            }
            return out;
        }
        if (v instanceof List<?> items) {
            for (Object item : items) {
                if (PyCompat.plain(item) == null) {
                    continue;
                }
                String text = PyCompat.str(item).strip();
                if (!text.isEmpty()) {
                    out.add(text);
                }
            }
            return dedupePreserveOrder(out);
        }
        String text = PyCompat.str(v).strip();
        if (!text.isEmpty()) {
            out.add(text);
        }
        return out;
    }

    /**
     * Normalises {@code template_ref} to {@code {slot: [ref_string, ...]}}; keys with empty values are omitted.
     *
     * <p>Drops the deprecated {@code service_config} slot (service config is not part of the agent
     * {@code template_ref}).
     *
     * @param value raw value (null, Map or JsonNode)
     * @return the normalised mapping
     * @throws IllegalArgumentException when the value is not a JSON object or a single-value slot has
     *     several references
     */
    public static Map<String, List<String>> normalizeTemplateRef(Object value) {
        Object v = PyCompat.plain(value);
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (v == null) {
            return out;
        }
        if (!(v instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("template_ref must be a JSON object");
        }
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String slot = PyCompat.str(e.getKey()).strip();
            if (slot.isEmpty() || slot.equals(TemplateSlotSchemas.SERVICE_CONFIG_SLOT)) {
                continue;
            }
            List<String> refs = normalizeSlotRefs(e.getValue());
            if (!refs.isEmpty()) {
                out.put(slot, refs);
            }
        }
        validateSingleValueTemplateRefSlots(out);
        return out;
    }

    /**
     * Checks that single-value slots (video / audio / vision / embedding model, ...) carry at most one ref.
     *
     * @param templateRef normalised mapping
     * @throws IllegalArgumentException when a single-value slot has several references
     */
    public static void validateSingleValueTemplateRefSlots(Map<String, List<String>> templateRef) {
        for (Map.Entry<String, List<String>> e : templateRef.entrySet()) {
            if (!SINGLE_VALUE_TEMPLATE_REF_SLOTS.contains(e.getKey())) {
                continue;
            }
            if (e.getValue().size() > 1) {
                throw new IllegalArgumentException("template_ref slot " + PyCompat.repr(e.getKey())
                        + " allows at most one reference, got " + e.getValue().size());
            }
        }
    }

    /**
     * Normalises {@code template_ref}; {@code null} stays {@code null} (PATCH without the field).
     *
     * @param value raw value
     * @return the normalised mapping, or {@code null} when the input is {@code null}
     */
    public static Map<String, List<String>> normalizeTemplateRefOptional(Object value) {
        Map<String, List<String>> out = null;
        if (PyCompat.plain(value) != null) {
            out = normalizeTemplateRef(value);
        }
        return out;
    }

    /**
     * Reads {@code template_ref} from a DB row; returns {@code {}} when the column is missing or not an
     * object.
     *
     * @param row DB row ({@code Map<String, Object>}); other types yield an empty mapping
     * @return the normalised mapping
     */
    public static Map<String, List<String>> readTemplateRefFromRow(Object row) {
        Object raw = row instanceof Map<?, ?> map ? PyCompat.plain(map.get(TEMPLATE_REF)) : null;
        if (raw instanceof Map<?, ?>) {
            return normalizeTemplateRef(raw);
        }
        return new LinkedHashMap<>();
    }

    /**
     * Merge update: slots present in {@code patch} replace the whole group in {@code base}; other slots stay.
     *
     * @param base current mapping
     * @param patch raw patch value
     * @return the merged mapping
     */
    public static Map<String, List<String>> mergeTemplateRef(Map<String, List<String>> base, Object patch) {
        Map<String, List<String>> merged = new LinkedHashMap<>(base);
        merged.putAll(normalizeTemplateRef(patch));
        return merged;
    }

    /**
     * Handles {@code template_ref} in an update payload (whole-column replace, matching the complete slot set
     * the frontend editor submits). Legacy flat slot keys are always dropped.
     *
     * @param updates update payload
     * @param existingRow the existing row (unused, kept for signature parity)
     * @return a new payload map
     */
    public static Map<String, Object> applyTemplateRefToUpdates(Map<String, Object> updates, Object existingRow) {
        Map<String, Object> payload = new LinkedHashMap<>(updates);
        if (!payload.containsKey(TEMPLATE_REF)) {
            LEGACY_FLAT_KEYS.forEach(payload::remove);
            return payload;
        }
        Object patch = payload.remove(TEMPLATE_REF);
        payload.put(TEMPLATE_REF, normalizeTemplateRef(patch));
        LEGACY_FLAT_KEYS.forEach(payload::remove);
        return payload;
    }

    /**
     * Convenience overload of {@link #applyTemplateRefToUpdates(Map, Object)} without an existing row.
     *
     * @param updates update payload
     * @return a new payload map
     */
    public static Map<String, Object> applyTemplateRefToUpdates(Map<String, Object> updates) {
        return applyTemplateRefToUpdates(updates, null);
    }
}
