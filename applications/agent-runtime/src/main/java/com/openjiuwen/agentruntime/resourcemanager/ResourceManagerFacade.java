/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Component;

/**
 * Port of agent_runtime/resource_manager/facade.py.
 *
 * <p>ResourceManagerFacade: the in-process entry point for SM -> RM calls (thin wrapper, the logic lives
 * in the orchestrator). Method and error-code contracts follow SM design section 13.1 / RM design
 * section 2:
 * <ul>
 * <li>acquire(scope_id, pod_spec, pool_config, request_id) -> {pod_id, pod_sse_url}; failures raise
 * MaxPodsReached / DeployFailed / PodsStartingUp (the SM route catches and maps them to
 * NO_POD_AVAILABLE; PodsStartingUp = a new Pod is cold starting, not capped).</li>
 * <li>idle_consider(pod_id, scope_id) -> {transitioned_to_idle: bool}, idempotent.</li>
 * <li>update_pool_config(scope_id, pool_config, pod_spec?) -> {updated: bool} (triggered by
 * config_sync).</li>
 * <li>bump_generation(scope_id) -> int (generation sunset triggered by config_refresh, returns the new
 * generation).</li>
 * <li>sunset_pending_pods(scope_id) -> list[str] (pre-gate of config_refresh: registered Pods lagging in
 * generation; non-empty = the previous sunset has not finished, refresh answers 409 to serialize).</li>
 * <li>cleanup(namespace?, label_selector?) -> int (operator batch delete, delegated by the SM's
 * /cleanup).</li>
 * <li>register_pods / deregister_pods / declared_pods / drop_declared (routing supply mode, 2026-10):
 * declaration/registration/deregistration of externally pre-built Pods; register/deregister are
 * delegated by the SM's /register_pods / /deregister_pods, declared_pods serves the SM soft-removal
 * exemption query, drop_declared serves the declaration cleanup of the config_store scope delete path
 * (exemption lifted).</li>
 * </ul>
 */
@Component
public class ResourceManagerFacade {

    private final ResourceOrchestrator orchestrator;

    /** RM state facade (public for parity with Python's {@code facade.state}). */
    public final ResourceState state;

    /**
     * Creates the facade; the state is the orchestrator's own ({@code self.state = orchestrator.state}).
     *
     * @param orchestrator resource orchestrator
     */
    public ResourceManagerFacade(ResourceOrchestrator orchestrator) {
        this.orchestrator = Objects.requireNonNull(orchestrator, "orchestrator");
        this.state = Objects.requireNonNull(orchestrator.state, "orchestrator.state");
    }

    /**
     * RM state accessor.
     *
     * @return the state facade
     */
    public ResourceState state() {
        return state;
    }

    /**
     * Acquires a Pod for the scope with an empty request id.
     *
     * @param scopeId scope id
     * @param podSpec Pod spec
     * @param poolConfig pool config
     * @return {pod_id, pod_sse_url}
     */
    public Map<String, String> acquire(String scopeId, Map<String, Object> podSpec,
                                       Map<String, Object> poolConfig) {
        return acquire(scopeId, podSpec, poolConfig, "");
    }

    /**
     * Acquires a Pod for the scope (warm reuse or deploy).
     *
     * @param scopeId scope id
     * @param podSpec Pod spec
     * @param poolConfig pool config
     * @param requestId request id (idempotency key)
     * @return {pod_id, pod_sse_url}
     */
    public Map<String, String> acquire(String scopeId, Map<String, Object> podSpec,
                                       Map<String, Object> poolConfig, String requestId) {
        return orchestrator.acquire(scopeId, podSpec, poolConfig, requestId);
    }

    /**
     * Considers the Pod idle (idempotent).
     *
     * @param podId Pod id
     * @param scopeId scope id
     * @return {transitioned_to_idle: bool}
     */
    public Map<String, Boolean> idleConsider(String podId, String scopeId) {
        return orchestrator.idleConsider(podId, scopeId);
    }

    /**
     * Updates the pool config without a Pod spec.
     *
     * @param scopeId scope id
     * @param poolConfig pool config
     * @return {updated: bool}
     */
    public Map<String, Boolean> updatePoolConfig(String scopeId, Map<String, Object> poolConfig) {
        return updatePoolConfig(scopeId, poolConfig, null);
    }

    /**
     * Updates the pool config (triggered by config_sync).
     *
     * @param scopeId scope id
     * @param poolConfig pool config
     * @param podSpec Pod spec, {@code null} when not pushed
     * @return {updated: bool}
     */
    public Map<String, Boolean> updatePoolConfig(String scopeId, Map<String, Object> poolConfig,
                                                 Map<String, Object> podSpec) {
        return orchestrator.updatePoolConfig(scopeId, poolConfig, podSpec);
    }

    /**
     * Triggered by config_refresh: scope generation +1 (atomic HINCRBY), returns the new generation.
     *
     * @param scopeId scope id
     * @return new generation
     */
    public int bumpGeneration(String scopeId) {
        return orchestrator.bumpGeneration(scopeId);
    }

    /**
     * Pre-gate of config_refresh: registered Pods whose generation lags behind the current config
     * (draining ones included).
     *
     * <p>Non-empty -> the sunset of the previous refresh has not finished and the refresh should be
     * rejected with 409 (serialization: prevents multi-generation sunsets piling up and squatting on
     * max_pods).
     *
     * @param scopeId scope id
     * @return lagging pod ids
     */
    public List<String> sunsetPendingPods(String scopeId) {
        return orchestrator.sunsetPendingPods(scopeId);
    }

    /**
     * Operator batch delete with the default namespace and selector.
     *
     * @return number of deleted Pods
     */
    public int cleanup() {
        return cleanup(null, null);
    }

    /**
     * Operator batch delete (delegated by the SM's /cleanup).
     *
     * @param namespace namespace, {@code null} = default
     * @param labelSelector label selector, {@code null} = default
     * @return number of deleted Pods
     */
    public int cleanup(String namespace, String labelSelector) {
        return orchestrator.cleanup(namespace, labelSelector);
    }

    /**
     * Every scope known to the RM (enumeration of scope:config keys).
     *
     * <p>Needed by the "deleted scope drain convergence" of config_sync: after the DB row is deleted the
     * service has forgotten it, and the RM-side config key is the real source of phantom pre-warming (see
     * ConfigStore spread 3).
     *
     * @return scope ids
     */
    public List<String> knownScopeIds() {
        return orchestrator.knownScopeIds();
    }

    // -------------------------------------------------------------- external supply (routing mode)

    /**
     * Declares and registers externally pre-built Pods.
     *
     * @param scopeId scope id
     * @param pods Pod declarations, may be {@code null}
     * @return result payload
     */
    public Map<String, Object> registerPods(String scopeId, List<Map<String, Object>> pods) {
        return orchestrator.registerPods(scopeId, pods);
    }

    /**
     * Deregisters externally pre-built Pods.
     *
     * @param scopeId scope id
     * @param pods Pod names, may be {@code null}
     * @return result payload
     */
    public Map<String, Object> deregisterPods(String scopeId, List<String> pods) {
        return orchestrator.deregisterPods(scopeId, pods);
    }

    /**
     * External Pod names declared for the scope (SM soft-removal exemption query; always empty in full
     * mode).
     *
     * @param scopeId scope id
     * @return sorted names
     */
    public List<String> declaredPods(String scopeId) {
        return state.declaredNames(scopeId);
    }

    /**
     * Clears the declaration table (scope deleted / excluded by routing): external Pods lose the version
     * exemption and return to the regular gen-lag sunset reclaim (purge still does not physically delete).
     *
     * @param scopeId scope id
     * @return number of removed declarations
     */
    public int dropDeclared(String scopeId) {
        return state.dropDeclared(scopeId);
    }
}
