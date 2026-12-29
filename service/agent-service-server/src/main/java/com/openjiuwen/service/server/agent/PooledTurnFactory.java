/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentPool;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.AgentSlotKey;
import com.openjiuwen.service.server.extension.TurnEquipment;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    /** The channel every request of this server arrives on. */
    private static final String DEFAULT_CHANNEL = "default";

    private final AgentPool pool;
    private final RoutingAgentHandler.EquippedFactory factory;
    private final InstanceSettings instanceSettings;

    /** Marks the slots whose agent had to be built again because of its MCP servers; every rebuild has its own mark. */
    private final Map<String, Long> rebuilds = new ConcurrentHashMap<>();

    /**
     * Creates the factory for requests whose agents are built from nothing but the model, the permission profile
     * and the skills.
     *
     * @param pool the pool that lends agents to requests
     * @param factory builds an agent when none can be reused
     */
    public PooledTurnFactory(AgentPool pool, RoutingAgentHandler.EquippedFactory factory) {
        this(pool, factory, request -> Map.of());
    }

    /**
     * Creates the factory.
     *
     * @param pool the pool that lends agents to requests
     * @param factory builds an agent when none can be reused
     * @param instanceSettings reads what else the agents of the requests are built from
     */
    public PooledTurnFactory(AgentPool pool, RoutingAgentHandler.EquippedFactory factory,
            InstanceSettings instanceSettings) {
        this.pool = pool;
        this.factory = factory;
        this.instanceSettings = instanceSettings;
    }

    /**
     * What an agent was built for besides its slot; a turn bound to something else gets a rebuilt agent. The content
     * of the skill directories is not part of it, because an agent reads them again before every model call. The
     * settings of the instance cover everything else the agent is built from, for instance the react settings, the
     * advanced switches, the permission policy and the model timeout.
     */
    private record Variant(ModelProfile profile, String permissionProfile, List<Path> skillDirectories,
            Set<String> disabledSkills, Map<String, Object> instanceSettings, long rebuild) {
    }

    /** Reads the settings of the instance a request belongs to, which an agent of the request is built from. */
    @FunctionalInterface
    public interface InstanceSettings {
        /**
         * Reads the settings of the instance of a request.
         *
         * @param request the request about to be served
         * @return the settings; equal settings let turns of one slot share an agent
         */
        Map<String, Object> of(ServeRequest request);
    }

    @Override
    public AgentHandler build(ModelProfile profile, TurnEquipment equipment, ServeRequest request) {
        boolean isSingleUse = request.getMetadata() != null
                && Boolean.TRUE.equals(request.getMetadata().get(AgentServerHandler.SINGLE_USE_KEY));
        if (!equipment.mcpServers().isEmpty() || isSingleUse) {
            return factory.build(profile, equipment, request);
        }
        // One slot per channel, session mode, work mode and project of the tenant, as Python builds its agent
        // cache key. The agent of a slot is rebuilt when anything it was built from changes.
        String slot = AgentSlotKey.of(DEFAULT_CHANNEL, textOf(request, "mode"), textOf(request, "work_mode"),
                textOf(request, "project_dir"));
        AgentPool.Disposer<AgentHandler> disposer = AgentHandler::stop;
        String tenantKey = textOf(request, AgentServerHandler.TENANT_KEY_KEY);
        String key = tenantKey + "\n" + slot;
        AtomicBoolean isFresh = new AtomicBoolean();
        LongFunction<AgentPool.Lease<AgentHandler>> acquire = rebuild -> pool.acquire(tenantKey, slot,
                new Variant(profile, textOf(request, SessionMetadata.PermissionSelection.KEY),
                        equipment.skillDirectories(), equipment.disabledSkills(), instanceSettings.of(request),
                        rebuild), () -> {
                    isFresh.set(true);
                    AgentHandler agent = factory.build(profile, equipment, request);
                    logCreated(request);
                    return agent;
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
     * Writes the two creation lines once an agent was built for the pool: the agent with the IDs the gateway
     * sent, and the agent with the key the Python kernel caches a web agent under. The swarm_ee test framework
     * reads both lines, so their wording is a contract.
     *
     * <p>The lines live in this factory, not in the pool, because the layering differs from the Python kernel.
     * There an {@code AgentManager} is created per tenant; it holds the request and creates the web agent, so
     * it logs both. This kernel has no such class: the {@link AgentPool} lends agents per tenant slot and knows
     * nothing of a request, while this factory holds the request and runs exactly once per agent actually built.
     * A line written by the caller of {@link #build} could not tell a creation from a reuse.
     *
     * @param request the request the agent was built for
     */
    private static void logCreated(ServeRequest request) {
        String userId = Objects.requireNonNullElse(request.getUserId(), "");
        log.info("[PooledTurnFactory] agent built agent_id={}, service_id={}, workspace_key={} user_id={}",
                textOf(request, "agent_id"), textOf(request, "service_id"), textOf(request, "workspace_key"),
                userId);
        log.info("[PooledTurnFactory] agent created cache_key={} user_id={}",
                textOf(request, AgentServerHandler.WEB_AGENT_CACHE_KEY_KEY), userId);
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
