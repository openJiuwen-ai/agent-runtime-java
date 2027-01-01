/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.memory;

import java.util.List;
import java.util.Map;

/**
 * Binds one request's checked scope to the generic memory tool surface.
 *
 * <p>The scope is captured when the request agent is built and is never read
 * from model tool arguments. Lifecycle calls delegate unchanged to the
 * process-level port.</p>
 *
 * @since 0.1.0
 */
public final class ScopedMemoryLifecyclePort implements MemoryLifecyclePort {
    private final MemoryLifecyclePort delegate;
    private final Map<String, Object> scope;

    public ScopedMemoryLifecyclePort(MemoryLifecyclePort delegate, Map<String, Object> scope) {
        this.delegate = delegate;
        this.scope = scope == null ? Map.of() : Map.copyOf(scope);
    }

    /**
     * Binds a checked tenant scope to a lifecycle port.
     *
     * @param delegate process-wide lifecycle port
     * @param tenant checked tenant scope
     * @return scoped lifecycle port
     */
    public static ScopedMemoryLifecyclePort forTenant(MemoryLifecyclePort delegate, TenantMemoryOptions tenant) {
        return new ScopedMemoryLifecyclePort(delegate, MemoryRequestContext.carrier(tenant));
    }

    /**
     * Personal installation scope keeps the marker needed to round-trip its {@code default} project.
     *
     * @param delegate process-wide lifecycle port
     * @param personal checked personal scope
     * @return scoped lifecycle port
     */
    public static ScopedMemoryLifecyclePort forPersonal(MemoryLifecyclePort delegate, TenantMemoryOptions personal) {
        return new ScopedMemoryLifecyclePort(delegate, MemoryRequestContext.personalCarrier(personal));
    }

    @Override
    public boolean isAvailable() {
        return delegate != null && delegate.isAvailable();
    }

    @Override
    public String prefetch(String query, Map<String, Object> ignored) {
        return delegate.prefetch(query, scope);
    }

    @Override
    public void syncTurn(String user, String assistant, Map<String, Object> ignored) {
        delegate.syncTurn(user, assistant, scope);
    }

    @Override
    public Map<String, Object> executeTool(String toolName, Map<String, Object> args,
                                           Map<String, Object> ignored) {
        return delegate.executeTool(toolName, args, scope);
    }

    @Override
    public List<Map<String, Object>> toolSchemas() {
        return delegate.toolSchemas();
    }
}
