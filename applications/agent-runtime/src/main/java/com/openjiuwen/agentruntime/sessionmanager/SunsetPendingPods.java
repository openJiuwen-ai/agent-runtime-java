/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.List;

/**
 * Port of agent_runtime/session_manager/config_store.py (type alias {@code SunsetPendingPods}).
 *
 * <p>RM sunset intermediate-state callback: config_refresh calls {@code rm_facade.sunset_pending_pods(scope_id)}
 * (registered pods whose generation lags behind the current config; the gate criterion of a refresh).
 */
@FunctionalInterface
public interface SunsetPendingPods {
    /**
     * Lists the pods of a scope still pending sunset reclaim.
     *
     * @param scopeId scope id
     * @return pod ids
     */
    List<String> pendingPods(String scopeId);
}
