/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Port of manager_server/infrastructure/common.py.
 *
 * <p>General infrastructure helpers: routing ids and list ordering.
 *
 * @since 2026-12-18
 */
public final class Common {
    /** Error message when a routing id contains a {@code $} outside the allowed placeholders. */
    public static final String ROUTING_ID_VALIDATION_ERROR =
        "invalid routing id placeholder: only ${user_id}, ${group_id}, ${bot_id} "
            + "are allowed when $ is present";

    /**
     * Default template ordering. The second item of each entry is {@code is_desc} (true = descending), the same
     * as {@code DbHandler.listRecords(..., orderBy)}.
     */
    public static final List<Map.Entry<String, Boolean>> DEFAULT_TEMPLATE_ORDER_BY =
        List.of(Map.entry("updated_at", true));

    /** Default policy ordering: priority ascending, then updated_at descending. */
    public static final List<Map.Entry<String, Boolean>> DEFAULT_POLICY_ORDER_BY = List.of(
        Map.entry("priority", false),
        Map.entry("updated_at", true));

    private static final Pattern ROUTING_PLACEHOLDER = Pattern.compile("\\$\\{(user_id|group_id|bot_id)\\}");

    private static final String TIE_BREAKER_FIELD = "updated_at";

    private Common() {
    }

    // --- routing_id ---

    /**
     * Validates a routing id; when it contains {@code $} only {@code ${user_id}} / {@code ${group_id}} /
     * {@code ${bot_id}} are allowed.
     *
     * @param value raw routing id
     * @return the stripped routing id
     * @throws IllegalArgumentException (Python {@code ValueError}) when missing, empty or with a bad placeholder
     */
    public static String validateRoutingId(String value) {
        if (value == null) {
            throw new IllegalArgumentException("routing id is required");
        }
        String text = value.strip();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("routing id cannot be empty");
        }
        if (!text.contains("$")) {
            return text;
        }
        String remainder = ROUTING_PLACEHOLDER.matcher(text).replaceAll("");
        if (remainder.contains("$")) {
            throw new IllegalArgumentException(ROUTING_ID_VALIDATION_ERROR);
        }
        return text;
    }

    /**
     * Required routing id coercion (same as {@link #validateRoutingId(String)}).
     *
     * @param value raw routing id
     * @return the validated routing id
     */
    public static String coerceRoutingId(String value) {
        return validateRoutingId(value);
    }

    /**
     * Optional routing id coercion: {@code null} or blank gives {@code null}, anything else is validated.
     *
     * @param value raw routing id
     * @return the validated routing id, or {@code null}
     */
    public static String coerceRoutingIdOptional(String value) {
        if (value == null || value.strip().isEmpty()) {
            return null;
        }
        return validateRoutingId(value);
    }

    // --- list_order ---

    /**
     * Resolves list ordering with {@link #DEFAULT_TEMPLATE_ORDER_BY} as the default.
     *
     * @param sortBy requested sort field
     * @param sortOrder {@code asc} / {@code desc}
     * @param allowedSortFields fields the caller allows
     * @return ordering entries ({@code field -> is_desc})
     */
    public static List<Map.Entry<String, Boolean>> resolveOrderBy(String sortBy, String sortOrder,
        Collection<String> allowedSortFields) {
        return resolveOrderBy(sortBy, sortOrder, allowedSortFields, null);
    }

    /**
     * Resolves list ordering. An empty or unknown field, or an order other than {@code asc}/{@code desc},
     * returns the defaults. A valid field gets {@code updated_at} in the same direction as tie breaker (unless it
     * is {@code updated_at} itself).
     *
     * @param sortBy requested sort field
     * @param sortOrder {@code asc} / {@code desc}
     * @param allowedSortFields fields the caller allows
     * @param defaultOrderBy defaults; {@code null} means {@link #DEFAULT_TEMPLATE_ORDER_BY}
     * @return ordering entries ({@code field -> is_desc}), a fresh mutable list
     */
    public static List<Map.Entry<String, Boolean>> resolveOrderBy(String sortBy, String sortOrder,
        Collection<String> allowedSortFields, List<Map.Entry<String, Boolean>> defaultOrderBy) {
        List<Map.Entry<String, Boolean>> defaults =
            new ArrayList<>(defaultOrderBy != null ? defaultOrderBy : DEFAULT_TEMPLATE_ORDER_BY);
        String field = sortBy == null ? "" : sortBy.strip();
        String order = sortOrder == null ? "" : sortOrder.strip().toLowerCase(Locale.ROOT);
        if (field.isEmpty() || order.isEmpty()) {
            return defaults;
        }
        if (!allowedSortFields.contains(field) || !("asc".equals(order) || "desc".equals(order))) {
            return defaults;
        }
        boolean isDesc = "desc".equals(order);
        List<Map.Entry<String, Boolean>> result = new ArrayList<>(2);
        result.add(Map.entry(field, isDesc));
        if (!TIE_BREAKER_FIELD.equals(field)) {
            result.add(Map.entry(TIE_BREAKER_FIELD, isDesc));
        }
        return result;
    }
}
