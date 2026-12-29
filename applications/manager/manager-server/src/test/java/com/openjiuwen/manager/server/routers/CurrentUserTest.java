/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Tests of {@link CurrentUser}: the {@code SimpleNamespace} principal of manager_server/routers/auth_guards.py.
 *
 * @since 2026-12-18
 */
class CurrentUserTest {
    @Test
    void constructor_nullGroups_becomesEmptyList() {
        // Given / When
        CurrentUser user = new CurrentUser("manager", "u1", false, null, null);

        // Then: Python list(claims.get("groups") or [])
        assertThat(user.groups()).isEmpty();
        assertThat(user.displayName()).isNull();
        assertThat(user.isAdmin()).isFalse();
    }

    @Test
    void constructor_groups_copiedImmutable() {
        // Given
        List<String> groups = new ArrayList<>(List.of("g1", "g2"));

        // When
        CurrentUser user = new CurrentUser("user", "u1", false, groups, "Alice");
        groups.add("g3");

        // Then
        assertThat(user.groups()).containsExactly("g1", "g2");
        assertThatThrownBy(() -> user.groups().add("x")).isInstanceOf(UnsupportedOperationException.class);
    }
}
