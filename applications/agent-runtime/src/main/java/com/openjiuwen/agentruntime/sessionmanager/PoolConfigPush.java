/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.Map;

/**
 * Port of agent_runtime/session_manager/config_store.py (type alias {@code PoolConfigPush}).
 *
 * <p>Pool parameter push callback: config_sync calls {@code rm_facade.update_pool_config(scope_id, pool,
 * pod_spec?)}.
 */
@FunctionalInterface
public interface PoolConfigPush {
    /**
     * Pushes the pool parameters (and optionally the pod spec) of one scope to the resource manager.
     *
     * @param scopeId scope id
     * @param pool pool parameters
     * @param podSpec deploy subset, or null to push pool parameters only
     */
    void push(String scopeId, Map<String, Object> pool, Map<String, Object> podSpec);
}
