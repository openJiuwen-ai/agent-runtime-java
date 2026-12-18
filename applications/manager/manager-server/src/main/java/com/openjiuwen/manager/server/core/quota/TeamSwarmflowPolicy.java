/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.g;
import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.truthy;

import com.openjiuwen.manager.server.models.QuotaModels;
import com.openjiuwen.manager.server.schemas.SwarmflowConfig;
import com.openjiuwen.manager.server.schemas.TemplateSchemaValidationError;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/core/quota/team_swarmflow_policy.py (module-level functions and constants).
 *
 * <p>Team swarmflow policies: push to the Gateway first, then write the Manager table (the same push order as team
 * quota). The service class of the same Python module is {@link TeamSwarmflowPolicyService}.
 *
 * @since 2026-12-18
 */
public final class TeamSwarmflowPolicy {
    /** Gateway collection path of team swarmflow policies. */
    static final String GATEWAY = "/api/v1/team-swarmflow/policies";

    /** Manager table name. */
    static final String TABLE = QuotaModels.TEAM_SWARMFLOW_POLICY_TABLE_DEF.tableName();

    private static final String SOURCE_MANUAL = "manual";

    private static final String AGENTS_PER_RUN = "agents_per_run";

    private static final String MAX_AGENTS_TOTAL = "max_agents_total";

    private TeamSwarmflowPolicy() {
    }

    /**
     * Python {@code _effective_agent_caps}: the agent cap pair of a stored swarmflow, normalised by the current
     * {@code SwarmflowConfig} schema; empty when there is no stored value or its shape is invalid.
     *
     * @param old stored {@code swarmflow} column value
     * @return {@code (agents_per_run, max_agents_total)} or empty
     */
    static Optional<long[]> effectiveAgentCaps(Object old) {
        if (!(old instanceof Map) || ((Map<?, ?>) old).isEmpty()) {
            return Optional.empty();
        }
        SwarmflowConfig normalized;
        try {
            normalized = SwarmflowConfig.modelValidate(old);
        } catch (TemplateSchemaValidationError exc) {
            // Python: except ValidationError -> None (the stored shape is invalid under the current schema).
            return Optional.empty();
        }
        return Optional.of(new long[] {normalized.agentsPerRun(), normalized.maxAgentsTotal()});
    }

    /**
     * Python {@code _validate_agent_caps_against_legacy}: "per-workflow agent cap must not exceed the total hard
     * cap" is enforced only when this request actually changes these two values.
     *
     * <p>Stored rows may hold an out-of-range combination allowed by an older schema; toggling the enabled flag or
     * editing unrelated fields sends the original dict back unchanged, which is let through so that legacy data does
     * not block operations; both values then stay as they are.
     *
     * @param payload new swarmflow payload or null
     * @param existing stored row or null
     * @throws IllegalArgumentException when the changed caps violate the relation
     */
    static void validateAgentCapsAgainstLegacy(Map<String, ?> payload, Map<String, ?> existing) {
        if (payload == null) {
            return;
        }
        Object first = payload.get(AGENTS_PER_RUN);
        Object second = payload.get(MAX_AGENTS_TOTAL);
        if (!(isPyInt(first) && isPyInt(second))) {
            return;
        }
        long newPerRun = intValue(first);
        long newTotal = intValue(second);
        Optional<long[]> oldCaps = existing != null ? effectiveAgentCaps(g(existing, "swarmflow")) : Optional.empty();
        if (oldCaps.isPresent() && oldCaps.get()[0] == newPerRun && oldCaps.get()[1] == newTotal) {
            return;
        }
        if (newPerRun > newTotal) {
            throw new IllegalArgumentException("agents_per_run must not exceed max_agents_total");
        }
    }

    /**
     * Python {@code _policy_dict}: the API/JSON shape of a stored policy row.
     *
     * @param row stored row (or row-shaped dict)
     * @return policy dict keyed by wire names
     */
    static Map<String, Object> policyDict(Map<String, ?> row) {
        Object swarmflow = g(row, "swarmflow");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cluster_id", g(row, "cluster_id"));
        out.put("policy_id", g(row, "policy_id"));
        out.put("policy_name", g(row, "policy_name"));
        out.put("policy_desc", g(row, "policy_desc"));
        out.put("match_expr", g(row, "match_expr"));
        out.put("priority", TeamQuotaPolicy.intOr(g(row, "priority", 0), 0));
        out.put("swarmflow", swarmflow instanceof Map ? swarmflow : null);
        Object source = g(row, "source");
        out.put("source", truthy(source) ? source : SOURCE_MANUAL);
        out.put("enabled", truthy(g(row, "enabled", Boolean.TRUE)));
        out.put("created_at", TeamQuotaPolicy.timestamp(g(row, "created_at")));
        out.put("updated_at", TeamQuotaPolicy.timestamp(g(row, "updated_at")));
        return out;
    }

    /**
     * Python {@code _gateway_body}: the Gateway upsert payload of a policy row.
     *
     * @param row policy row
     * @return Gateway payload
     */
    static Map<String, Object> gatewayBody(Map<String, ?> row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("policy_id", TeamQuotaPolicy.required(row, "policy_id"));
        body.put("policy_name", TeamQuotaPolicy.required(row, "policy_name"));
        body.put("policy_desc", row.get("policy_desc"));
        Object expr = row.get("match_expr");
        body.put("match_expr", expr != null ? expr : new ArrayList<>());
        body.put("priority", TeamQuotaPolicy.intOr(row.get("priority"), 0));
        Object swarmflow = row.get("swarmflow");
        body.put("swarmflow", swarmflow instanceof Map ? swarmflow : null);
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

    /** Python {@code isinstance(value, int)} (booleans included). */
    private static boolean isPyInt(Object value) {
        return value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte
                || value instanceof BigInteger || value instanceof Boolean;
    }

    private static long intValue(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value ? 1L : 0L;
        }
        return ((Number) value).longValue();
    }
}
