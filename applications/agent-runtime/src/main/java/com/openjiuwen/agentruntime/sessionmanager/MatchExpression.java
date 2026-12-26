/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Port of agent_runtime/session_manager/routing.py.
 *
 * <p>Condition leaf: {@code field op values} (used for structured evaluation; the wire carrier is the
 * expression string). {@code in} means the value is in {@code values}; {@code not_in} means it is not.
 * An empty value set makes {@code in} always false and {@code not_in} always true.
 *
 * @param field one of {@code user_id}, {@code group_id}, {@code bot_id}
 * @param op {@code "in"} or {@code "not_in"}
 * @param values immutable set of accepted (or rejected) values
 * @since 2026-12-18
 */
public record MatchExpression(String field, String op, Set<String> values) implements BoolNode {
    /**
     * Canonical constructor; copies {@code values} into an immutable set (Python {@code frozenset}).
     *
     * @param field field name
     * @param op operator
     * @param values values
     */
    public MatchExpression {
        Objects.requireNonNull(field, "field");
        Objects.requireNonNull(op, "op");
        values = Set.copyOf(values);
    }

    @Override
    public boolean matches(Map<String, String> attrs) {
        String value = attrs.getOrDefault(field, "");
        if (value == null) {
            value = "";
        }
        if ("in".equals(op)) {
            return values.contains(value);
        }
        return !values.contains(value); // not_in
    }
}
