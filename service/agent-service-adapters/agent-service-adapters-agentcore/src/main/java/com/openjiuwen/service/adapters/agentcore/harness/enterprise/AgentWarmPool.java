/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.service.adapters.agentcore.enterprise.tenant.AgentManager;
import com.openjiuwen.service.adapters.agentcore.enterprise.tenant.TenantAgentPool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Keeps the agent of the most recently used slot built and ready (design A9; port of the Python
 * {@code AgentWarmPool}).
 *
 * <p>Python prepares the agent of a session before its first message arrives. A Java agent is built for a
 * tenant, a slot and a variant that only a request can name, so this pool works from the requests it served:
 * it remembers how the agent of the recently used slots was built, keeps a pin on the ready agents, and
 * rebuilds them in the background when the agent pool no longer holds them, for instance after an
 * invalidation or after their tenant was evicted. A ready agent keeps its tenant from going idle.
 *
 * <p>Background preparation pauses while a request is served: a request first waits for the preparations that
 * are running, so two agents are never built at the same time, and the next preparation starts after the last
 * request ended and a cooldown passed. At most {@code maxReadySlots} agents are kept ready and
 * {@code maxConcurrency} are built at the same time. Agents of the channels {@code acp} and {@code a2a} are
 * never prepared in the background.
 *
 * <p>The switch {@code JIUWENSWARM_AGENT_PREWARM} turns the pool on; an unrecognized value is ignored with a
 * warning. The pool is a decorator: every request still gets its agent from the agent pool it wraps.
 *
 * @since 2026-12-26
 */
public final class AgentWarmPool implements AgentPool {
    /**
     * Environment variable that turns background preparation on: {@code 1}, {@code true}, {@code yes} or
     * {@code on}.
     */
    public static final String PREWARM_ENVIRONMENT = "JIUWENSWARM_AGENT_PREWARM";

    /** Channels whose agents are never prepared in the background. */
    public static final Set<String> EXCLUDED_CHANNELS = Set.of("acp", "a2a");

    /** Default number of agents built at the same time. */
    public static final int DEFAULT_MAX_CONCURRENCY = 1;

    /** Default number of agents kept ready. */
    public static final int DEFAULT_MAX_READY_SLOTS = 1;

    /** Default pause before the next background preparation starts. */
    public static final Duration DEFAULT_BACKGROUND_COOLDOWN = Duration.ofMillis(250);

    /** How many recently used slots the pool remembers. */
    private static final int MAX_DESIRED_KEYS = 16;
    private static final String DEFAULT_CHANNEL = "default";
    private static final Set<String> ON_VALUES = Set.of("1", "true", "yes", "on");
    private static final Set<String> OFF_VALUES = Set.of("0", "false", "no", "off");
    private static final Logger LOG = LoggerFactory.getLogger(AgentWarmPool.class);

    private final TenantAgentPool pool;
    private final int maxConcurrency;
    private final int maxReadySlots;
    private final Duration backgroundCooldown;
    private final ScheduledThreadPoolExecutor worker;
    private final ReentrantLock lock = new ReentrantLock();

    /** Signals that a background preparation ended, to the requests waiting for one. */
    private final Condition preparationEnded = lock.newCondition();

    /** Signals that no preparation runs or is scheduled, to a caller of {@link #awaitIdle}. */
    private final Condition idle = lock.newCondition();

    /** The recently used slots, least recently used first. */
    private final Map<WarmKey, Recipe> desired = new LinkedHashMap<>();
    private final Map<WarmKey, Slot> slots = new HashMap<>();

    /** The keys waiting for a background preparation, most recently used first. */
    private final Deque<WarmKey> pending = new ArrayDeque<>();

    /** The keys whose background preparation is running. */
    private final Set<WarmKey> preparing = new HashSet<>();
    private final Map<WarmKey, String> failed = new HashMap<>();
    private final Map<AgentPool.Lease<?>, Claim> served = new IdentityHashMap<>();
    private int foreground;
    private boolean isPumpScheduled;
    private boolean isClosed;

    /**
     * Creates a pool with the Python defaults.
     *
     * @param pool the agent pool that lends and keeps the agents
     */
    public AgentWarmPool(TenantAgentPool pool) {
        this(pool, DEFAULT_MAX_CONCURRENCY, DEFAULT_MAX_READY_SLOTS, DEFAULT_BACKGROUND_COOLDOWN);
    }

    /**
     * Creates a pool with explicit limits.
     *
     * @param pool the agent pool that lends and keeps the agents
     * @param maxConcurrency agents built at the same time in the background
     * @param maxReadySlots agents kept ready, the ones being prepared included
     * @param backgroundCooldown pause before the next background preparation starts
     */
    public AgentWarmPool(TenantAgentPool pool, int maxConcurrency, int maxReadySlots,
            Duration backgroundCooldown) {
        this.pool = Objects.requireNonNull(pool, "pool is required");
        this.maxConcurrency = Math.max(1, maxConcurrency);
        this.maxReadySlots = Math.max(1, maxReadySlots);
        this.backgroundCooldown = backgroundCooldown == null || backgroundCooldown.isNegative()
                ? Duration.ZERO : backgroundCooldown;
        this.worker = new ScheduledThreadPoolExecutor(this.maxConcurrency, prewarmThreads());
    }

    /** What an agent is kept ready for: the tenant, the channel and the slot inside the tenant. */
    public record WarmKey(String tenantKey, String channel, String slot) {
        /**
         * Creates a key with a normalized channel, blank channels becoming the default channel.
         *
         * @param tenantKey the tenant key
         * @param channel the channel of the request, blank for the default channel
         * @param slot the slot inside the tenant
         * @return the normalized key
         */
        static WarmKey of(String tenantKey, String channel, String slot) {
            String text = channel == null ? "" : channel.strip();
            return new WarmKey(tenantKey, text.isEmpty() ? DEFAULT_CHANNEL : text, slot);
        }
    }

    /** How the agent of a request was found. */
    public enum Status {
        /** Taken from an agent the pool had ready. */
        READY,
        /** Built for the request, or taken over from a preparation that was still running. */
        WARMING,
        /** Served without the pool: an excluded channel, or the pool is closed. */
        BYPASSED
    }

    /** What the pool currently holds. */
    public record Stats(int target, int ready, int warming, int failed, int stale) {
    }

    /** An agent kept ready. */
    private record Slot(WarmKey key, Object agent) {
    }

    /** A request the pool served: which key it claimed and how its agent was found. */
    private record Claim(WarmKey key, Status status) {
    }

    /** How the agent of a key is borrowed from the agent pool and given back. */
    private record Recipe(Object variant, Supplier<AgentPool.Lease<?>> borrow,
            Consumer<AgentPool.Lease<?>> giveBack) {
    }

    /**
     * Reads the switch from the environment, as Python does: the pool is on only when the value says so.
     *
     * @param environment the environment variables
     * @return whether background preparation is switched on
     */
    public static boolean enabledByEnv(Function<String, String> environment) {
        String raw = environment.apply(PREWARM_ENVIRONMENT);
        String value = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (ON_VALUES.contains(value)) {
            return true;
        }
        if (!value.isEmpty() && !OFF_VALUES.contains(value)) {
            LOG.warn("[AgentWarmPool] ignoring unrecognized {} value {}; keeping prewarming disabled",
                    PREWARM_ENVIRONMENT, value);
        }
        return false;
    }

    /**
     * Lends an agent to a request of the default channel.
     *
     * @param tenantKey the tenant of the request
     * @param slot the slot inside the tenant
     * @param variant what the agent is built for
     * @param factory builds an agent when none can be reused
     * @param disposer releases an agent the pool discards, and one that is not pooled
     * @param <T> the agent type
     * @return the lease of the agent
     */
    @Override
    public <T> AgentPool.Lease<T> acquire(String tenantKey, String slot, Object variant,
            Supplier<? extends T> factory, AgentPool.Disposer<T> disposer) {
        return acquire(WarmKey.of(tenantKey, DEFAULT_CHANNEL, slot), variant, factory, disposer);
    }

    /**
     * Lends an agent to a request of one channel. The request waits for the background preparations that are
     * running, then takes its agent from the agent pool. An agent the pool had ready is handed over to the
     * request, which holds it from then on.
     *
     * @param key the tenant, channel and slot of the request
     * @param variant what the agent is built for
     * @param factory builds an agent when none can be reused
     * @param disposer releases an agent the pool discards, and one that is not pooled
     * @param <T> the agent type
     * @return the lease of the agent
     */
    public <T> AgentPool.Lease<T> acquire(WarmKey key, Object variant, Supplier<? extends T> factory,
            AgentPool.Disposer<T> disposer) {
        WarmKey normalized = WarmKey.of(key.tenantKey(), key.channel(), key.slot());
        if (EXCLUDED_CHANNELS.contains(normalized.channel()) || !beginForeground()) {
            return pool.acquire(normalized.tenantKey(), normalized.slot(), variant, factory, disposer);
        }
        boolean isHandedOver = false;
        try {
            AgentPool.Lease<T> lease = pool.acquire(normalized.tenantKey(), normalized.slot(), variant, factory,
                    disposer);
            claim(normalized, lease, new Recipe(variant,
                    () -> pool.acquire(normalized.tenantKey(), normalized.slot(), variant, factory, disposer),
                    held -> pool.release(cast(held), disposer)));
            isHandedOver = true;
            return lease;
        } finally {
            if (!isHandedOver) {
                endForeground();
            }
        }
    }

    /**
     * Returns how the agent of a lease this pool handed out was found.
     *
     * @param lease the lease the pool handed out
     * @return how the agent was found, or {@code null} for another lease
     */
    public Status statusOf(AgentPool.Lease<?> lease) {
        lock.lock();
        try {
            Claim claim = served.get(lease);
            Status status = null;
            if (claim != null) {
                status = claim.status();
            }
            return status;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Takes a lent agent back and ends the request served in the foreground.
     *
     * @param lease the lease returned by {@link #acquire}
     * @param disposer releases an agent that is not pooled
     * @param <T> the agent type
     */
    @Override
    public <T> void release(AgentPool.Lease<T> lease, AgentPool.Disposer<T> disposer) {
        Claim claim;
        lock.lock();
        try {
            claim = served.remove(lease);
        } finally {
            lock.unlock();
        }
        pool.release(lease, disposer);
        if (claim != null) {
            endForeground();
        }
    }

    /**
     * Clears the runtime of a session in every agent and stops keeping an agent of that session ready: a
     * deleted session is never prepared again.
     *
     * @param sessionId the session
     * @return whether at least one agent handled the session
     */
    @Override
    public boolean cleanupSessionRuntime(String sessionId) {
        List<Slot> stale = new ArrayList<>();
        lock.lock();
        try {
            if (sessionId != null && !sessionId.isBlank()) {
                // A copy: a key is forgotten while the keys are iterated.
                for (WarmKey key : new ArrayList<>(desired.keySet())) {
                    if (key.slot().contains(sessionId)) {
                        forget(key, stale);
                    }
                }
            }
        } finally {
            lock.unlock();
        }
        unpin(stale);
        return pool.cleanupSessionRuntime(sessionId);
    }

    /**
     * Returns what the pool currently holds.
     *
     * @return the current target, ready, warming, failed and stale slot counts
     */
    public Stats stats() {
        lock.lock();
        try {
            int stale = (int) slots.keySet().stream().filter(key -> !desired.containsKey(key)).count();
            return new Stats(desired.size(), slots.size(), preparing.size() + pending.size(), failed.size(),
                    stale);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits until no background preparation runs or is scheduled.
     *
     * @param timeout how long to wait at most
     * @return whether the pool is idle
     * @throws InterruptedException when the waiting thread is interrupted
     */
    public boolean awaitIdle(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        lock.lock();
        try {
            while (isPumpScheduled || !preparing.isEmpty()) {
                if (!idle.await(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    return false;
                }
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Stops the background preparation, lets go of the pins, and closes the agent pool.
     */
    @Override
    public void close() {
        List<Slot> ready;
        lock.lock();
        try {
            isClosed = true;
            preparationEnded.signalAll();
            idle.signalAll();
            ready = new ArrayList<>(slots.values());
            slots.clear();
            served.clear();
            pending.clear();
            preparing.clear();
            failed.clear();
            desired.clear();
        } finally {
            lock.unlock();
        }
        // A preparation that is running ends on its own and publishes nothing; its agent goes with the pool.
        worker.shutdown();
        unpin(ready);
        pool.close();
    }

    /**
     * Counts a request as served in the foreground and waits for the background preparations that are
     * running, so that no agent is built while another one is.
     *
     * @return whether the request counts; false once the pool is closed
     */
    private boolean beginForeground() {
        lock.lock();
        try {
            if (isClosed) {
                return false;
            }
            foreground++;
            while (!preparing.isEmpty()) {
                try {
                    preparationEnded.await();
                } catch (InterruptedException interrupted) {
                    // The request was cancelled: it must not keep waiting, whatever it does next.
                    break;
                }
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Ends a served request; when none is left, the ready agents are checked and the next preparation is due.
     */
    private void endForeground() {
        List<Slot> stale = new ArrayList<>();
        lock.lock();
        try {
            foreground = Math.max(0, foreground - 1);
            if (foreground == 0 && !isClosed) {
                refresh(stale);
                schedulePump();
            }
        } finally {
            lock.unlock();
        }
        unpin(stale);
    }

    /**
     * Remembers how the agent of a key is built and takes its ready agent for the request, as the Python
     * {@code claim} does. The key goes first in line for a new preparation.
     *
     * @param key the key of the request
     * @param lease the lease handed to the request
     * @param recipe how the agent of the key is built and given back
     * @return how the agent of the lease was found
     */
    private Status claim(WarmKey key, AgentPool.Lease<?> lease, Recipe recipe) {
        List<Slot> released = new ArrayList<>();
        Status status;
        lock.lock();
        try {
            if (isClosed) {
                return Status.BYPASSED;
            }
            desired.remove(key);
            desired.put(key, recipe);
            forgetOverflow(released);
            Slot ready = slots.remove(key);
            // The request holds the agent from now on, whether the pool had it ready or not.
            status = ready != null && ready.agent() == lease.agent() ? Status.READY : Status.WARMING;
            if (ready != null) {
                // A ready agent of another variant gave way to the one the request got.
                released.add(ready);
            }
            failed.remove(key);
            served.put(lease, new Claim(key, status));
            pending.remove(key);
            pending.addFirst(key);
        } finally {
            lock.unlock();
        }
        unpin(released);
        LOG.debug("[AgentWarmPool] claim status={} key={}", status, key);
        return status;
    }

    /**
     * Starts the next background preparations while no request is served.
     */
    private void pump() {
        List<Slot> stale = new ArrayList<>();
        lock.lock();
        try {
            isPumpScheduled = false;
            if (!isClosed && foreground == 0) {
                refresh(stale);
                while (!pending.isEmpty() && preparing.size() < maxConcurrency
                        && slots.size() + preparing.size() < maxReadySlots) {
                    WarmKey key = pending.pollFirst();
                    if (desired.containsKey(key) && !slots.containsKey(key) && !failed.containsKey(key)) {
                        preparing.add(key);
                        // Submitted under the lock: a closed pool never reaches this line.
                        worker.execute(() -> prepare(key));
                    }
                }
            }
            idle.signalAll();
        } finally {
            lock.unlock();
        }
        unpin(stale);
    }

    /**
     * Schedules the background pump after the cooldown, unless one is due already.
     */
    private void schedulePump() {
        if (isClosed || isPumpScheduled || pending.isEmpty()) {
            return;
        }
        isPumpScheduled = true;
        worker.schedule(this::pump, backgroundCooldown.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * Builds the agent of a key in the background and keeps it ready with a pin. An agent the pool does not
     * keep, for one built for another recipe meanwhile, stays with the agent pool without a pin.
     *
     * @param key the key whose agent is prepared
     */
    private void prepare(WarmKey key) {
        try {
            Recipe recipe = recipeOf(key);
            if (recipe == null) {
                // The key was forgotten while the preparation waited to start.
                return;
            }
            runPreparation(key, recipe);
        } finally {
            lock.lock();
            try {
                preparing.remove(key);
                preparationEnded.signalAll();
                schedulePump();
                idle.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Reads the recipe a key is prepared for.
     *
     * @param key the key whose recipe is read
     * @return the recipe of the key, or {@code null} when the key was forgotten
     */
    private Recipe recipeOf(WarmKey key) {
        lock.lock();
        try {
            return desired.get(key);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Runs one background preparation and records its failure, if any.
     *
     * @param key the key whose agent is prepared
     * @param recipe the recipe of the key
     */
    private void runPreparation(WarmKey key, Recipe recipe) {
        FutureTask<Boolean> preparation = new FutureTask<>(() -> {
            prepareAgent(key, recipe);
            return Boolean.TRUE;
        });
        preparation.run();
        try {
            preparation.get();
        } catch (InterruptedException interrupted) {
            LOG.warn("[AgentWarmPool] background preparation interrupted: key={} error={}", key,
                    interrupted.toString());
            fail(key, recipe, interrupted.toString());
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Error error) {
                throw error;
            }
            Throwable reported = cause;
            if (reported == null) {
                reported = failure;
            }
            LOG.warn("[AgentWarmPool] background preparation failed: key={} error={}", key,
                    reported.toString());
            fail(key, recipe, reported.toString());
        }
    }

    /**
     * Borrows the agent of a recipe and publishes it as ready when the pool keeps it.
     *
     * @param key the key whose agent is prepared
     * @param recipe the recipe of the key
     */
    private void prepareAgent(WarmKey key, Recipe recipe) {
        AgentPool.Lease<?> lease = recipe.borrow().get();
        boolean isPublished = false;
        try {
            lock.lock();
            try {
                AgentManager manager = keptManager(key);
                if (!isClosed && manager != null && lease.isPooled() && desired.get(key) == recipe) {
                    manager.pin(lease.agent());
                    slots.put(key, new Slot(key, lease.agent()));
                    failed.remove(key);
                    isPublished = true;
                }
            } finally {
                lock.unlock();
            }
        } finally {
            // The pin keeps the agent with the pool; the lease itself is no longer needed.
            recipe.giveBack().accept(lease);
        }
        if (isPublished) {
            LOG.info("[AgentWarmPool] agent prepared in the background: key={}", key);
        } else {
            fail(key, recipe, "the agent pool keeps no agent for the slot");
        }
    }

    /**
     * Records why a key has no ready agent, unless a request claimed the key again with another recipe
     * meanwhile: that recipe has not been tried. The key is prepared again once a request claims it.
     *
     * @param key the key that failed to prepare
     * @param recipe the recipe that was tried
     * @param reason why the key has no ready agent
     */
    private void fail(WarmKey key, Recipe recipe, String reason) {
        lock.lock();
        try {
            if (recipe != null && desired.get(key) == recipe) {
                failed.put(key, reason);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Drops the ready agents the agent pool no longer holds for their recipe, renews the idle time of the
     * tenants whose ready agent is still held, and puts the slots without a ready agent in line for one,
     * the least recently used first.
     *
     * @param stale receives the slots whose ready agent must be unpinned
     */
    private void refresh(List<Slot> stale) {
        Iterator<Map.Entry<WarmKey, Slot>> iterator = slots.entrySet().iterator();
        while (iterator.hasNext()) {
            Slot slot = iterator.next().getValue();
            Recipe recipe = desired.get(slot.key());
            AgentManager manager = keptManager(slot.key());
            if (recipe == null || manager == null
                    || manager.getAgentNowait(slot.key().slot(), recipe.variant()) != slot.agent()) {
                iterator.remove();
                stale.add(slot);
            } else {
                pool.touchManagerIfSame(slot.key().tenantKey(), manager);
            }
        }
        for (WarmKey key : desired.keySet()) {
            if (!slots.containsKey(key) && !preparing.contains(key) && !pending.contains(key)
                    && !failed.containsKey(key)) {
                pending.addLast(key);
            }
        }
    }

    /**
     * Forgets the oldest slots beyond what the pool remembers; their agents go to {@code released}.
     *
     * @param released receives the slots whose agents are released
     */
    private void forgetOverflow(List<Slot> released) {
        while (desired.size() > MAX_DESIRED_KEYS) {
            forget(desired.keySet().iterator().next(), released);
        }
    }

    /**
     * Forgets a key: its recipe, its place in line, its failure and its ready agent. Call it under the lock.
     *
     * @param key the key to forget
     * @param stale receives the slot whose ready agent must be unpinned
     */
    private void forget(WarmKey key, List<Slot> stale) {
        desired.remove(key);
        pending.remove(key);
        failed.remove(key);
        Slot slot = slots.remove(key);
        if (slot != null) {
            stale.add(slot);
        }
    }

    /**
     * Returns the manager kept for the tenant of a key.
     *
     * @param key the key whose tenant manager is looked up
     * @return the manager kept for the tenant, or {@code null} when none is kept or the pool is closed
     */
    private AgentManager keptManager(WarmKey key) {
        AgentManager manager = null;
        try {
            manager = pool.peekAgentManager(key.tenantKey());
        } catch (IllegalStateException closedPool) {
            // The pool is closed, so it keeps no manager.
            manager = null;
        }
        return manager;
    }

    /**
     * Unpins the agents of the given slots.
     *
     * @param stale the slots whose agents are unpinned
     */
    private void unpin(List<Slot> stale) {
        for (Slot slot : stale) {
            unpin(slot.key(), slot.agent());
        }
    }

    /**
     * Unpins one agent of a key, when the tenant still has a manager.
     *
     * @param key the key whose agent is unpinned
     * @param agent the agent to unpin
     */
    private void unpin(WarmKey key, Object agent) {
        AgentManager manager = keptManager(key);
        if (manager != null) {
            manager.unpin(agent);
        }
    }

    /**
     * Creates the thread factory of the background preparation workers.
     *
     * @return the thread factory with named daemon threads and an uncaught exception handler
     */
    private static ThreadFactory prewarmThreads() {
        return new CustomizableThreadFactory("agent-prewarm-") {
            /**
             * Creates a daemon prewarm worker thread with an uncaught exception handler.
             *
             * @param task the task the thread runs
             * @return the configured worker thread
             */
            @Override
            public Thread newThread(Runnable task) {
                Thread thread = super.newThread(task);
                thread.setDaemon(true);
                thread.setUncaughtExceptionHandler((failed, error) ->
                        LOG.warn("[AgentWarmPool] background preparation thread died: {}",
                                error.toString()));
                return thread;
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static <T> AgentPool.Lease<T> cast(AgentPool.Lease<?> lease) {
        return (AgentPool.Lease<T>) lease;
    }
}
