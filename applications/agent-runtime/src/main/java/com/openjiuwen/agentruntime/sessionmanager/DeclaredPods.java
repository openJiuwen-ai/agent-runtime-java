/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.List;

/**
 * Port of agent_runtime/session_manager/config_store.py (type alias {@code DeclaredPods}).
 *
 * <p>RM external declaration table callback (routing supply mode, 2026-10): {@code declared_pods(scope_id)}
 * returns the external pod names declared for the scope (soft-removal exemption query; always empty in full
 * mode, so the exemption branch changes nothing there).
 */
@FunctionalInterface
public interface DeclaredPods {
    /**
     * Lists the externally declared pods of a scope.
     *
     * @param scopeId scope id
     * @return pod names
     */
    List<String> declaredPods(String scopeId);
}
