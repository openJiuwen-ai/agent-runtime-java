/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import java.util.Map;

/**
 * Logical Web authorizer route of one A4P request, matching Python {@code AuthorizerRoute}.
 *
 * @param sessionId session the authorization belongs to
 * @param appId application id, may be empty for HTTP callers that omit the dimension
 * @param agentRefMode agent mode
 * @param agentRefId agent id
 * @param wsId websocket delivery hint
 * @since 2026-12-30
 */
public record A4PAuthorizerRoute(String sessionId, String appId, String agentRefMode, String agentRefId,
        String wsId) {
    /**
     * Canonical modes used when comparing agent modes, matching Python {@code deprecate_mode}.
     */
    private static final Map<String, String> MODE_CANONICAL = Map.ofEntries(
            Map.entry("agent", "agent.work.normal"),
            Map.entry("agent.plan", "agent.work.plan"),
            Map.entry("agent.fast", "agent.work.normal"),
            Map.entry("code", "agent.code.normal"),
            Map.entry("code.normal", "agent.code.normal"),
            Map.entry("code.plan", "agent.code.plan"),
            Map.entry("team", "team.work.normal"),
            Map.entry("team.plan", "team.work.plan"),
            Map.entry("team.plan.normal", "team.work.plan"),
            Map.entry("team.plan.code", "team.code.plan"),
            Map.entry("team.code", "team.code.normal"),
            Map.entry("code.team", "team.code.normal"),
            Map.entry("team.code.plan", "team.code.plan"));

    public A4PAuthorizerRoute {
        sessionId = sessionId == null ? "" : sessionId.strip();
        appId = appId == null ? "" : appId.strip();
        agentRefMode = agentRefMode == null ? "" : agentRefMode.strip();
        agentRefId = agentRefId == null ? "" : agentRefId.strip();
        wsId = wsId == null ? "" : wsId.strip();
    }

    /**
     * Returns the canonical agent mode used for route comparison.
     *
     * @return canonical mode
     */
    public String canonicalMode() {
        String mode = agentRefMode;
        return MODE_CANONICAL.getOrDefault(mode, mode);
    }

    /**
     * Checks whether an inbound route matches this pending route, matching Python
     * {@code WebAuthorizerBroker._route_matches}.
     *
     * @param inbound inbound route
     * @return whether it matches
     */
    public boolean routeMatches(A4PAuthorizerRoute inbound) {
        if (inbound == null) {
            return false;
        }
        if (sessionId.equals(inbound.sessionId) && appId.equals(inbound.appId)
                && canonicalMode().equals(inbound.canonicalMode()) && agentRefId.equals(inbound.agentRefId)) {
            return true;
        }
        if (!sessionId.equals(inbound.sessionId)) {
            return false;
        }
        if (!inbound.appId.isEmpty() && !inbound.appId.equals(appId)) {
            return false;
        }
        if (!inbound.agentRefId.isEmpty() && !inbound.agentRefId.equals(agentRefId)) {
            return false;
        }
        return inbound.agentRefMode.isEmpty() || inbound.canonicalMode().equals(canonicalMode());
    }
}
