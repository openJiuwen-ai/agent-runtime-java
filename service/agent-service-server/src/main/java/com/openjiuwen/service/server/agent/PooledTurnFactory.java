/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongFunction;

/**
 * Runs a turn on an agent of the {@link AgentPool} when the agent can serve later turns too.
 *
 * <p>A turn that uses MCP servers of its user always gets an agent of its own, released when the turn ends. Such an
 * agent holds a lease on the connections: kept in the pool it would hold them while it is idle, so they would neither
 * be closed after their idle time nor be checked and reopened before the next turn.
 *
 * <p>The MCP servers an administrator prescribes for an instance belong to every turn, so a pooled agent keeps them,
 * also when the template changes during a session. Before such an agent serves another turn it is asked whether its
 * servers still answer, and built again if not.
 *
 * @since 2026-12-25
 */
public final class PooledTurnFactory implements RoutingAgentHandler.EquippedFactory {

    /** Forgetting the marks only costs one more rebuild for each of the slots. */
    private static final int MAX_MARKS = 10_000;

    private static final Logger log = LoggerFactory.getLogger(PooledTurnFactory.class);

    private final AgentPool pool;
    private final RoutingAgentHandler.EquippedFactory factory;

    /** Marks the slots whose agent had to be built again because of its MCP servers; every rebuild has its own mark. */
    private final Map<String, Long> rebuilds = new ConcurrentHashMap<>();

    /**
     * Creates the factory.
     *
     * @param pool the pool that lends agents to requests
     * @param factory builds an agent when none can be reused
     */
    public PooledTurnFactory(AgentPool pool, RoutingAgentHandler.EquippedFactory factory) {
        this.pool = pool;
        this.factory = factory;
    }

    /**
     * What an agent was built for besides its slot; a turn bound to something else gets a rebuilt agent. The content
     * of the skill directories is not part of it, because an agent reads them again before every model call.
     */
    private record Variant(ModelProfile profile, String permissionProfile, List<Path> skillDirectories,
            Set<String> disabledSkills, long rebuild) {
    }

    @Override
    public AgentHandler build(ModelProfile profile, TurnEquipment equipment, ServeRequest request) {
        boolean isSingleUse = request.getMetadata() != null
                && Boolean.TRUE.equals(request.getMetadata().get(AgentServerHandler.SINGLE_USE_KEY));
        if (!equipment.mcpServers().isEmpty() || isSingleUse) {
            return factory.build(profile, equipment, request);
        }
        // One slot per session mode and project of the tenant; the agent of a slot is rebuilt when the model, the
        // permission profile or the skills switched off change.
        String slot = textOf(request, "mode") + "\n" + textOf(request, "work_mode") + "\n"
                + textOf(request, "project_dir");
        AgentPool.Disposer<AgentHandler> disposer = AgentHandler::stop;
        String tenantKey = textOf(request, AgentServerHandler.TENANT_KEY_KEY);
        String key = tenantKey + "\n" + slot;
        AtomicBoolean isFresh = new AtomicBoolean();
        LongFunction<AgentPool.Lease<AgentHandler>> acquire = rebuild -> pool.acquire(tenantKey, slot,
                new Variant(profile, textOf(request, SessionMetadata.PermissionSelection.KEY),
                        equipment.skillDirectories(), equipment.disabledSkills(), rebuild), () -> {
                    isFresh.set(true);
                    return factory.build(profile, equipment, request);
                }, disposer);
        AgentPool.Lease<AgentHandler> lease = acquire.apply(rebuilds.getOrDefault(key, 0L));
        if (!isFresh.get() && lease.agent() instanceof ReusableAgent agent
                && !agent.isReusable(equipment.mcpNames())) {
            // Handed back first: the pool replaces an agent only when nobody holds it.
            pool.release(lease, disposer);
            if (rebuilds.size() >= MAX_MARKS) {
                rebuilds.clear();
            }
            log.info("Building the agent again, because an MCP server was lost or is tried again");
            long mark = System.nanoTime();
            rebuilds.put(key, mark);
            lease = acquire.apply(mark);
        }
        return handler(lease, disposer);
    }

    private AgentHandler handler(AgentPool.Lease<AgentHandler> lease, AgentPool.Disposer<AgentHandler> disposer) {
        return lease.isPooled() ? new PooledAgentHandler(lease.agent(), () -> pool.release(lease, disposer))
                : lease.agent();
    }

    /**
     * A metadata value of the request as text, empty when the request carries none.
     *
     * @param request the request whose metadata is read
     * @param key the key of the metadata value
     * @return the metadata value as text, empty when the request carries none
     */
    private static String textOf(ServeRequest request, String key) {
        Object value = request.getMetadata() == null ? null : request.getMetadata().get(key);
        return value instanceof String text ? text : "";
    }
}
