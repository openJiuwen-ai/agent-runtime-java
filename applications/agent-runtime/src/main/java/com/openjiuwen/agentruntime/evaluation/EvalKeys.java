/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import java.util.Objects;

/**
 * Port of agent_runtime/evaluation/state.py (class EvalKeys).
 *
 * <p>Key name builder (SCOPE_ID_RE guarantees scope_id contains no key segment separator other than
 * {@code :} that could collide). The Python static methods read {@code key_prefix()} on every call; the Java
 * builder takes the resolved prefix once (see {@link State#keyPrefix(com.openjiuwen.agentruntime.Config)}).
 *
 * @since 2026-12-18
 */
public final class EvalKeys {
    private final String prefix;

    /**
     * Creates the key builder.
     *
     * @param prefix complete key prefix without the trailing colon (for example {@code {agent_runtime:eval}})
     */
    public EvalKeys(String prefix) {
        this.prefix = Objects.requireNonNull(prefix, "prefix");
    }

    /**
     * Key prefix without the trailing colon.
     *
     * @return the prefix
     */
    public String prefix() {
        return prefix;
    }

    /**
     * ZSET of per-scope trend samples.
     *
     * @param scopeId scope id
     * @return the key
     */
    public String scopeSamples(String scopeId) {
        return prefix + ":sample:scope:" + scopeId;
    }

    /**
     * HASH of per-scope counters aggregated over all replicas.
     *
     * @param scopeId scope id
     * @return the key
     */
    public String scopeCounters(String scopeId) {
        return prefix + ":ct:scope:" + scopeId;
    }

    /**
     * STRING holding the latest report JSON.
     *
     * @return the key
     */
    public String reportLatest() {
        return prefix + ":report:latest";
    }

    /**
     * ZSET holding the slim report history.
     *
     * @return the key
     */
    public String reportHistory() {
        return prefix + ":report:history";
    }
}
