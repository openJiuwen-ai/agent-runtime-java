/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.Objects;

/**
 * Port of agent_runtime/session_manager/state.py (class SMKeys).
 *
 * <p>Session Manager Redis key builder (HLD section 5.1 / SM design section 3). Every method
 * returns the complete key name including the prefix. This class is the single source of SM-side
 * Redis key names: all key construction is concentrated here, and the Lua scripts only receive
 * {@code prefix} to build keys.
 *
 * <p>The whole prefix is wrapped in braces, which is a Redis Cluster <b>hash tag</b>: all SM keys
 * (across scopes, across Pods, the global ZSET) land in the same slot, so the atomic semantics of
 * multi-key Lua still hold when sharded. On a single instance / sentinel / fake redis {@code {}}
 * has no meaning and the key names work as usual -- one set of key names serves both deployments.
 *
 * @since 2026-12-18
 */
public final class SMKeys {
    private final String prefix;

    /**
     * Creates the key builder with an explicit prefix. The default prefix of the Python no-argument
     * constructor ({@code sm_key_prefix()}: user prefix + {@code {session_manager}}) is resolved by
     * the caller from the application config.
     *
     * @param prefix complete key prefix without the trailing colon (for example
     *               {@code {session_manager}})
     */
    public SMKeys(String prefix) {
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

    // ---- The four places of a session (invariant 1: an active session exists in all four at once)

    /**
     * ZSET: session_id to expiry timestamp (global; scanned by the sweeper).
     *
     * @return the key
     */
    public String sessionExpiry() {
        return prefix + ":session_expiry";
    }

    /**
     * HASH: scope_id / pod_id / expiry / session_ttl (affinity binding of one session).
     *
     * @param sessionId session id
     * @return the key
     */
    public String session(String sessionId) {
        return prefix + ":session:" + sessionId;
    }

    /**
     * SET: active session_ids of the scope. SCARD = scope_concurrency gate.
     *
     * @param scopeId scope id
     * @return the key
     */
    public String scopeSessions(String scopeId) {
        return prefix + ":scope:" + scopeId + ":sessions";
    }

    /**
     * SET: session_ids on this (scope, Pod). SCARD &lt; pod_concurrency = capacity gate.
     *
     * @param scopeId scope id
     * @param podId pod id
     * @return the key
     */
    public String podSessions(String scopeId, String podId) {
        return prefix + ":pod:" + scopeId + ":" + podId + ":sessions";
    }

    // ---- Scope level

    /**
     * ZSET: pod_id to admission order (first-fit iterates in order; the sweeper ZREMs to take a Pod
     * out of the candidates).
     *
     * @param scopeId scope id
     * @return the key
     */
    public String scopePods(String scopeId) {
        return prefix + ":scope:" + scopeId + ":pods";
    }

    /**
     * STRING: monotonically increasing counter, the score source of scope:pods.
     *
     * @param scopeId scope id
     * @return the key
     */
    public String scopePodSeq(String scopeId) {
        return prefix + ":scope:" + scopeId + ":pod_seq";
    }

    /**
     * STRING: routing snapshot (JSON of scopes+templates; overwritten atomically by config_sync SET).
     *
     * @return the key
     */
    public String routingSnapshot() {
        return prefix + ":routing:snapshot";
    }

    // ---- The three Pod registrations (invariant 5: scope:pods is a subset of pods:registered)

    /**
     * HASH: sse_url / deploy_ver.
     *
     * @param scopeId scope id
     * @param podId pod id
     * @return the key
     */
    public String podInfo(String scopeId, String podId) {
        return prefix + ":pod:" + scopeId + ":" + podId + ":info";
    }

    /**
     * STRING (NX EX 60): dedup marker of the empty-Pod notification.
     *
     * @param scopeId scope id
     * @param podId pod id
     * @return the key
     */
    public String podIdleNotified(String scopeId, String podId) {
        return prefix + ":pod:" + scopeId + ":" + podId + ":idle_notified";
    }

    /**
     * SET: every "{scope_id}:{pod_id}" (enumerated by the sweeper empty-Pod pass).
     *
     * @return the key
     */
    public String podsRegistered() {
        return prefix + ":pods:registered";
    }

    /**
     * SET: which scopes reference this Pod (reverse lookup for notify_pod_dead).
     *
     * @param podId pod id
     * @return the key
     */
    public String podScopes(String podId) {
        return prefix + ":pods:" + podId + ":scopes";
    }

    // ---- Locks

    /**
     * Sweeper tick-level leader lock (SET NX EX 2).
     *
     * @return the key
     */
    public String lockSweep() {
        return prefix + ":lock:sweep";
    }

    /**
     * Distributed lock serializing config_sync (SET NX EX, scenario M).
     *
     * @return the key
     */
    public String lockConfigSync() {
        return prefix + ":lock:config_sync";
    }

    /**
     * HASH: field={@code {template_id}|{HH:MM}} to the ISO date it belongs to; idempotency marker of
     * periodic rebuilds.
     *
     * @return the key
     */
    public String periodicRefreshRuns() {
        return prefix + ":periodic_refresh:runs";
    }
}
