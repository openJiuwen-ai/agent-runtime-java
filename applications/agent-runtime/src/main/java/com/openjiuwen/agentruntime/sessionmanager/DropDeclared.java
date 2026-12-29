/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

/**
 * Port of agent_runtime/session_manager/config_store.py (type alias {@code DropDeclared}).
 *
 * <p>RM external declaration table callback (routing supply mode, 2026-10): {@code drop_declared(scope_id)} clears
 * the declarations (scope deleted / routing exclusion). External pods lose their version exemption and fall back
 * to the existing gen-lag sunset reclaim (purge still does not physically delete them).
 */
@FunctionalInterface
public interface DropDeclared {
    /**
     * Clears the external declarations of a scope.
     *
     * @param scopeId scope id
     * @return number of removed declarations
     */
    int drop(String scopeId);
}
