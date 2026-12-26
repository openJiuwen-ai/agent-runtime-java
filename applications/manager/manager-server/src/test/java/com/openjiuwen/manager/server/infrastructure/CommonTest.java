/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Tests of {@link Common}: routing-id placeholders and list ordering of manager_server/infrastructure/common.py.
 *
 * @since 2026-12-18
 */
class CommonTest {
    private static final Set<String> ALLOWED = Set.of("template_name", "updated_at", "priority");

    @Test
    void validateRoutingId_plainOrAllowedPlaceholders_returnsStripped() {
        // Given / When / Then
        assertThat(Common.validateRoutingId(" route-1 ")).isEqualTo("route-1");
        assertThat(Common.validateRoutingId("${user_id}-${group_id}-${bot_id}"))
            .isEqualTo("${user_id}-${group_id}-${bot_id}");
    }

    @Test
    void validateRoutingId_invalid_throwsPythonMessages() {
        // Given / When / Then
        assertThatThrownBy(() -> Common.validateRoutingId(null)).hasMessage("routing id is required");
        assertThatThrownBy(() -> Common.validateRoutingId("   ")).hasMessage("routing id cannot be empty");
        assertThatThrownBy(() -> Common.validateRoutingId("${tenant}"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(Common.ROUTING_ID_VALIDATION_ERROR);
        assertThatThrownBy(() -> Common.validateRoutingId("a$b")).hasMessage(Common.ROUTING_ID_VALIDATION_ERROR);
    }

    @Test
    void coerceRoutingIdOptional_blank_returnsNull() {
        // Given / When / Then
        assertThat(Common.coerceRoutingIdOptional(null)).isNull();
        assertThat(Common.coerceRoutingIdOptional("  ")).isNull();
        assertThat(Common.coerceRoutingIdOptional(" x ")).isEqualTo("x");
        assertThat(Common.coerceRoutingId(" y ")).isEqualTo("y");
    }

    @Test
    void resolveOrderBy_missingOrInvalid_returnsDefaults() {
        // Given / When / Then
        assertThat(Common.resolveOrderBy(null, "asc", ALLOWED)).containsExactly(Map.entry("updated_at", true));
        assertThat(Common.resolveOrderBy("template_name", " ", ALLOWED))
            .containsExactly(Map.entry("updated_at", true));
        assertThat(Common.resolveOrderBy("unknown", "asc", ALLOWED)).containsExactly(Map.entry("updated_at", true));
        assertThat(Common.resolveOrderBy("template_name", "up", ALLOWED))
            .containsExactly(Map.entry("updated_at", true));
        assertThat(Common.resolveOrderBy(null, null, ALLOWED, Common.DEFAULT_POLICY_ORDER_BY))
            .containsExactly(Map.entry("priority", false), Map.entry("updated_at", true));
    }

    @Test
    void resolveOrderBy_validField_addsUpdatedAtTieBreaker() {
        // Given / When
        List<Map.Entry<String, Boolean>> asc = Common.resolveOrderBy(" template_name ", " ASC ", ALLOWED);
        List<Map.Entry<String, Boolean>> updated = Common.resolveOrderBy("updated_at", "asc", ALLOWED);

        // Then
        assertThat(asc).containsExactly(Map.entry("template_name", false), Map.entry("updated_at", false));
        assertThat(updated).containsExactly(Map.entry("updated_at", false));
    }
}
