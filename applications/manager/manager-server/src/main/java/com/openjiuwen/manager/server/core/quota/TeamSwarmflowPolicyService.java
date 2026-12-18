/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.g;
import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.strOrEmpty;

import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/core/quota/team_swarmflow_policy.py (class {@code TeamSwarmflowPolicyService}).
 *
 * <p>Team swarmflow policy CRUD per cluster. Every write is pushed to the cluster Gateway first and written to the
 * Manager table only after the Gateway accepted it. Python {@code ValueError} is ported as
 * {@link IllegalArgumentException} with the same message.
 *
 * @since 2026-12-18
 */
@Service
public class TeamSwarmflowPolicyService {
    private static final String TABLE = TeamSwarmflowPolicy.TABLE;

    private static final String GATEWAY = TeamSwarmflowPolicy.GATEWAY;

    private static final int LIST_LIMIT = 500;

    private final DbHandler handler;

    private final Client gatewayClient;

    /**
     * Creates the service.
     *
     * @param handler Manager database handler
     * @param gatewayClient config push client used for Gateway requests
     */
    public TeamSwarmflowPolicyService(DbHandler handler, Client gatewayClient) {
        this.handler = handler;
        this.gatewayClient = gatewayClient;
    }

    /**
     * Lists the policies of a cluster ordered by priority descending.
     *
     * @param clusterId cluster id
     * @return {@code {items, total}}
     */
    public Map<String, Object> listPolicies(String clusterId) {
        String cid = clusterId.strip();
        List<Map<String, Object>> rows = handler.listRecords(TABLE, Map.of("cluster_id", cid), LIST_LIMIT, 0);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(TeamSwarmflowPolicy.policyDict(row));
        }
        // Stable sort, priority descending (Python sort(reverse=True) keeps the order of equal keys).
        items.sort(Comparator.comparingLong((Map<String, Object> r) -> TeamQuotaPolicy.intOr(r.get("priority"), 0))
                .reversed());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    /**
     * Creates or updates a policy (Gateway first, then the Manager row).
     *
     * @param clusterId cluster id
     * @param policyId policy id; blank creates a new policy with a random id
     * @param policyName policy name (default {@code team-swarmflow})
     * @param policyDesc optional description
     * @param matchExpr match expression (validated)
     * @param priority priority
     * @param swarmflow swarmflow configuration dict ({@code SwarmflowConfig.model_dump()}); empty means none
     * @param enabled enabled flag
     * @param actorId acting user id
     * @return the stored policy dict
     * @throws IllegalArgumentException on validation, Gateway or DB failures (Python {@code ValueError})
     */
    public Map<String, Object> upsert(String clusterId, String policyId, String policyName, String policyDesc,
            Object matchExpr, long priority, Map<String, Object> swarmflow, boolean enabled, String actorId) {
        String cid = clusterId.strip();
        if (cid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Object expr = MatchExpr.validateMatchExpr(matchExpr);
        Map<String, Object> payload = swarmflow != null && !swarmflow.isEmpty() ? swarmflow : null;
        String pid = policyId == null ? "" : policyId.strip();
        if (pid.isEmpty()) {
            pid = Utils.newUuid4();
        }
        Object now = Utils.utcNow();
        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("policy_id", pid));
        if (existing.isPresent() && !strOrEmpty(g(existing.get(), "cluster_id")).equals(cid)) {
            throw new IllegalArgumentException("policy does not belong to this cluster");
        }
        TeamSwarmflowPolicy.validateAgentCapsAgainstLegacy(payload, existing.orElse(null));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", cid);
        row.put("policy_id", pid);
        row.put("policy_name", TeamQuotaPolicyService.orDefault(policyName, "team-swarmflow"));
        row.put("policy_desc", TeamQuotaPolicyService.blankToNull(policyDesc));
        row.put("match_expr", expr);
        row.put("priority", priority);
        row.put("swarmflow", payload);
        row.put("source", "manual");
        row.put("enabled", enabled);
        row.put("updated_at", now);
        row.put("updated_by", actorId);
        push(cid, "PUT", GATEWAY, TeamSwarmflowPolicy.gatewayBody(row));
        if (existing.isEmpty()) {
            row.put("created_at", now);
            row.put("created_by", actorId);
            Map<String, Object> created = handler.create(TABLE, row);
            if (created == null) {
                throw new IllegalArgumentException("failed to create team swarmflow policy");
            }
            return TeamSwarmflowPolicy.policyDict(created);
        }
        Map<String, Object> merged = new LinkedHashMap<>(existing.get());
        merged.putAll(row);
        Map<String, Object> updated = handler.update(TABLE, Map.of("policy_id", pid), row).orElse(merged);
        return TeamSwarmflowPolicy.policyDict(updated);
    }

    /**
     * Deletes a policy (Gateway first, then the Manager row). Deleting a missing policy is a no-op.
     *
     * @param policyId policy id
     * @param clusterId cluster the policy must belong to
     * @throws IllegalArgumentException "policy not found" (wrong cluster) or a Gateway sync failure
     */
    public void delete(String policyId, String clusterId) {
        String pid = policyId.strip();
        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("policy_id", pid));
        if (existing.isEmpty()) {
            return;
        }
        if (!strOrEmpty(g(existing.get(), "cluster_id")).equals(clusterId.strip())) {
            throw new IllegalArgumentException("policy not found");
        }
        push(clusterId.strip(), "DELETE", GATEWAY + "/" + pid, new LinkedHashMap<>());
        handler.delete(TABLE, Map.of("policy_id", pid));
    }

    private void push(String clusterId, String method, String path, Map<String, Object> body) {
        try {
            gatewayClient.gatewayRequest(clusterId, method, path, body);
        } catch (RuntimeException exc) {
            // Boundary mirroring Python "except Exception": any Gateway failure aborts the write as a ValueError.
            throw new IllegalArgumentException(
                    "failed to sync to gateway: " + TeamQuotaPolicyService.pyStrExc(exc), exc);
        }
    }
}
