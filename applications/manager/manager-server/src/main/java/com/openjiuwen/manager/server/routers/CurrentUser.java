/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import java.util.List;

/**
 * Port of manager_server/routers/auth_guards.py ({@code CurrentUser} and the {@code SimpleNamespace} principal
 * returned by {@code get_current_user}).
 *
 * <p>The principal comes from the verified identity JWT claims ({@code surface}, {@code sub}, {@code groups},
 * {@code name}). {@code isAdmin} is always {@code false} and only kept for compatibility with old readers;
 * permission decisions must never depend on it (product permissions and platform-admin eligibility come from
 * the Manager's local authorization tables).
 *
 * <p>A handler parameter of this type is resolved from the {@code Authorization} header (see {@link Register}).
 *
 * @param surface session surface: {@code manager} or {@code user}
 * @param userId subject ({@code sub}), {@code ""} when absent
 * @param isAdmin legacy flag, always false
 * @param groups group ids from the {@code groups} claim
 * @param displayName {@code name} claim, may be {@code null}
 * @since 2026-12-18
 */
public record CurrentUser(String surface, String userId, boolean isAdmin, List<String> groups, String displayName) {
    /**
     * Normalizes the group list to an immutable copy.
     */
    public CurrentUser {
        groups = groups == null ? List.of() : List.copyOf(groups);
    }
}
