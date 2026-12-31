/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The agent pool of the enterprise edition: one {@link AgentManager} per tenant, each keeping the agents of
 * its slots (design D5; port of the Python {@code TenantAgentPool} and of the per-tenant {@code AgentManager}
 * cache it owns).
 *
 * <p>Tenants are kept least recently used first. A tenant that was not served for longer than the idle time
 * is evicted, and so is the least recently used tenant when a new one arrives at capacity; an eviction calls
 * {@link AgentManager#cleanup()}, which releases every agent of the tenant. A tenant that is serving a
 * request is never evicted, and a pinned tenant never expires and takes no capacity. Both limits come from
 * the environment variables {@code AGENT_POOL_MAX_SIZE} and {@code AGENT_POOL_TTL} (seconds); an empty or
 * non-positive value removes the limit and an invalid one falls back to the default, as in Python.
 *
 * <p>Inside a manager one agent serves every request of its slot, concurrent requests included. The first
 * request of a slot creates the agent under a lock of the slot, and the manager cache is read again inside
 * it, so concurrent first requests create the agent once.
 *
 * @since 2026-12-23
 */
public final class TenantAgentPool implements AgentPool {
    /** Default number of tenants whose managers are kept. */
    public static final int DEFAULT_MAX_SIZE = 100;

    /** Default time a tenant goes unserved before its manager is released. */
    public static final Duration DEFAULT_TTL = Duration.ofSeconds(600);

    /** Environment variable that overrides the number of tenants. */
    public static final String MAX_SIZE_ENVIRONMENT = "AGENT_POOL_MAX_SIZE";

    /** Environment variable that overrides the idle time, in seconds. */
    public static final String TTL_ENVIRONMENT = "AGENT_POOL_TTL";

    private static final Logger LOG = LoggerFactory.getLogger(TenantAgentPool.class);

    private final Integer maxSize;
    private final Duration ttl;
    private final Set<String> pinnedTenantKeys;
    private final Clock clock;

    /** The kept tenants, least recently used first. Guarded by the monitor of this pool. */
    private final Map<String, Tenant> tenants = new LinkedHashMap<>(16, 0.75F, true);
    private boolean isClosed;

    /**
     * Creates a pool with explicit limits.
     *
     * @param maxSize tenants whose managers are kept, {@code null} for no limit
     * @param ttl time a tenant goes unserved before its manager is released, {@code null} for no limit
     * @param pinnedTenantKeys tenants that never expire and take no capacity
     * @param clock the time the idle check reads
     */
    public TenantAgentPool(Integer maxSize, Duration ttl, Set<String> pinnedTenantKeys, Clock clock) {
        this.maxSize = maxSize == null ? null : Math.max(1, maxSize);
        this.ttl = ttl == null || ttl.isNegative() ? null : ttl;
        this.pinnedTenantKeys = Set.copyOf(pinnedTenantKeys);
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    /**
     * Creates a pool whose limits come from the environment, with the Python defaults.
     *
     * @param environment the environment variables
     * @param pinnedTenantKeys tenants that never expire and take no capacity
     * @return the pool
     */
    public static TenantAgentPool fromEnvironment(Function<String, String> environment,
            Set<String> pinnedTenantKeys) {
        Integer ttlSeconds = limit(environment, TTL_ENVIRONMENT, (int) DEFAULT_TTL.toSeconds());
        return new TenantAgentPool(limit(environment, MAX_SIZE_ENVIRONMENT, DEFAULT_MAX_SIZE),
                ttlSeconds == null ? null : Duration.ofSeconds(ttlSeconds), pinnedTenantKeys,
                Clock.systemUTC());
    }

    /** The manager of one tenant and the time it was last served. */
    private static final class Tenant {
        private final AgentManager manager;
        private long lastAccessMillis;

        private Tenant(AgentManager manager, long lastAccessMillis) {
            this.manager = manager;
            this.lastAccessMillis = lastAccessMillis;
        }

        private boolean serving() {
            return manager.hasActive();
        }

        private void touch(long now) {
            lastAccessMillis = now;
        }
    }

    /**
     * Lends an agent of one tenant and slot, creating the manager and agent when needed.
     *
     * @param tenantKey the tenant of the request
     * @param slot the slot inside the tenant
     * @param variant what the agent is built for
     * @param factory builds an agent when none can be reused
     * @param disposer releases an agent the pool discards, and one that is not pooled
     * @param <T> the agent type
     * @return the lease of the agent
     * @throws IllegalStateException when the pool is closed
     */
    @Override
    public <T> Lease<T> acquire(String tenantKey, String slot, Object variant, Supplier<? extends T> factory,
            Disposer<T> disposer) {
        Objects.requireNonNull(tenantKey, "tenantKey is required");
        Objects.requireNonNull(slot, "slot is required");
        Objects.requireNonNull(variant, "variant is required");
        Objects.requireNonNull(factory, "factory is required");
        Objects.requireNonNull(disposer, "disposer is required");
        List<AgentManager> evicted = new ArrayList<>();
        evictIdle(evicted);
        AgentManager manager;
        synchronized (this) {
            ensureOpen();
            manager = ensureTenantLocked(tenantKey, evicted);
        }
        cleanup(evicted);
        if (manager == null) {
            // Every place is taken by a tenant that cannot go: the newcomer gets an agent of its own.
            T agent = factory.get();
            return new Lease<>(tenantKey, slot, agent, false);
        }
        Lease<T> lease = manager.acquire(slot, variant, factory, disposer);
        synchronized (this) {
            Tenant tenant = tenants.get(tenantKey);
            if (tenant != null && tenant.manager == manager) {
                tenant.touch(clock.millis());
            }
        }
        return lease;
    }

    /**
     * Takes a lent agent back, releasing it when the lease is not pooled.
     *
     * @param lease the lease returned by {@link #acquire}
     * @param disposer releases an agent that is not pooled
     * @param <T> the agent type
     */
    @Override
    public <T> void release(Lease<T> lease, Disposer<T> disposer) {
        if (!lease.isPooled()) {
            disposer.dispose(lease.agent());
            return;
        }
        Tenant tenant;
        synchronized (this) {
            tenant = tenants.get(lease.tenantKey());
            if (tenant == null) {
                // The manager was released with the whole pool; cleanup() already disposed its agents.
                return;
            }
            tenant.touch(clock.millis());
        }
        tenant.manager.release(lease, disposer);
    }

    /**
     * Returns the manager kept for a tenant without creating one.
     *
     * @param tenantKey the tenant key
     * @return the manager kept for the tenant, or {@code null} when none is kept
     * @throws IllegalStateException when the pool is closed
     */
    public synchronized AgentManager peekAgentManager(String tenantKey) {
        ensureOpen();
        Tenant tenant = tenants.get(tenantKey);
        AgentManager manager = null;
        if (tenant != null) {
            manager = tenant.manager;
        }
        return manager;
    }

    /**
     * Renews the idle time of a tenant, when the manager it was lent is still the one kept.
     *
     * @param tenantKey the tenant key
     * @param manager the manager that was lent
     * @return whether the tenant was renewed
     * @throws IllegalStateException when the pool is closed
     */
    public synchronized boolean touchManagerIfSame(String tenantKey, AgentManager manager) {
        ensureOpen();
        Tenant tenant = tenants.get(tenantKey);
        if (tenant == null || tenant.manager != manager) {
            return false;
        }
        tenant.touch(clock.millis());
        return true;
    }

    /**
     * Clears the runtime of a session in every kept manager: no request names the tenant of the session.
     *
     * @param sessionId the session
     * @return whether at least one agent handled the session
     * @throws IllegalStateException when a manager failed to clear the session; the other managers are still
     *         asked
     */
    @Override
    public boolean cleanupSessionRuntime(String sessionId) {
        IllegalStateException first = null;
        boolean isCleaned = false;
        for (AgentManager manager : managers()) {
            try {
                isCleaned |= manager.cleanupSessionRuntime(sessionId);
            } catch (IllegalStateException error) {
                if (first == null) {
                    first = error;
                }
            }
        }
        if (first != null) {
            throw new IllegalStateException("Session runtime cleanup failed for some tenants: session="
                    + sessionId, first);
        }
        return isCleaned;
    }

    /**
     * Returns a snapshot of the managers currently kept.
     *
     * @return the managers currently kept, in no particular order
     */
    public synchronized List<AgentManager> managers() {
        return tenants.values().stream().map(tenant -> tenant.manager).toList();
    }

    /**
     * Returns the number of tenants whose managers are kept.
     *
     * @return the number of kept tenants
     */
    public synchronized int tenants() {
        return tenants.size();
    }

    /**
     * Returns the number of agents kept for one tenant.
     *
     * @param tenantKey the tenant key
     * @return the number of agents kept for the tenant
     */
    public synchronized int agents(String tenantKey) {
        Tenant tenant = tenants.get(tenantKey);
        return tenant == null ? 0 : tenant.manager.agents();
    }

    /**
     * Closes the pool: releases every kept manager and refuses later requests.
     */
    @Override
    public void close() {
        List<AgentManager> kept = new ArrayList<>();
        synchronized (this) {
            if (isClosed) {
                return;
            }
            isClosed = true;
            tenants.values().forEach(tenant -> kept.add(tenant.manager));
            tenants.clear();
        }
        cleanup(kept);
    }

    /**
     * Returns the admitted manager of a tenant, creating it when absent.
     *
     * @param tenantKey the tenant key
     * @param evicted receives the managers evicted to make room
     * @return the manager, or {@code null} when every place is taken by a tenant that cannot go
     */
    private AgentManager ensureTenantLocked(String tenantKey, List<AgentManager> evicted) {
        AgentManager manager = null;
        Tenant existing = tenants.get(tenantKey);
        if (existing != null) {
            existing.touch(clock.millis());
            manager = existing.manager;
        }
        if (existing == null && admit(tenantKey, evicted)) {
            manager = new AgentManager(tenantKey);
            tenants.put(tenantKey, new Tenant(manager, clock.millis()));
            // The creation line is read by the swarm_ee test framework and by the log readers of both kernels,
            // so its wording is a contract: it is the line the Python TenantAgentPool writes for every tenant it
            // admits. This pool exists in the enterprise edition only (AgentPool.of hands the personal edition
            // PER_REQUEST), so the enterprise flag is always the literal True, capitalized the way Python prints
            // a bool because readers match the text.
            LOG.info("[TenantAgentPool] creating AgentManager tenant_key={} enterprise=True", tenantKey);
        }
        return manager;
    }

    /**
     * Makes room for a tenant that is not kept yet by evicting the least recently used tenants that may go.
     *
     * @param tenantKey the tenant to admit
     * @param evicted receives the managers of the evicted tenants
     * @return whether the tenant can be kept; false when every place is taken by tenants that cannot go
     */
    private boolean admit(String tenantKey, List<AgentManager> evicted) {
        if (maxSize == null || pinnedTenantKeys.contains(tenantKey)) {
            return true;
        }
        Map.Entry<String, Tenant> victim = leastRecentlyUsedEvictable();
        while (unpinnedTenants() >= maxSize && victim != null) {
            tenants.remove(victim.getKey());
            evicted.add(victim.getValue().manager);
            LOG.info("[TenantAgentPool] AgentManager evicted to make room: tenant_key={}", victim.getKey());
            victim = leastRecentlyUsedEvictable();
        }
        return unpinnedTenants() < maxSize;
    }

    /**
     * Removes the managers of the tenants that went unserved for longer than the idle time.
     *
     * @param evicted receives the managers of the evicted tenants
     */
    private void evictIdle(List<AgentManager> evicted) {
        if (ttl == null) {
            return;
        }
        synchronized (this) {
            if (isClosed) {
                return;
            }
            long idleSince = clock.millis() - ttl.toMillis();
            // A copy of the keys: tenants cannot be removed while the map is iterated.
            for (String tenantKey : new ArrayList<>(tenants.keySet())) {
                Tenant tenant = tenants.get(tenantKey);
                if (!pinnedTenantKeys.contains(tenantKey) && !tenant.serving()
                        && tenant.lastAccessMillis < idleSince) {
                    tenants.remove(tenantKey);
                    evicted.add(tenant.manager);
                    LOG.info("[TenantAgentPool] AgentManager evicted after {}s without a request: tenant_key={}",
                            ttl.toSeconds(), tenantKey);
                }
            }
        }
    }

    /**
     * Returns the least recently used tenant that may be evicted.
     *
     * @return the evictable tenant, or {@code null} when there is none
     */
    private Map.Entry<String, Tenant> leastRecentlyUsedEvictable() {
        Map.Entry<String, Tenant> victim = null;
        for (Map.Entry<String, Tenant> entry : tenants.entrySet()) {
            if (!pinnedTenantKeys.contains(entry.getKey()) && !entry.getValue().serving()) {
                victim = entry;
                break;
            }
        }
        return victim;
    }

    /**
     * Counts the kept tenants that are not pinned.
     *
     * @return the number of tenants that take capacity
     */
    private int unpinnedTenants() {
        return (int) tenants.keySet().stream().filter(key -> !pinnedTenantKeys.contains(key)).count();
    }

    /**
     * Refuses later requests once the pool is closed.
     *
     * @throws IllegalStateException when the pool is closed
     */
    private void ensureOpen() {
        if (isClosed) {
            throw new IllegalStateException("agent pool is closed");
        }
    }

    /**
     * Releases the given managers and logs any manager that fails to release.
     *
     * @param managers the managers to release
     */
    private static void cleanup(List<AgentManager> managers) {
        for (AgentManager manager : managers) {
            try {
                manager.cleanup();
            } catch (IllegalStateException error) {
                LOG.warn("[TenantAgentPool] releasing an evicted AgentManager failed: {}", error.getMessage());
            }
        }
    }

    /**
     * Reads a limit from the environment: absent is the default, empty or non-positive removes the limit, and
     * an invalid value is the default.
     *
     * @param environment the environment variables
     * @param name the name of the variable
     * @param fallback the value used when the variable is absent or invalid
     * @return the limit, or {@code null} when the limit is removed
     */
    private static Integer limit(Function<String, String> environment, String name, int fallback) {
        String raw = environment.apply(name);
        Integer resolved = fallback;
        if (raw == null) {
            return resolved;
        }
        String stripped = raw.strip();
        if (stripped.isEmpty()) {
            resolved = null;
        } else {
            try {
                int value = Integer.parseInt(stripped);
                if (value <= 0) {
                    resolved = null;
                } else {
                    resolved = value;
                }
            } catch (NumberFormatException error) {
                LOG.warn("[TenantAgentPool] invalid {}={}, fallback to {}", name, raw, fallback);
                resolved = fallback;
            }
        }
        return resolved;
    }
}
