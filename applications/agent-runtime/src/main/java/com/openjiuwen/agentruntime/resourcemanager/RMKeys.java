/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.util.Objects;

/**
 * Port of agent_runtime/resource_manager/state.py (class RMKeys).
 *
 * <p>Builder of the RM Redis keys (every method returns the full key name including the prefix).
 *
 * <p>Key schema (HLD section 5.2 / RM design section 3): prefix {@code {resource_manager}:}, business keys
 * carry an extra {@code resource:} segment. Every count is derived from a SET/ZSET (SCARD/ZCARD); there are
 * no standalone counters. The whole prefix is wrapped in braces = Redis Cluster <b>hash tag</b>: all RM
 * keys land in one slot, so the atomicity of multi-key Lua holds under cluster sharding; with a single
 * instance / sentinel / fakeredis the {@code {}} has no meaning, so the same key names work for both
 * deployments (aligned with the SM side session_manager.state).
 */
public final class RMKeys {

    /** Full RM key prefix without the trailing colon (user prefix + {@code {resource_manager}}). */
    public final String prefix;

    /**
     * Creates the key builder.
     *
     * @param prefix full RM key prefix (the value of {@code config.rm_key_prefix()}), no trailing colon
     */
    public RMKeys(String prefix) {
        this.prefix = Objects.requireNonNull(prefix, "prefix");
    }

    /**
     * Returns the full RM key prefix without the trailing colon.
     *
     * @return the prefix
     */
    public String prefix() {
        return prefix;
    }

    // ---- per-scope Pod pool

    /**
     * ZSET: pod_id -> creation order (all Pods of the scope = in_use + idle). ZCARD takes part in the
     * max_pods check.
     *
     * @param scopeId scope id
     * @return key
     */
    public String scopePods(String scopeId) {
        return prefix + ":resource:scope:" + scopeId + ":pods";
    }

    /**
     * SET: idle pod_ids. SCARD = number of idle Pods; acquire takes warm Pods from here.
     *
     * @param scopeId scope id
     * @return key
     */
    public String scopeIdle(String scopeId) {
        return prefix + ":resource:scope:" + scopeId + ":idle";
    }

    /**
     * HASH: min_idle_pods / max_pods / pod_ttl / pod_spec(json) / deploy_ver / generation (the
     * generation sunset marker of config_refresh, the only writer is bump_generation).
     *
     * @param scopeId scope id
     * @return key
     */
    public String scopeConfig(String scopeId) {
        return prefix + ":resource:scope:" + scopeId + ":config";
    }

    /**
     * ZSET: deploy placeholder token -> deadline (second-level timestamp).
     *
     * <p>Counts towards max_pods (prevents concurrent over-provisioning); score=deadline lets the gate
     * atomically clear crash leftovers (after a hard process crash no in-process cleanup exists, and a
     * placeholder must not occupy max_pods forever).
     *
     * @param scopeId scope id
     * @return key
     */
    public String scopeDeploying(String scopeId) {
        return prefix + ":resource:scope:" + scopeId + ":deploying";
    }

    /**
     * ZSET: deploy followers (request_id -> deadline, second-level timestamp).
     *
     * <p>Waiting room of the deploy lock losers: ZCARD &lt;= pod_concurrency-1 (exactly the slots left on
     * the new Pod besides the leader session); score=deadline lets the gate atomically clear crash
     * leftovers.
     *
     * @param scopeId scope id
     * @return key
     */
    public String scopeDeployFollowers(String scopeId) {
        return prefix + ":resource:scope:" + scopeId + ":deploy_followers";
    }

    /**
     * STRING: sunset drain deadline timestamp (seconds). Exists iff a drain epoch is active.
     *
     * <p>Stamped by update_pool_config when it detects Pods lagging in version/generation (value = now +
     * session_ttl, EX the same value + DRAIN_SLACK_S as crash fallback); meanwhile the capacity cap of
     * LUA_ACQUIRE / LUA_PLACEHOLDER is +SURGE_MARGIN and reclaim postpones stale Pods until after the
     * deadline; once every stale Pod is collected reclaim DELetes it actively (the TTL is only a crash
     * fallback, not the normal termination path).
     *
     * @param scopeId scope id
     * @return key
     */
    public String scopeDrainUntil(String scopeId) {
        return prefix + ":resource:scope:" + scopeId + ":drain_until";
    }

    /**
     * HASH: external Pod declaration table of routing mode (pod name -> JSON{host, declared_ts}).
     *
     * <p>Declarations are persisted (register_pods writes the declaration before registering; crashes are
     * self-healed by the adopt loop); <b>membership is the only criterion of the version/generation
     * exemption</b> (shared by five places: LUA_ACQUIRE reuse filter, reclaim, has_lagged_pods,
     * sunset_pending_pods and SM soft removal) -- when a scope is deleted / excluded by routing this key
     * is DELeted, the external Pods immediately lose the exemption and return to the regular gen-lag
     * sunset reclaim (purge still skips the physical delete, aligned with the delete behaviour of full
     * mode). The key is inside the {resource_manager} tag, in the same slot as the other per-scope keys.
     *
     * @param scopeId scope id
     * @return key
     */
    public String scopeDeclared(String scopeId) {
        return prefix + ":resource:scope:" + scopeId + ":declared";
    }

    // ---- Pod level

    /**
     * HASH: scope_id / pod_sse_url / pod_ip / namespace / phase / created_ts / deploy_ver / sse_port /
     * health_path / generation (generation stamp at registration time).
     *
     * @param podId Pod id
     * @return key
     */
    public String podInfo(String podId) {
        return prefix + ":resource:pod:" + podId + ":info";
    }

    /**
     * STRING: idle start timestamp (reclaim timer). Exists iff the Pod is in scope:idle.
     *
     * @param podId Pod id
     * @return key
     */
    public String podIdleSince(String podId) {
        return prefix + ":resource:pod:" + podId + ":idle_since";
    }

    /**
     * STRING: consecutive health probe failures (scenario N; reset on success, cleared on purge).
     *
     * @param podId Pod id
     * @return key
     */
    public String podHealthFails(String podId) {
        return prefix + ":resource:pod:" + podId + ":health_fails";
    }

    /**
     * SET: every pod_id (orphan reconciliation / enumeration).
     *
     * @return key
     */
    public String podsAll() {
        return prefix + ":resource:pods:all";
    }

    // ---- scope index (2026-11: replaces the full-database SCAN enumeration)

    /**
     * SET: every known scope_id -- the only steady-state enumeration source of {@code known_scope_ids}.
     *
     * <p>Writers = {@code save_scope_config} / {@code bump_generation} (SADD in the same transaction as
     * the config hash), remover = {@code forget_scope}. <b>Must never degrade to SCAN enumeration</b>:
     * the cost of {@code SCAN MATCH} on a shared Redis is proportional to the whole database's key count
     * (a single run measured 390s with 1.13 million keys in production), while autoscale/reclaim tick
     * every second. Index drift (keys deleted by hand / interrupted backfill) self-heals because every
     * config_sync push re-SADDs all existing scopes.
     *
     * @return key
     */
    public String scopesIndex() {
        return prefix + ":resource:scopes:all";
    }

    /**
     * SET: scope_ids that have an external declaration table (enumeration source of
     * {@code declared_scope_ids}, same reasoning as above).
     *
     * @return key
     */
    public String declaredIndex() {
        return prefix + ":resource:scopes:declared";
    }

    /**
     * STRING: marker that the index backfill completed (one Redis pays for the full SCAN only once).
     *
     * @return key
     */
    public String scopesReindexed() {
        return prefix + ":resource:scopes:reindexed";
    }

    /**
     * STRING: backfill mutual-exclusion lease (when several replicas start at once only one scans; has a
     * TTL so it can be retried).
     *
     * @return key
     */
    public String scopesReindexLease() {
        return prefix + ":resource:scopes:reindex_lease";
    }

    // ---- leader locks (deploy per scope; autoscale / reclaim / watch / reconcile per tick)

    /**
     * Per-scope deploy lock.
     *
     * @param scopeId scope id
     * @return key
     */
    public String lockDeploy(String scopeId) {
        return prefix + ":lock:rm:deploy:" + scopeId;
    }

    /**
     * Autoscale tick lock.
     *
     * @return key
     */
    public String lockAutoscale() {
        return prefix + ":lock:rm:autoscale";
    }

    /**
     * Reclaim tick lock.
     *
     * @return key
     */
    public String lockReclaim() {
        return prefix + ":lock:rm:reclaim";
    }

    /**
     * Watch tick lock.
     *
     * @return key
     */
    public String lockWatch() {
        return prefix + ":lock:rm:watch";
    }

    /**
     * Reconcile tick lock.
     *
     * @return key
     */
    public String lockReconcile() {
        return prefix + ":lock:rm:reconcile";
    }
}
