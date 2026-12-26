/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

/**
 * Port of agent_runtime/session_manager/orchestrator.py (module-level constants).
 *
 * <p>Overload parameters of the session manager route loop (SM design section 7 default table).
 *
 * @since 2026-12-18
 */
public final class Orchestrator {
    /**
     * Margin added to {@code template.ready_timeout} to derive the total route budget (acquire tail and
     * re-arbitration).
     */
    public static final double ROUTE_BUDGET_MARGIN_SEC = 10.0;

    /**
     * "Scope full" sentinel for {@code route_place} in the routing supply mode
     * ({@code AGENT_RUNTIME_DEPLOY_MODE=routing}).
     *
     * <p>Step 7 of LUA_ROUTE_PLACE compares the SM candidate set size ({@code ZCARD(#pods)}) with
     * {@code max_pods} to decide {@code scope_full}, while idle pods are removed from the candidate
     * set by LUA_SWEEP_IDLE_NOTIFY (so the candidate count is roughly the number of busy pods). When
     * more external pods are registered than the derived {@code max_pods} (ceil(sc/pc)), the check
     * would report "full" by mistake and never yield {@code need_acquire}, stranding idle external
     * pods. In routing mode capacity is governed by the declaration table (whatever is registered
     * is usable), so this check is bypassed; the scope_concurrency / pod_concurrency gates still
     * apply, and the max check of the RM LUA_ACQUIRE remains the backstop (all busy and no idle pod
     * yields max_reached).
     */
    public static final int ROUTING_MAX_PODS_SENTINEL = 1_000_000_000;

    private Orchestrator() {
    }
}
