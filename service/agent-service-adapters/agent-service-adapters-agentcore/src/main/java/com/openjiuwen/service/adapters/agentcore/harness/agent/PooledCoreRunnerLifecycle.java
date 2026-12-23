/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.service.adapters.agentcore.harness.agent;

import com.openjiuwen.service.adapters.agentcore.agentfw.CoreRunnerLifecycleCoordinator;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;

/**
 * Owns the process Runner across lazily created pool entries and pool generations.
 *
 * @since 0.1.0
 */
public final class PooledCoreRunnerLifecycle implements AutoCloseable {
    private final ExternalSvcAdapterRegistrar registrar;
    private CoreRunnerLifecycleCoordinator owner;
    private boolean closed;

    /**
     * Creates the application-scoped owner; no model or Runner is started yet.
     *
     * @param registrar process external-service registration
     */
    public PooledCoreRunnerLifecycle(ExternalSvcAdapterRegistrar registrar) {
        this.registrar = java.util.Objects.requireNonNull(registrar, "registrar");
    }

    /**
     * Installs the runtime's MCP client providers, which add the call policy and the audit log, without starting the
     * Runner or connecting anything. An MCP server can be connected before the first turn attaches a handler; without
     * this call such a connection would use agent-core's plain clients until it is opened again.
     */
    public void installMcpClientProviders() {
        registrar.registerTo(null);
    }

    /**
     * Binds a new, unstarted pool handler to Runtime's hosted lifecycle.
     *
     * @param handler new pool entry, never a previously started handler
     */
    public synchronized void attach(JiuwenCoreAgentHandler handler) {
        if (closed) {
            throw new IllegalStateException("Core pool lifecycle is closed");
        }
        // Runtime's declarations are immutable. Prepare each lazy entry independently,
        // but only the first coordinator owns start/stop for the process Runner.
        CoreRunnerLifecycleCoordinator binding = new CoreRunnerLifecycleCoordinator(null, registrar);
        binding.prepare("harness", HostedAgentDefinitions.builder().add("pooled-agent", handler).build());
        if (owner == null) {
            owner = binding;
            boolean started = false;
            try {
                owner.start();
                started = true;
            } finally {
                if (!started) {
                    close();
                }
            }
        }
    }

    /** {@inheritDoc} */
    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            if (owner != null) {
                owner.stop();
            }
        }
    }
}
