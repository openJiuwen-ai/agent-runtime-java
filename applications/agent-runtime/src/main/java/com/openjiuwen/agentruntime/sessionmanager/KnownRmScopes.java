/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.List;

/**
 * Port of agent_runtime/session_manager/config_store.py (type alias {@code KnownRmScopes}).
 *
 * <p>Enumerates the scopes known to the resource manager: config_sync calls {@code rm_facade.known_scope_ids()}.
 * Draining deleted scopes depends on it: the DB old_scopes forget a scope once its row is deleted, while the RM
 * config key that still exists is the real source of "phantom warm-up still happening".
 */
@FunctionalInterface
public interface KnownRmScopes {
    /**
     * Lists the scope ids the resource manager still has config for.
     *
     * @return scope ids
     */
    List<String> knownScopeIds();
}
