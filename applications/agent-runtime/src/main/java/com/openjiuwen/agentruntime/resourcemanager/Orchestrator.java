/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import com.openjiuwen.agentruntime.SpecFields;

import java.util.Map;

/**
 * Port of agent_runtime/resource_manager/orchestrator.py (module-level constants and functions).
 *
 * <p>RM orchestration (RM design section 5.2 / 5.3): acquire / idle_consider / update_pool_config / cleanup;
 * the orchestration itself lives in {@link ResourceOrchestrator}.
 *
 * <p>Acquire decision: reuse a warm Pod (filtered by deploy_ver) -> no warm Pod and max_pods not reached:
 * elect a leader and deploy +1 -> cap reached: MaxPodsReached. Deploys are serialised by a per-scope lock
 * (prevents concurrent over-provisioning); while another replica is deploying, this request waits briefly
 * and then re-runs ACQUIRE to reuse its result; lock losers enter the follower waiting room (capacity pc-1,
 * overflow fails fast with PodsStartingUp = cold start in progress, not the max_pods cap).
 *
 * <p>Red line: every error path must clear the deploying placeholder (otherwise max_pods stays inflated
 * forever).
 */
public final class Orchestrator {

    /** Idempotency cache window of acquire results (seconds). */
    public static final int ACQUIRE_IDEM_TTL = 60;

    /** Per-scope deploy lock TTL (seconds; covers ready_timeout 300s plus a margin). */
    public static final int DEPLOY_LOCK_TTL = 360;

    /** Follower polling interval in seconds (the old loser spin interval is kept). */
    public static final double DEPLOY_WAIT_ON_BUSY = 0.3;

    /** Follower wait cap = ready_timeout + this margin (registration overhead), seconds. */
    public static final int FOLLOWER_WAIT_MARGIN = 10;

    /**
     * Upper bound of no_config re-runs inside acquire (a truly abnormal state stays bounded, no hot spin).
     */
    public static final int NO_CONFIG_MAX_LOOPS = 5;

    /** Back-off of a no_config re-run in seconds (normally one retry passes after the first-seen config). */
    public static final double NO_CONFIG_BACKOFF_SEC = 0.2;

    /** Interval of the follower progress INFO line in seconds (rate limited). */
    public static final int FOLLOWER_PROGRESS_LOG_SEC = 5;

    /**
     * Crash fallback slack of the drain epoch key TTL in seconds (covers reconcile 30s + reclaim 1s tick +
     * leader election jitter; the normal termination is reclaim DELeting the key once everything is collected,
     * the TTL only prevents a dangling surge after the process died for good).
     */
    public static final int DRAIN_SLACK_S = 60;

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private Orchestrator() {
    }

    /**
     * Fingerprint of the deploy subset of a pod_spec (Python {@code _deploy_ver}).
     *
     * <p>Same algorithm and fields as SM {@code Template.deploy_ver()}; both sides must agree because the
     * class-A version filter depends on it. kubeconfig is not part of the fingerprint (class-B exception).
     *
     * <p>The spec first goes through normalize_pod_spec (which only fills missing canonical default keys and
     * never changes values): the pod_spec may come from the Redis pod_spec_json cache, and when container
     * fields are added later the old cache lacks the new keys; filling the defaults (== old behaviour) makes
     * the fingerprint equal to a fresh one -> no spurious class-A sunset; behavioural new keys should sunset,
     * and then the sunset is correct.
     *
     * @param podSpec pod spec
     * @return deploy fingerprint
     */
    public static String deployVer(Map<String, Object> podSpec) {
        return SpecFields.deployFingerprint(podSpec);
    }

    /**
     * Monotonic clock in seconds (Python {@code monotonic_now}; injected by sweeper tests).
     *
     * @return monotonic seconds
     */
    public static double monotonicNow() {
        return System.nanoTime() / NANOS_PER_SECOND;
    }

    /**
     * Runs a cleanup step with the thread's interrupt flag cleared, then restores the flag.
     *
     * <p>Java counterpart of Python cleanup in {@code finally} / {@code except BaseException} after a
     * {@code CancelledError}: asyncio delivers the cancellation once and later awaits still run, whereas an
     * interrupted Java thread makes the Redis client abort every command. Without this, a cancelled deploy
     * would leak its deploy lock, its follower slot or its deploying placeholder.
     *
     * @param action cleanup step
     */
    static void runUninterruptibly(Runnable action) {
        final boolean interrupted = Thread.interrupted();
        try {
            action.run();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
