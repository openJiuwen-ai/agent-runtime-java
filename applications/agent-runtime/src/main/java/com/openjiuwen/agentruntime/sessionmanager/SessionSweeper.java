/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import com.openjiuwen.agentruntime.resourcemanager.ResourceManagerFacade;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of agent_runtime/session_manager/sweeper.py.
 *
 * <p>SM background sweeper (SM design section 5.4): an expiry pass plus an empty-pod pass, with leader
 * election on every tick.
 * <ul>
 *   <li>Expiry pass: scan the global {@code session_expiry} set and run LUA_EVICT for each entry (releases
 *       quota and wakes waiters). This is the only reclaim path for abandoned sessions that will never be
 *       accessed again.</li>
 *   <li>Empty-pod pass: scan {@code pods:registered}; pods with SCARD==0 are de-duplicated atomically by
 *       LUA_SWEEP_IDLE_NOTIFY and ZREM-ed from the candidates, then a fire-and-forget idle_consider is sent
 *       (RM moves the pod to the idle warm pool).</li>
 * </ul>
 *
 * <p>Leader election: a tick-level SET NX EX 2 (only one replica sweeps at a time). This class only provides
 * {@link #sweepOnce()}; scheduling is injected by main through
 * {@code SystemContext.create_single_leader_job}.
 *
 * <p>Holds no in-process mutable state apart from the small bounded executor used for the fire-and-forget
 * idle_consider calls; call {@link #close()} on shutdown.
 *
 * @since 2026-12-18
 */
public class SessionSweeper implements AutoCloseable {
    /** Tick is 1 s; leave some margin. */
    public static final int SWEEP_LOCK_TTL = 2;

    /** idle_notified expires and is re-sent automatically (EX 60 inside the script). */
    public static final int IDLE_CONSIDER_RETRY_AFTER = 60;

    private static final Logger LOG = LoggerFactory.getLogger(SessionSweeper.class);

    private static final int IDLE_CONSIDER_THREADS = 4;

    private static final int IDLE_CONSIDER_QUEUE = 1024;

    private final SessionState state;

    private final ResourceManagerFacade rm;

    private final Clock clock;

    private final ThreadPoolExecutor idleConsiderExecutor;

    /**
     * Creates the sweeper with the system UTC clock.
     *
     * @param smState session manager Redis state
     * @param rmFacade in-process resource manager facade
     */
    public SessionSweeper(SessionState smState, ResourceManagerFacade rmFacade) {
        this(smState, rmFacade, Clock.systemUTC());
    }

    /**
     * Creates the sweeper.
     *
     * @param smState session manager Redis state
     * @param rmFacade in-process resource manager facade
     * @param clock clock used for the expiry pass ("now" in Unix seconds)
     */
    public SessionSweeper(SessionState smState, ResourceManagerFacade rmFacade, Clock clock) {
        this.state = Objects.requireNonNull(smState, "smState");
        this.rm = Objects.requireNonNull(rmFacade, "rmFacade");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.idleConsiderExecutor = new ThreadPoolExecutor(
                IDLE_CONSIDER_THREADS, IDLE_CONSIDER_THREADS, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(IDLE_CONSIDER_QUEUE), new IdleConsiderThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
        this.idleConsiderExecutor.allowCoreThreadTimeOut(true);
    }

    /**
     * One tick: take the lock, then the expiry pass, then the empty-pod pass.
     */
    public void sweepOnce() {
        String token = UUID.randomUUID().toString().replace("-", "");
        if (!state.tryLock(state.k().lockSweep(), SWEEP_LOCK_TTL, token)) {
            // Another replica sweeps in this tick; skip.
            return;
        }
        try {
            expiryPass();
            emptyPodPass();
        } finally {
            state.unlock(state.k().lockSweep(), token);
        }
    }

    /**
     * Stops the idle_consider executor; pending calls are dropped (they self-heal after idle_notified expiry).
     */
    @Override
    public void close() {
        idleConsiderExecutor.shutdownNow();
    }

    // -------------------------------------------------------------- expiry pass

    private void expiryPass() {
        long now = clock.instant().getEpochSecond();
        for (String sessionId : state.dueSessionIds(now)) {
            Optional<Map<String, String>> result = state.evict(sessionId);
            if (result.isPresent() && !result.get().isEmpty()) {
                Map<String, String> evicted = result.get();
                LOG.info("sweep evict expired session: session={} scope={} pod={} remaining={}",
                        sessionId, evicted.get("scope_id"), evicted.get("pod_id"), evicted.get("remaining"));
            }
        }
    }

    // -------------------------------------------------------------- empty-pod pass

    /**
     * The only trigger point of idle_consider.
     *
     * <p>Covers all three causes of an empty pod (expiry evict / lazy evict / orphan pod that was acquired but
     * never placed); only when notified is true is a fire-and-forget call made, and a failure self-heals via
     * the 60 s idle_notified expiry re-send.
     */
    private void emptyPodPass() {
        for (String entry : state.registeredPods()) {
            int sep = entry.indexOf(':');
            String scopeId = sep < 0 ? entry : entry.substring(0, sep);
            String podId = sep < 0 ? "" : entry.substring(sep + 1);
            if (podId.isEmpty()) {
                // Malformed key (scope_id without ':'), defensive.
                continue;
            }
            boolean notified = state.sweepIdleNotify(scopeId, podId);
            if (notified) {
                LOG.info("sweep idle_consider: scope={} pod={}", scopeId, podId);
                fireIdleConsider(podId, scopeId);
            }
        }
    }

    /**
     * Does not wait: a failure does not block the sweeper; idle_notified expires after 60 s and the call can be
     * re-sent.
     */
    private void fireIdleConsider(String podId, String scopeId) {
        Runnable call = () -> {
            try {
                rm.idleConsider(podId, scopeId);
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception": self-healing path, log and do not interrupt.
                LOG.error("idle_consider failed (will retry after idle_notified expiry): pod={} scope={}",
                        podId, scopeId, exc);
            }
        };
        try {
            idleConsiderExecutor.execute(call);
        } catch (RejectedExecutionException exc) {
            // Executor shut down or saturated (Python: no running loop -> return); idle_notified expiry re-sends.
            LOG.debug("idle_consider not scheduled: pod={} scope={} reason={}", podId, scopeId, exc.toString());
        }
    }

    /**
     * Port of agent_runtime/session_manager/sweeper.py (named daemon threads for the idle-consider tasks).
     *
     * @since 2026-12-18
     */
    private static final class IdleConsiderThreadFactory implements ThreadFactory {
        private final AtomicInteger seq = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "idle-consider-" + seq.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((t, e) ->
                    LOG.error("uncaught exception in thread {}", t.getName(), e));
            return thread;
        }
    }
}
