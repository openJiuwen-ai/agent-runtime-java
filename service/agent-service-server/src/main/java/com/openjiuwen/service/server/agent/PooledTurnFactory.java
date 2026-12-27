/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Runs a turn on an agent of the {@link AgentPool} when the agent can serve later turns too.
 *
 * <p>A turn that uses MCP servers of its user always gets an agent of its own, released when the turn ends. Such an
 * agent holds a lease on the connections: kept in the pool it would hold them while it is idle, so they would neither
 * be closed after their idle time nor be checked and reopened before the next turn.
 *
 * @since 2026-12-25
 */
public final class PooledTurnFactory implements RoutingAgentHandler.EquippedFactory {

    /**
     * What an agent was built for besides its slot; a turn bound to something else gets a rebuilt agent. The content
     * of the skill directories is not part of it, because an agent reads them again before every model call.
     */
    private record Variant(ModelProfile profile, String permissionProfile, List<Path> skillDirectories,
            Set<String> disabledSkills) {
    }

    private final AgentPool pool;
    private final RoutingAgentHandler.EquippedFactory factory;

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

    @Override
    public AgentHandler build(ModelProfile profile, TurnEquipment equipment, ServeRequest request) {
        if (!equipment.mcpServers().isEmpty()) {
            return factory.build(profile, equipment, request);
        }
        // One slot per session mode and project of the tenant; the agent of a slot is rebuilt when the model, the
        // permission profile or the skills switched off change.
        String slot = textOf(request, "mode") + "\n" + textOf(request, "work_mode") + "\n"
                + textOf(request, "project_dir");
        Variant variant = new Variant(profile, textOf(request, SessionMetadata.PermissionSelection.KEY),
                equipment.skillDirectories(), equipment.disabledSkills());
        AgentPool.Disposer<AgentHandler> disposer = AgentHandler::stop;
        AgentPool.Lease<AgentHandler> lease = pool.acquire(textOf(request, AgentServerHandler.TENANT_KEY_KEY), slot,
                variant, () -> factory.build(profile, equipment, request), disposer);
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
