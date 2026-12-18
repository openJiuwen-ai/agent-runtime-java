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
 * Port of manager_server/core/quota/team_quota_policy.py (class {@code TeamQuotaPolicyService}).
 *
 * <p>Team quota policy CRUD per cluster. Every write is pushed to the cluster Gateway first and written to the
 * Manager table only after the Gateway accepted it. Python {@code ValueError} is ported as
 * {@link IllegalArgumentException} with the same message.
 *
 * @since 2026-12-18
 */
@Service
public class TeamQuotaPolicyService {
    private static final String TABLE = TeamQuotaPolicy.TABLE;

    private static final String GATEWAY = TeamQuotaPolicy.GATEWAY;

    private static final int LIST_LIMIT = 500;

    private static final int LIMIT_MAX = 1000;

    private final DbHandler handler;

    private final Client gatewayClient;

    /**
     * Creates the service.
     *
     * @param handler Manager database handler
     * @param gatewayClient config push client used for Gateway requests
     */
    public TeamQuotaPolicyService(DbHandler handler, Client gatewayClient) {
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
            items.add(TeamQuotaPolicy.policyDict(row));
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
     * @param policyName policy name (default {@code team-quota})
     * @param policyDesc optional description
     * @param matchExpr match expression (validated)
     * @param priority priority
     * @param maxTeamsPerUser teams per user, 1..1000
     * @param maxTeammatesPerTeam teammates per team, 1..1000
     * @param maxTeamsPerOrg teams per organisation, 0..1000 (0 = unlimited)
     * @param enabled enabled flag
     * @param actorId acting user id
     * @return the stored policy dict
     * @throws IllegalArgumentException on validation, Gateway or DB failures (Python {@code ValueError})
     */
    public Map<String, Object> upsert(String clusterId, String policyId, String policyName, String policyDesc,
            Object matchExpr, long priority, long maxTeamsPerUser, long maxTeammatesPerTeam, long maxTeamsPerOrg,
            boolean enabled, String actorId) {
        String cid = clusterId.strip();
        if (cid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        long x = maxTeamsPerUser;
        long y = maxTeammatesPerTeam;
        long z = maxTeamsPerOrg;
        if (x < 1 || x > LIMIT_MAX) {
            throw new IllegalArgumentException("quota limits must be between 1 and 1000");
        }
        if (y < 1 || y > LIMIT_MAX) {
            throw new IllegalArgumentException("quota limits must be between 1 and 1000");
        }
        if (z < 0 || z > LIMIT_MAX) {
            throw new IllegalArgumentException("max_teams_per_org must be between 0 and 1000");
        }
        Object expr = MatchExpr.validateMatchExpr(matchExpr);
        String pid = policyId == null ? "" : policyId.strip();
        if (pid.isEmpty()) {
            pid = Utils.newUuid4();
        }
        Object now = Utils.utcNow();
        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("policy_id", pid));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", cid);
        row.put("policy_id", pid);
        row.put("policy_name", orDefault(policyName, "team-quota"));
        row.put("policy_desc", blankToNull(policyDesc));
        row.put("match_expr", expr);
        row.put("priority", priority);
        row.put("max_teams_per_user", x);
        row.put("max_teammates_per_team", y);
        row.put("max_teams_per_org", z);
        row.put("source", "manual");
        row.put("enabled", enabled);
        row.put("updated_at", now);
        row.put("updated_by", actorId);
        push(cid, "PUT", GATEWAY, TeamQuotaPolicy.gatewayBody(row));
        if (existing.isEmpty()) {
            row.put("created_at", now);
            row.put("created_by", actorId);
            Map<String, Object> created = handler.create(TABLE, row);
            if (created == null) {
                throw new IllegalArgumentException("failed to create team quota policy");
            }
            return TeamQuotaPolicy.policyDict(created);
        }
        if (!strOrEmpty(g(existing.get(), "cluster_id")).equals(cid)) {
            throw new IllegalArgumentException("policy does not belong to this cluster");
        }
        Map<String, Object> merged = new LinkedHashMap<>(existing.get());
        merged.putAll(row);
        Map<String, Object> updated = handler.update(TABLE, Map.of("policy_id", pid), row).orElse(merged);
        return TeamQuotaPolicy.policyDict(updated);
    }

    /**
     * Deletes a policy (Gateway first, then the Manager row).
     *
     * @param policyId policy id
     * @param clusterId cluster the policy must belong to
     * @throws IllegalArgumentException "policy not found" or a Gateway sync failure
     */
    public void delete(String policyId, String clusterId) {
        String pid = policyId.strip();
        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("policy_id", pid));
        if (existing.isEmpty()) {
            throw new IllegalArgumentException("policy not found");
        }
        if (!strOrEmpty(g(existing.get(), "cluster_id")).equals(clusterId.strip())) {
            throw new IllegalArgumentException("policy not found");
        }
        push(clusterId.strip(), "DELETE", GATEWAY + "/" + pid, new LinkedHashMap<>());
        handler.delete(TABLE, Map.of("policy_id", pid));
    }

    /**
     * Reads the team quota usage from the Gateway.
     *
     * @param clusterId cluster id
     * @return the Gateway {@code result} when it carries {@code items}, else {@code {items: [], count: 0}}
     * @throws IllegalArgumentException when the Gateway request fails
     */
    public Map<String, Object> listUsage(String clusterId) {
        String cid = clusterId.strip();
        Map<String, Object> data;
        try {
            data = gatewayClient.gatewayRequest(cid, "GET", "/api/v1/team-quota/usage", null);
        } catch (RuntimeException exc) {
            // Boundary mirroring Python "except Exception": any Gateway failure becomes a ValueError.
            throw new IllegalArgumentException("failed to read gateway usage: " + pyStrExc(exc), exc);
        }
        Object inner = data != null ? data.get("result") : null;
        if (inner instanceof Map && ((Map<?, ?>) inner).containsKey("items")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) inner;
            return result;
        }
        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("items", new ArrayList<>());
        empty.put("count", 0);
        return empty;
    }

    private void push(String clusterId, String method, String path, Map<String, Object> body) {
        try {
            gatewayClient.gatewayRequest(clusterId, method, path, body);
        } catch (RuntimeException exc) {
            // Boundary mirroring Python "except Exception": any Gateway failure aborts the write as a ValueError.
            throw new IllegalArgumentException("failed to sync to gateway: " + pyStrExc(exc), exc);
        }
    }

    /** Python {@code (value or default).strip() or default}. */
    static String orDefault(String value, String defaultValue) {
        String text = (value == null || value.isEmpty() ? defaultValue : value).strip();
        return text.isEmpty() ? defaultValue : text;
    }

    /** Python {@code (value or "").strip() or None}. */
    static String blankToNull(String value) {
        String text = value == null ? "" : value.strip();
        return text.isEmpty() ? null : text;
    }

    /** Python {@code str(exc)}: the message, or "" when the exception has none. */
    static String pyStrExc(Exception exc) {
        String msg = exc.getMessage();
        return msg == null ? "" : msg;
    }
}
