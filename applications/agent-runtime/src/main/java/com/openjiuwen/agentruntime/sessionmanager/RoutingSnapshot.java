/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of agent_runtime/session_manager/routing.py.
 *
 * <p>Routing snapshot: all templates plus the scope set already sorted by {@code (index, scope_id)}.
 * config_sync rebuilds it as a whole after writing the DB and atomically SETs it to
 * {@code {session_manager}:routing:snapshot}; the route hot path reads it for evaluation with zero DB access.
 *
 * @param ver snapshot version (seconds timestamp of the rebuild)
 * @param templates templates keyed by template id (insertion order kept, immutable)
 * @param scopes scopes sorted by {@code (index ASC, scope_id ASC)} (immutable)
 * @since 2026-12-18
 */
public record RoutingSnapshot(long ver, Map<String, Template> templates, List<RoutingScopeDef> scopes) {
    /**
     * Canonical constructor; takes immutable copies (Python frozen dataclass with dict/tuple members).
     *
     * @param ver version
     * @param templates templates by id
     * @param scopes sorted scopes
     */
    public RoutingSnapshot {
        templates = Collections.unmodifiableMap(new LinkedHashMap<>(templates));
        scopes = List.copyOf(scopes);
    }
}
