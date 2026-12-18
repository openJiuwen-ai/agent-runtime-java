/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

/**
 * Port of agent_runtime/session_manager/config_store.py (type alias {@code GenerationBump}).
 *
 * <p>RM generation sunset callback: config_refresh calls {@code rm_facade.bump_generation(scope_id)} (atomic
 * HINCRBY, returns the new generation).
 */
@FunctionalInterface
public interface GenerationBump {
    /**
     * Increments the generation of a scope.
     *
     * @param scopeId scope id
     * @return the new generation
     */
    int bump(String scopeId);
}
