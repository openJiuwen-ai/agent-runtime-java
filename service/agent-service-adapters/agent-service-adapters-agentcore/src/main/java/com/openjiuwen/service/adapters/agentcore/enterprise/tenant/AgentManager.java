/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The agent manager of one tenant: keeps one agent per slot and lends it to every request of the slot
 * (port of the per-tenant role of the Python {@code AgentManager}, as used by {@code TenantAgentPool}).
 *
 * <p>The Python runtime has one {@code AgentManager} for each tenant and caches it in
 * {@code TenantAgentPool}; each manager in turn caches several agents keyed by channel, mode, work mode and
 * project directory. In the Java port the manager keeps that slot cache: a slot holds one agent, built
 * for what the request bound it to (the variant). The same agent serves concurrent requests of its slot, as
 * in Python; each request is a borrower of the agent, and a background owner may pin it. An agent whose
 * variant is outdated gives way to a new one at once when nobody holds it, and otherwise when its last
 * borrower and last pin are gone.</p>
 *
 * <p>Beyond lending agents, the manager carries the session operation Python asks of every cached agent:
 * clearing the runtime of a session. Cancelling in-flight work stays with the routing handler, which owns
 * the threads the agents run on.</p>
 *
 * @since 2026-12-25
 */
public final class AgentManager {
    private static final Logger LOG = LoggerFactory.getLogger(AgentManager.class);

    private final String tenantKey;
    private final Map<String, Instance> slots = new HashMap<>();

    /** Agents that gave way to a newer one while a request or a pin still held them. */
    private final List<Instance> retired = new ArrayList<>();

    /** Agents whose release failed when the manager closed; a later close reaches them again. */
    private final List<Instance> unreleased = new ArrayList<>();

    private final ConcurrentMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private int creating;
    private boolean isClosed;

    /**
     * Creates the manager of one tenant.
     *
     * @param tenantKey the tenant key
     */
    public AgentManager(String tenantKey) {
        this.tenantKey = Objects.requireNonNull(tenantKey, "tenantKey is required");
    }

    /** One agent of a slot, with what it was built for and who holds it. */
    private static final class Instance {
        private final Object agent;
        private final Object variant;
        private final AgentPool.Disposer<Object> disposer;
        private final Set<AgentPool.Lease<?>> borrowers = Collections.newSetFromMap(new IdentityHashMap<>());
        private int pins;
        private boolean isRetired;

        private Instance(Object agent, Object variant, AgentPool.Disposer<Object> disposer) {
            this.agent = agent;
            this.variant = variant;
            this.disposer = disposer;
        }

        private boolean held() {
            return !borrowers.isEmpty() || pins > 0;
        }
    }

    /**
     * Returns the tenant key of this manager.
     *
     * @return the tenant key
     */
    public String tenantKey() {
        return tenantKey;
    }

    /**
     * Lends the agent of one slot. A request that finds the agent built for the same variant borrows it,
     * whatever other requests hold it; otherwise the agent is built, outside the manager monitor, under a
     * lock of the slot.
     *
     * @param slot the slot inside the tenant
     * @param variant what the agent is built for
     * @param factory builds the agent
     * @param disposer releases an agent the manager discards
     * @param <T> the agent type
     * @return the lease; pooled when the manager keeps the agent
     * @throws IllegalStateException when the manager is closed
     */
    public <T> AgentPool.Lease<T> acquire(String slot, Object variant, Supplier<? extends T> factory,
            AgentPool.Disposer<T> disposer) {
        Objects.requireNonNull(slot, "slot is required");
        Objects.requireNonNull(variant, "variant is required");
        Objects.requireNonNull(factory, "factory is required");
        Objects.requireNonNull(disposer, "disposer is required");
        AgentPool.Lease<T> lent = lend(slot, variant);
        if (lent != null) {
            return lent;
        }
        ReentrantLock lock = locks.computeIfAbsent(slot, ignored -> new ReentrantLock());
        lock.lock();
        try {
            lent = lend(slot, variant);
            if (lent != null) {
                return lent;
            }
            synchronized (this) {
                ensureOpen();
                creating++;
            }
            T agent;
            try {
                // The agent is built outside the monitor: building takes time and must not block other slots.
                agent = factory.get();
            } finally {
                synchronized (this) {
                    creating--;
                }
            }
            Instance instance;
            AgentPool.Lease<T> lease = new AgentPool.Lease<>(tenantKey, slot, agent, true);
            Instance previous;
            synchronized (this) {
                try {
                    ensureOpen();
                } catch (IllegalStateException error) {
                    disposeSafely(disposer, agent);
                    throw error;
                }
                instance = new Instance(agent, variant, widened(disposer));
                instance.borrowers.add(lease);
                previous = slots.put(slot, instance);
            }
            retire(previous);
            return lease;
        } finally {
            lock.unlock();
            dropStaleLock(slot);
        }
    }

    /**
     * Takes a lent agent back. An agent that gave way to a newer one is released when its last borrower and
     * last pin are gone.
     *
     * @param lease the lease returned by {@link #acquire}
     * @param disposer releases an agent that is not pooled
     * @param <T> the agent type
     */
    public <T> void release(AgentPool.Lease<T> lease, AgentPool.Disposer<T> disposer) {
        if (!lease.isPooled()) {
            disposer.dispose(lease.agent());
            return;
        }
        Instance release = null;
        synchronized (this) {
            Instance instance = instanceOf(lease.agent());
            if (instance != null) {
                instance.borrowers.remove(lease);
                if (instance.isRetired && !instance.held()) {
                    retired.remove(instance);
                    release = instance;
                }
            }
            // An instance that is gone was released by cleanup(), together with the whole manager.
        }
        if (release != null) {
            disposeSafely(release.disposer, release.agent);
        }
    }

    /**
     * Registers a persistent background owner of an agent. A pinned agent is not released when it is
     * replaced or invalidated, until the last pin is removed.
     *
     * @param agent an agent the manager lent
     */
    public void pin(Object agent) {
        synchronized (this) {
            Instance instance = instanceOf(agent);
            if (instance != null) {
                instance.pins++;
            }
        }
    }

    /**
     * Removes one pin; an agent that gave way earlier is released when nothing holds it anymore.
     *
     * @param agent an agent the manager lent
     */
    public void unpin(Object agent) {
        Instance release = null;
        synchronized (this) {
            Instance instance = instanceOf(agent);
            if (instance != null) {
                instance.pins = Math.max(0, instance.pins - 1);
                if (instance.isRetired && !instance.held()) {
                    retired.remove(instance);
                    release = instance;
                }
            }
        }
        if (release != null) {
            disposeSafely(release.disposer, release.agent);
        }
    }

    /**
     * Returns the agent of a slot while it is still kept for the variant, without building one.
     *
     * @param slot the slot inside the tenant
     * @param variant what the agent must be built for
     * @return the agent, or {@code null} when the slot holds no such agent
     */
    public synchronized Object getAgentNowait(String slot, Object variant) {
        Instance instance = slots.get(slot);
        Object agent = null;
        if (instance != null && instance.variant.equals(variant)) {
            agent = instance.agent;
        }
        return agent;
    }

    /**
     * Returns the number of agents kept for their slots.
     *
     * @return the number of kept agents
     */
    public synchronized int agents() {
        return slots.size();
    }

    /**
     * Returns whether a request borrows an agent or builds one right now.
     *
     * @return whether the manager has active work
     */
    public synchronized boolean hasActive() {
        if (creating > 0) {
            return true;
        }
        return slots.values().stream().anyMatch(instance -> !instance.borrowers.isEmpty());
    }

    /**
     * Clears the runtime a session left in the agents of the tenant.
     *
     * @param sessionId the session
     * @return whether at least one agent handled the session
     * @throws IllegalStateException when an agent failed to clear the session; the other agents are still
     *         asked
     */
    public boolean cleanupSessionRuntime(String sessionId) {
        String sid = sessionId == null ? "" : sessionId.strip();
        if (sid.isEmpty()) {
            return false;
        }
        List<RuntimeException> failures = new ArrayList<>();
        boolean isCleaned = false;
        for (Object agent : keptAgents()) {
            if (agent instanceof AgentHandler handler && handler.supportsSessionOperations()) {
                Throwable failure = failureOf(() -> handler.clearSession(sid));
                if (failure == null) {
                    isCleaned = true;
                } else {
                    LOG.warn("[AgentManager] cleanup_session_runtime failed session={} error={}", sid,
                            failure.toString());
                    failures.add(asRuntimeFailure(failure, "Session runtime cleanup failed: session=" + sid));
                }
            }
        }
        if (!failures.isEmpty()) {
            throw new IllegalStateException("Session runtime cleanup failed for " + failures.size()
                    + " agent(s): session=" + sid, failures.get(0));
        }
        return isCleaned;
    }

    /**
     * Releases every agent of the manager; later acquisitions are refused. An agent that fails to release
     * stays with the manager, so that a later close reaches it again; the first failure is reported after
     * every agent was asked.
     *
     * @throws IllegalStateException when at least one agent failed to release
     */
    public void cleanup() {
        List<Instance> kept = new ArrayList<>();
        synchronized (this) {
            isClosed = true;
            kept.addAll(slots.values());
            kept.addAll(retired);
            kept.addAll(unreleased);
            slots.clear();
            retired.clear();
            unreleased.clear();
            locks.clear();
        }
        RuntimeException first = null;
        for (Instance instance : kept) {
            Throwable failure = failureOf(() -> instance.disposer.dispose(instance.agent));
            if (failure != null) {
                // The agent still owns its resources: keep it reachable for the next close.
                unreleased.add(instance);
                LOG.warn("[AgentManager] agent release failed tenant_key={} error={}", tenantKey,
                        failure.toString());
                if (first == null) {
                    first = asRuntimeFailure(failure, "Agent release failed tenant_key=" + tenantKey);
                }
            }
        }
        if (first != null) {
            throw new IllegalStateException("Agent manager cleanup failed for " + unreleased.size()
                    + " agent(s): tenant_key=" + tenantKey, first);
        }
    }

    /**
     * Lends the agent of the slot when it is built for the variant, and registers the lease as a borrower.
     *
     * @param slot the slot inside the tenant
     * @param variant what the agent must be built for
     * @param <T> the agent type
     * @return the lease, or {@code null} when the slot holds no such agent
     * @throws IllegalStateException when the manager is closed
     */
    private synchronized <T> AgentPool.Lease<T> lend(String slot, Object variant) {
        ensureOpen();
        Instance instance = slots.get(slot);
        AgentPool.Lease<T> lease = null;
        if (instance != null && instance.variant.equals(variant)) {
            lease = new AgentPool.Lease<>(tenantKey, slot, cast(instance.agent), true);
            instance.borrowers.add(lease);
        }
        return lease;
    }

    /**
     * Retires an agent that gave way: released now when nobody holds it, otherwise when its holders are gone.
     *
     * @param instance the agent instance to retire
     */
    private void retire(Instance instance) {
        if (instance == null) {
            return;
        }
        Instance release = null;
        synchronized (this) {
            instance.isRetired = true;
            if (instance.held()) {
                retired.add(instance);
            } else {
                release = instance;
            }
        }
        if (release != null) {
            disposeSafely(release.disposer, release.agent);
        }
    }

    /**
     * Returns the instance of an agent, whether it holds its slot or gave way already.
     *
     * @param agent the agent to look up
     * @return the instance of the agent, or {@code null} when the manager does not keep it
     */
    private synchronized Instance instanceOf(Object agent) {
        Instance found = null;
        for (Instance instance : slots.values()) {
            if (instance.agent == agent) {
                found = instance;
                break;
            }
        }
        if (found == null) {
            for (Instance instance : retired) {
                if (instance.agent == agent) {
                    found = instance;
                    break;
                }
            }
        }
        return found;
    }

    /**
     * Returns a copy of every agent the manager keeps.
     *
     * @return every kept agent, the retired ones included
     */
    private synchronized List<Object> keptAgents() {
        List<Object> agents = new ArrayList<>();
        slots.values().forEach(instance -> agents.add(instance.agent));
        retired.forEach(instance -> agents.add(instance.agent));
        return agents;
    }

    /**
     * Forgets a slot lock that is no longer held or waited for.
     *
     * @param slot the slot whose lock is checked
     */
    private void dropStaleLock(String slot) {
        locks.computeIfPresent(slot, (key, lock) -> {
            ReentrantLock kept = null;
            if (lock.isLocked() || lock.hasQueuedThreads()) {
                kept = lock;
            }
            return kept;
        });
    }

    /**
     * Refuses later acquisitions once the manager is closed.
     *
     * @throws IllegalStateException when the manager is closed
     */
    private void ensureOpen() {
        if (isClosed) {
            throw new IllegalStateException("agent manager is closed");
        }
    }

    /**
     * Releases an agent and logs a failure instead of letting it escape the caller.
     *
     * @param disposer releases the agent
     * @param agent the agent to release
     */
    private static void disposeSafely(AgentPool.Disposer<?> disposer, Object agent) {
        Throwable failure = failureOf(() -> widened(disposer).dispose(agent));
        if (failure != null) {
            LOG.warn("[AgentManager] agent release failed: {}", failure.toString());
        }
    }

    /**
     * Runs a callback and returns the failure it threw, rethrowing fatal errors.
     *
     * @param action the callback to run
     * @return the failure thrown by the callback, or {@code null} when it succeeded
     */
    private static Throwable failureOf(Runnable action) {
        FutureTask<Boolean> task = new FutureTask<>(() -> {
            action.run();
            return Boolean.TRUE;
        });
        task.run();
        Throwable failure = null;
        try {
            task.get();
        } catch (InterruptedException interrupted) {
            failure = interrupted;
        } catch (ExecutionException thrown) {
            Throwable cause = thrown.getCause();
            if (cause == null) {
                cause = thrown;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            failure = cause;
        }
        return failure;
    }

    /**
     * Returns a failure as a runtime exception, wrapping a non-runtime failure in an
     * {@link IllegalStateException}.
     *
     * @param failure the failure to convert
     * @param message the message for the wrapper
     * @return the runtime exception carrying the failure
     */
    private static RuntimeException asRuntimeFailure(Throwable failure, String message) {
        if (failure instanceof RuntimeException runtime) {
            return runtime;
        }
        return new IllegalStateException(message, failure);
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object value) {
        return (T) value;
    }

    /**
     * Widens a disposer so it answers for an agent whatever the agent type of the caller was.
     *
     * @param disposer the disposer to widen
     * @return the disposer accepting any agent
     */
    @SuppressWarnings("unchecked")
    private static AgentPool.Disposer<Object> widened(AgentPool.Disposer<?> disposer) {
        return (AgentPool.Disposer<Object>) disposer;
    }
}
