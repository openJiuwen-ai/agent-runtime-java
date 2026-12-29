/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.g;
import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.pyInt;
import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.truthy;

import com.openjiuwen.manager.server.models.QuotaModels;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Port of manager_server/core/quota/team_quota_policy.py (module-level functions and constants).
 *
 * <p>Team quota policies: push to the Gateway first, then write the Manager table. The service class of the same
 * Python module is {@link TeamQuotaPolicyService}.
 *
 * @since 2026-12-18
 */
public final class TeamQuotaPolicy {
    /** Gateway collection path of team quota policies. */
    static final String GATEWAY = "/api/v1/team-quota/policies";

    /** Manager table name. */
    static final String TABLE = QuotaModels.TEAM_QUOTA_POLICY_TABLE_DEF.tableName();

    private static final String SOURCE_MANUAL = "manual";

    private TeamQuotaPolicy() {
    }

    /**
     * Python {@code int(value or default)}: falsy values (null, 0, "", False) fall back to the default.
     */
    static long intOr(Object value, long defaultValue) {
        return truthy(value) ? pyInt(value) : defaultValue;
    }

    /**
     * Python {@code _policy_dict}: the API/JSON shape of a stored policy row.
     *
     * @param row stored row (or row-shaped dict)
     * @return policy dict keyed by wire names
     */
    static Map<String, Object> policyDict(Map<String, ?> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cluster_id", g(row, "cluster_id"));
        out.put("policy_id", g(row, "policy_id"));
        out.put("policy_name", g(row, "policy_name"));
        out.put("policy_desc", g(row, "policy_desc"));
        out.put("match_expr", g(row, "match_expr"));
        out.put("priority", intOr(g(row, "priority", 0), 0));
        out.put("max_teams_per_user", intOr(g(row, "max_teams_per_user", 5), 5));
        out.put("max_teammates_per_team", intOr(g(row, "max_teammates_per_team", 5), 5));
        out.put("max_teams_per_org", intOr(g(row, "max_teams_per_org", 0), 0));
        Object source = g(row, "source");
        out.put("source", truthy(source) ? source : SOURCE_MANUAL);
        out.put("enabled", truthy(g(row, "enabled", Boolean.TRUE)));
        out.put("created_at", timestamp(g(row, "created_at")));
        out.put("updated_at", timestamp(g(row, "updated_at")));
        return out;
    }

    /**
     * Python {@code _gateway_body}: the Gateway upsert payload of a policy row.
     *
     * @param row policy row (normalised by {@link #policyDict} or freshly built by the service)
     * @return Gateway payload
     */
    static Map<String, Object> gatewayBody(Map<String, ?> row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("policy_id", required(row, "policy_id"));
        body.put("policy_name", required(row, "policy_name"));
        body.put("policy_desc", row.get("policy_desc"));
        Object expr = row.get("match_expr");
        body.put("match_expr", expr != null ? expr : new ArrayList<>());
        body.put("priority", intOr(row.get("priority"), 0));
        body.put("max_teams_per_user", pyInt(required(row, "max_teams_per_user")));
        body.put("max_teammates_per_team", pyInt(required(row, "max_teammates_per_team")));
        body.put("max_teams_per_org", intOr(row.get("max_teams_per_org"), 0));
        Object source = row.get("source");
        body.put("source", truthy(source) ? source : SOURCE_MANUAL);
        body.put("enabled", truthy(row.containsKey("enabled") ? row.get("enabled") : Boolean.TRUE));
        return body;
    }

    /**
     * Returns the Gateway path and upsert payload for a stored policy.
     *
     * @param row stored policy row
     * @return (path, payload) pair
     */
    public static Map.Entry<String, Map<String, Object>> gatewayUpsertRequest(Map<String, ?> row) {
        return Map.entry(GATEWAY, gatewayBody(policyDict(row)));
    }

    /**
     * Python {@code row["name"]}: raises {@link NoSuchElementException} (Python {@code KeyError}) when the
     * key is absent.
     */
    static Object required(Map<String, ?> row, String name) {
        if (!row.containsKey(name)) {
            throw new NoSuchElementException(name);
        }
        return row.get(name);
    }

    /**
     * Timestamps are returned as stored; FastAPI renders datetimes with {@code isoformat()}, so the Java port renders
     * them the same way to keep the JSON identical regardless of the Jackson date configuration.
     */
    static Object timestamp(Object value) {
        if (value == null || value instanceof String) {
            return value;
        }
        return WorkspaceQuotaPolicy.isoformat(value);
    }
}
