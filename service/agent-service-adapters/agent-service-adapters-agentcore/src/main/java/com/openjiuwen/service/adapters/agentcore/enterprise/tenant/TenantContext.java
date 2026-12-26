/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.tenant;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The tenant context of the current request thread (port of the Python {@code tenant_context}).
 *
 * <p>The context is bound when a request enters its tenant scope and restored when it leaves; the quota
 * gate and other capability code read the identity of the tenant being served from it.
 *
 * @since 2026-12-23
 */
public final class TenantContext {

    private static final ThreadLocal<Bound> CURRENT = new ThreadLocal<>();

    /** The bound tenant of one thread. */
    public record Bound(String tenantKey, TenantIdentity identity, Path tenantWorkspaceRoot) {
    }

    private TenantContext() {
    }

    /**
     * Binds a tenant on the calling thread.
     *
     * @param binding the tenant to bind
     * @return a scope that restores the previous binding when closed
     */
    public static Scope bind(Bound binding) {
        Bound previous = CURRENT.get();
        CURRENT.set(binding);
        return new Scope(previous);
    }

    /**
     * Returns the bound tenant of the calling thread, {@code null} when none is bound.
     *
     * @return the bound tenant of the calling thread, {@code null} when none is bound
     */
    public static Bound current() {
        return CURRENT.get();
    }

    /**
     * Returns the Agent id of the bound tenant, empty when none is bound.
     *
     * @return the Agent id of the bound tenant, empty when none is bound
     */
    public static String currentAgentId() {
        Bound bound = CURRENT.get();
        return bound == null ? "" : bound.identity().agentId();
    }

    /** Restores the binding the thread carried before; closing twice keeps the first restore. */
    public static final class Scope implements AutoCloseable {
        private final Bound previous;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Scope(Bound previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
