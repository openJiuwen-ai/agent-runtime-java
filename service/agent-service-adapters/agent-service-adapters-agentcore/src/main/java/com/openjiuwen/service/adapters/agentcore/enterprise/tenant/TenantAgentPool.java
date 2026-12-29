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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The agent pool of the enterprise edition: one agent per slot for each tenant (design D5; port of the Python
 * {@code TenantAgentPool}).
 *
 * <p>Tenants are kept least recently used first. A tenant that was not served for longer than the idle time
 * is evicted, and so is the least recently used tenant when a new one arrives at capacity; an eviction
 * releases every agent of the tenant. A tenant that is serving a request is never evicted, and a pinned
 * tenant never expires and takes no capacity. Both limits come from the environment variables
 * {@code AGENT_POOL_MAX_SIZE} and {@code AGENT_POOL_TTL} (seconds); an empty or non-positive value removes
 * the limit and an invalid one falls back to the default, as in Python.
 *
 * <p>An agent serves one request at a time. Concurrent first requests of one tenant create the agent once:
 * the creation runs under a lock of the tenant, and the cache is read again inside it. Every creation writes
 * a creation line with the tenant key, as the Python {@code TenantAgentPool} does, so that both kernels are
 * read the same way; the wording differs because this pool has no per-tenant manager.
 *
 * @since 2026-12-23
 */
public final class TenantAgentPool implements AgentPool {
    /** Default number of tenants whose agents are kept. */
    public static final int DEFAULT_MAX_SIZE = 100;

    /** Default time a tenant goes unserved before its agents are released. */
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
    private final ConcurrentMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private boolean isClosed;

    /**
     * Creates a pool with explicit limits.
     *
     * @param maxSize tenants whose agents are kept, {@code null} for no limit
     * @param ttl time a tenant goes unserved before its agents are released, {@code null} for no limit
     * @param pinnedTenantKeys tenants that never expire and take no capacity
     * @param clock the time the idle check reads
     */
    public TenantAgentPool(Integer maxSize, Duration ttl, Set<String> pinnedTenantKeys, Clock clock) {
        this.maxSize = maxSize == null ? null : Math.max(1, maxSize);
        this.ttl = ttl == null || ttl.isNegative() ? null : ttl;
        this.pinnedTenantKeys = Set.copyOf(pinnedTenantKeys);
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    /** One agent of a tenant slot, with what it was built for. */
    private static final class Instance {
        private final Object agent;
        private final Object variant;
        private final Disposer<Object> disposer;
        private boolean isBusy;

        private Instance(Object agent, Object variant, Disposer<Object> disposer) {
            this.agent = agent;
            this.variant = variant;
            this.disposer = disposer;
        }
    }

    /** The agents of one tenant. */
    private static final class Tenant {
        private final Map<String, Instance> slots = new HashMap<>();
        private long lastAccessMillis;

        private boolean serving() {
            return slots.values().stream().anyMatch(instance -> instance.isBusy);
        }

        private void touch(long now) {
            lastAccessMillis = now;
        }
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

    @Override
    public <T> Lease<T> acquire(String tenantKey, String slot, Object variant, Supplier<? extends T> factory,
            Disposer<T> disposer) {
        Objects.requireNonNull(tenantKey, "tenantKey is required");
        Objects.requireNonNull(slot, "slot is required");
        Objects.requireNonNull(variant, "variant is required");
        Objects.requireNonNull(factory, "factory is required");
        Objects.requireNonNull(disposer, "disposer is required");
        evictIdle();
        // Fast path: an idle agent of the same variant is lent without taking the creation lock, so a
        // cache hit never waits for another request of the tenant that is building an agent.
        synchronized (this) {
            ensureOpen();
            Instance idle = idleInstance(tenants.get(tenantKey), slot);
            if (idle != null && idle.variant.equals(variant)) {
                idle.isBusy = true;
                return new Lease<>(tenantKey, slot, cast(idle.agent), true);
            }
        }
        // The creation runs under a per-slot lock: concurrent first requests of one slot create once.
        String lockKey = tenantKey + "\n" + slot;
        ReentrantLock lock = locks.computeIfAbsent(lockKey, ignored -> new ReentrantLock());
        lock.lock();
        try {
            synchronized (this) {
                ensureOpen();
                Instance idle = idleInstance(tenants.get(tenantKey), slot);
                if (idle != null && idle.variant.equals(variant)) {
                    idle.isBusy = true;
                    return new Lease<>(tenantKey, slot, cast(idle.agent), true);
                }
            }
            // The agent is built outside the monitor: building takes time and must not block other tenants.
            // The creation line is read by the swarm_ee test framework and by the log readers of both kernels.
            // The layering differs: the Python TenantAgentPool creates one AgentManager per tenant and logs
            // "creating AgentManager"; this pool keeps agents per tenant slot and builds them through the
            // factory, so it names what it creates. The framework accepts both wordings for the same fact.
            // Python prints its is_enterprise() here; this pool exists in the enterprise edition only
            // (AgentPool.of hands the personal edition PER_REQUEST), so the value is always the literal True,
            // capitalized the way Python prints a bool because readers match the text.
            LOG.info("[TenantAgentPool] creating tenant agent tenant_key={} enterprise=True", tenantKey);
            T agent = factory.get();
            List<Instance> discarded = new ArrayList<>();
            boolean isPooled;
            synchronized (this) {
                ensureOpen();
                Tenant tenant = tenants.get(tenantKey);
                if (tenant == null) {
                    if (!admit(tenantKey, discarded)) {
                        return new Lease<>(tenantKey, slot, agent, false);
                    }
                    tenant = new Tenant();
                    tenants.put(tenantKey, tenant);
                }
                tenant.touch(clock.millis());
                Instance previous = tenant.slots.get(slot);
                // The agent of the slot that serves another request stays; this request runs on its own.
                isPooled = previous == null || !previous.isBusy;
                if (isPooled) {
                    if (previous != null) {
                        discarded.add(previous);
                    }
                    Instance instance = new Instance(agent, variant, cast(disposer));
                    instance.isBusy = true;
                    tenant.slots.put(slot, instance);
                }
            }
            release(discarded);
            return new Lease<>(tenantKey, slot, agent, isPooled);
        } finally {
            lock.unlock();
            dropStaleLock(lockKey, tenantKey);
        }
    }

    @Override
    public <T> void release(Lease<T> lease, Disposer<T> disposer) {
        if (!lease.isPooled()) {
            disposer.dispose(lease.agent());
            return;
        }
        synchronized (this) {
            Tenant tenant = tenants.get(lease.tenantKey());
            Instance instance = tenant == null ? null : tenant.slots.get(lease.slot());
            if (instance != null && instance.agent == lease.agent()) {
                instance.isBusy = false;
                tenant.touch(clock.millis());
            }
            // An instance that is gone was released by close(), together with the whole pool.
        }
    }

    /**
     * Returns the number of tenants whose agents are kept.
     *
     * @return the number of tenants whose agents are kept
     */
    public synchronized int tenants() {
        return tenants.size();
    }

    /**
     * Returns the number of agents kept for the tenant.
     *
     * @param tenantKey the tenant key
     * @return the number of agents kept for the tenant
     */
    public synchronized int agents(String tenantKey) {
        Tenant tenant = tenants.get(tenantKey);
        return tenant == null ? 0 : tenant.slots.size();
    }

    @Override
    public void close() {
        List<Instance> kept = new ArrayList<>();
        synchronized (this) {
            if (isClosed) {
                return;
            }
            isClosed = true;
            tenants.values().forEach(tenant -> kept.addAll(tenant.slots.values()));
            tenants.clear();
            locks.clear();
        }
        release(kept);
    }

    /**
     * The agent of a tenant slot that was returned, when there is one.
     *
     * @param tenant the tenant of the slot
     * @param slot the slot name
     * @return the agent of the slot that was returned, {@code null} when there is none
     */
    private static Instance idleInstance(Tenant tenant, String slot) {
        if (tenant == null) {
            return null;
        }
        Instance instance = tenant.slots.get(slot);
        return instance != null && !instance.isBusy ? instance : null;
    }

    /**
     * Makes room for a tenant that is not kept yet by evicting the least recently used tenants that may go.
     *
     * @param tenantKey the key of the tenant that is to be kept
     * @param discarded receives the agents of the evicted tenants
     * @return whether the tenant can be kept; {@code false} when every place is taken by tenants that cannot go
     */
    private boolean admit(String tenantKey, List<Instance> discarded) {
        if (maxSize == null || pinnedTenantKeys.contains(tenantKey)) {
            return true;
        }
        Map.Entry<String, Tenant> victim = leastRecentlyUsedEvictable();
        while (unpinnedTenants() >= maxSize && victim != null) {
            tenants.remove(victim.getKey());
            discarded.addAll(victim.getValue().slots.values());
            LOG.info("[TenantAgentPool] tenant evicted to make room: tenant_key={}", victim.getKey());
            victim = leastRecentlyUsedEvictable();
        }
        return unpinnedTenants() < maxSize;
    }

    /**
     * Releases the agents of the tenants that went unserved for longer than the idle time.
     */
    private void evictIdle() {
        if (ttl == null) {
            return;
        }
        List<Instance> discarded = new ArrayList<>();
        synchronized (this) {
            long idleSince = clock.millis() - ttl.toMillis();
            // A copy of the keys: tenants cannot be removed while the map is iterated.
            for (String tenantKey : new ArrayList<>(tenants.keySet())) {
                Tenant tenant = tenants.get(tenantKey);
                if (!pinnedTenantKeys.contains(tenantKey) && !tenant.serving()
                        && tenant.lastAccessMillis < idleSince) {
                    tenants.remove(tenantKey);
                    discarded.addAll(tenant.slots.values());
                    LOG.info("[TenantAgentPool] tenant evicted after {}s without a request: tenant_key={}",
                            ttl.toSeconds(), tenantKey);
                }
            }
        }
        release(discarded);
    }

    /**
     * Returns the least recently used tenant that may be evicted, or {@code null} when there is none.
     *
     * @return the least recently used tenant that may be evicted, or {@code null} when there is none
     */
    private Map.Entry<String, Tenant> leastRecentlyUsedEvictable() {
        for (Map.Entry<String, Tenant> entry : tenants.entrySet()) {
            if (!pinnedTenantKeys.contains(entry.getKey()) && !entry.getValue().serving()) {
                return entry;
            }
        }
        return null;
    }

    private int unpinnedTenants() {
        return (int) tenants.keySet().stream().filter(key -> !pinnedTenantKeys.contains(key)).count();
    }

    /**
     * Forgets the lock of a tenant that is not kept, when no request holds or waits for it.
     *
     * @param lockKey the key of the lock that may be forgotten
     * @param tenantKey the key of the tenant that is no longer kept
     */
    private void dropStaleLock(String lockKey, String tenantKey) {
        synchronized (this) {
            if (!tenants.containsKey(tenantKey)) {
                locks.computeIfPresent(lockKey,
                        (key, lock) -> lock.isLocked() || lock.hasQueuedThreads() ? lock : null);
            }
        }
    }

    private void ensureOpen() {
        if (isClosed) {
            throw new IllegalStateException("agent pool is closed");
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object value) {
        return (T) value;
    }

    private static void release(List<Instance> instances) {
        for (Instance instance : instances) {
            try {
                instance.disposer.dispose(instance.agent);
            } catch (RuntimeException error) {
                LOG.warn("[TenantAgentPool] releasing an evicted agent failed: {}", error.getMessage());
            }
        }
    }

    /**
     * Reads a limit from the environment: absent is the default, empty or non-positive removes the limit, and
     * an invalid value is the default.
     *
     * @param environment the environment the limit is read from
     * @param name the name of the limit
     * @param fallback the value used when the limit is unset or invalid
     * @return the limit, {@code null} when the limit is removed
     */
    private static Integer limit(Function<String, String> environment, String name, int fallback) {
        String raw = environment.apply(name);
        if (raw == null) {
            return fallback;
        }
        if (raw.strip().isEmpty()) {
            return null;
        }
        try {
            int value = Integer.parseInt(raw.strip());
            return value <= 0 ? null : value;
        } catch (NumberFormatException error) {
            LOG.warn("[TenantAgentPool] invalid {}={}, fallback to {}", name, raw, fallback);
            return fallback;
        }
    }
}
