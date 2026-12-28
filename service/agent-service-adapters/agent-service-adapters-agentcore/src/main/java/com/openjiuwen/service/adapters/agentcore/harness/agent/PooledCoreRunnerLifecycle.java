/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.service.adapters.agentcore.agentfw.CoreRunnerLifecycleCoordinator;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;

/**
 * Owns the process Runner across lazily created pool entries and pool generations.
 *
 * <p>The middleware and the external-service registrar are both handed to the coordinator that starts the
 * Runner, so the checkpointer and the middleware settings are written into the Runner configuration on the
 * same path as the external services, right before {@code Runner.start()}. The application no longer depends
 * on the middleware auto-configuration having written the global configuration earlier.
 *
 * @since 0.1.0
 */
public final class PooledCoreRunnerLifecycle implements AutoCloseable {
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(PooledCoreRunnerLifecycle.class);

    private final MiddlewareAdapterRegistrar middleware;
    private final ExternalSvcAdapterRegistrar registrar;
    private CoreRunnerLifecycleCoordinator owner;
    private boolean isClosed;

    /**
     * Creates the application-scoped owner without a middleware registrar.
     *
     * @param registrar process external-service registration
     */
    public PooledCoreRunnerLifecycle(ExternalSvcAdapterRegistrar registrar) {
        this(null, registrar);
    }

    /**
     * Creates the application-scoped owner; no model or Runner is started yet.
     *
     * @param middleware process middleware registration, may be {@code null} when the application has none
     * @param registrar process external-service registration
     */
    public PooledCoreRunnerLifecycle(MiddlewareAdapterRegistrar middleware, ExternalSvcAdapterRegistrar registrar) {
        this.middleware = middleware;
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
        if (isClosed) {
            throw new IllegalStateException("Core pool lifecycle is closed");
        }
        // Runtime's declarations are immutable. Prepare each lazy entry independently,
        // but only the first coordinator owns start/stop for the process Runner.
        CoreRunnerLifecycleCoordinator binding = new CoreRunnerLifecycleCoordinator(middleware, registrar);
        binding.prepare("harness", HostedAgentDefinitions.builder().add("pooled-agent", handler).build());
        if (owner == null) {
            owner = binding;
            boolean isStarted = false;
            try {
                owner.start();
                isStarted = true;
            } finally {
                if (!isStarted) {
                    close();
                }
            }
        }
    }

    /**
     * Asks Core to drop the checkpoints it holds for one session, without waiting for the removal.
     *
     * <p>Core does not delete the agent checkpoint when a run ends, so a deleted session would keep its state
     * in the checkpointer until it expires. {@code Runner.release(sessionId)} removes everything stored under
     * the session prefix. The removal runs on Core's own thread; this method only starts it. A failure is
     * logged and otherwise left alone, because nothing depends on the outcome: the checkpoints expire on their
     * own, and a caller that deletes a session must not wait for the checkpointer or fail because of it.
     *
     * <p>Nothing happens when the process Runner was never started or is already stopped: no checkpoint of this
     * process can exist then, and Core answers every call on a stopped Runner with a failure.
     *
     * @param sessionId identifier of the session whose checkpoints are dropped
     */
    public void releaseSession(String sessionId) {
        CoreRunnerLifecycleCoordinator running;
        synchronized (this) {
            running = isClosed ? null : owner;
        }
        if (running == null) {
            return;
        }
        Runner.release(sessionId).whenComplete((ignored, failure) -> {
            if (failure != null) {
                log.error("Core did not release the checkpoints of session {}", sessionId, failure);
            }
        });
    }

    /** {@inheritDoc} */
    @Override
    public synchronized void close() {
        if (!isClosed) {
            isClosed = true;
            if (owner != null) {
                owner.stop();
            }
        }
    }
}
