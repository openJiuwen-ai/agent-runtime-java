/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Something the goal achieved, with the evidence of it.
 *
 * <p>Only the fields later steps need and the credentials are kept; the complete business result
 * stays in the business system.
 *
 * @param factId identifier of the fact, unique within the goal
 * @param todoId todo that produced the fact; {@code null} when no todo did
 * @param fields fields later steps need, including credentials such as an order number
 * @since 0.1.6
 */
public record GoalFact(String factId, String todoId, Map<String, Object> fields) {

    public GoalFact {
        if (factId == null || factId.isBlank()) {
            throw new IllegalArgumentException("factId is required");
        }
        fields = fields == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(fields));
        todoId = Objects.toString(todoId, null);
    }
}
