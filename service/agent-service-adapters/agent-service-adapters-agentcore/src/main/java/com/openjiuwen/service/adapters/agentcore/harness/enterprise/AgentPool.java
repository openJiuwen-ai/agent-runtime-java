/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.enterprise;

import com.openjiuwen.service.adapters.agentcore.enterprise.tenant.TenantAgentPool;

import java.util.Set;
import java.util.function.Supplier;

/**
 * Lends agents to the requests of a tenant and takes them back afterwards (design D5).
 *
 * <p>The server assembles one agent for every request through this pool. A pool may hand back the agent it
 * lent an earlier request of the same tenant and slot, or a fresh one; the lease tells which it is. A pooled
 * agent must not be stopped by its borrower: returning the lease is what makes it available again, and the
 * pool releases it when the tenant is evicted or the process closes. An agent that is not pooled belongs to
 * its request and is released when the lease returns.
 *
 * <p>The interface carries no agent-core or server type: the agent is an opaque value to the pool.
 *
 * @since 2026-12-23
 */
public interface AgentPool extends AutoCloseable {
    /**
     * What one request holds.
     *
     * @param tenantKey the tenant the agent belongs to
     * @param slot the slot inside the tenant, for instance the session mode and project directory
     * @param agent the agent
     * @param isPooled whether the pool keeps the agent for later requests
     * @param <T> the agent type
     */
    record Lease<T>(String tenantKey, String slot, T agent, boolean isPooled) {
    }

    /** The pool of the personal edition: every request gets a fresh agent, released when the request ends. */
    AgentPool PER_REQUEST = new AgentPool() {
        @Override
        public <T> Lease<T> acquire(String tenantKey, String slot, Object variant, Supplier<? extends T> factory,
                Disposer<T> disposer) {
            return new Lease<>(tenantKey, slot, factory.get(), false);
        }

        @Override
        public <T> void release(Lease<T> lease, Disposer<T> disposer) {
            disposer.dispose(lease.agent());
        }

        @Override
        public void close() {
            // Nothing is kept.
        }
    };

    /** Releases an agent the pool no longer serves. */
    @FunctionalInterface
    interface Disposer<T extends Object> {
        /**
         * Releases the resources of the agent.
         *
         * @param agent the agent to release
         */
        void dispose(T agent);
    }

    /**
     * Creates the pool of an edition.
     *
     * @param edition the edition the process runs
     * @param pinnedTenantKeys tenants the pool never evicts; they take no capacity and never expire
     * @return the pool: {@link #PER_REQUEST} for the personal edition, a bounded pool for the enterprise
     *         edition
     */
    static AgentPool of(EnterpriseEdition edition, Set<String> pinnedTenantKeys) {
        return edition.isEnterprise() ? TenantAgentPool.fromEnvironment(System::getenv, pinnedTenantKeys)
                : PER_REQUEST;
    }

    /**
     * Lends an agent to one request.
     *
     * <p>The agent of a tenant and slot is reused when it is idle and was built for the same variant, for
     * instance the same model and permission profile. An idle agent of another variant is replaced. While
     * the agent of the slot is serving a request, the caller gets a fresh agent that is not pooled.
     *
     * @param tenantKey the tenant of the request
     * @param slot the slot inside the tenant
     * @param variant what the agent was built for; compared with {@code equals} to decide whether a cached
     *                agent can be reused
     * @param factory builds an agent when none can be reused
     * @param disposer releases an agent the pool discards, and one that is not pooled
     * @param <T> the agent type
     * @return the lease of the agent
     */
    <T> Lease<T> acquire(String tenantKey, String slot, Object variant, Supplier<? extends T> factory,
            Disposer<T> disposer);

    /**
     * Takes a lent agent back.
     *
     * @param lease the lease returned by {@link #acquire}
     * @param disposer releases an agent that is not pooled
     * @param <T> the agent type
     */
    <T> void release(Lease<T> lease, Disposer<T> disposer);

    /**
     * Releases every agent the pool keeps.
     */
    @Override
    void close();
}
