/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/application_config/cron_policy.py.
 *
 * <p>Upper limit of scheduled-task panel jobs per user: stored in the Manager DB and pushed to the Gateway. This
 * class holds the module-level functions; the service class is {@link CronPolicyService}.
 *
 * @since 2026-12-18
 */
@Component
public class CronPolicy {
    /** Python {@code _CRON_POLICY_TABLE}. */
    static final String CRON_POLICY_TABLE = "cron_policy";

    /** Python {@code _GATEWAY_PATH}. */
    static final String GATEWAY_PATH = "/api/v1/cron-policy";

    private static final String LIMIT_ERROR = "max_jobs_per_user must be an integer >= 0";

    private final Client client;

    /**
     * Creates the module bean.
     *
     * @param client Manager to Gateway config push client ({@code gateway_request})
     */
    public CronPolicy(Client client) {
        this.client = client;
    }

    /**
     * Full sync: PUTs this instance's cron policy to the Gateway; skipped when there is no managed row.
     * Python {@code push_cron_policy_sync_to_gateway}.
     *
     * @param handler DB handler
     * @param clusterId instance (cluster) id
     * @return the gateway response envelope, or the "not synced" envelope when no managed row exists
     * @throws IllegalArgumentException when {@code clusterId} is blank
     */
    public Map<String, Object> pushCronPolicySyncToGateway(DbHandler handler, String clusterId) {
        String jid = clusterId == null ? "" : clusterId.strip();
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Optional<Map<String, Object>> row = handler.get(CRON_POLICY_TABLE, Map.of("cluster_id", jid));
        if (row.isEmpty()) {
            return AuditLogConfig.notSynced();
        }
        return client.gatewayRequest(jid, "PUT", GATEWAY_PATH, rowToGatewayBody(row.get()));
    }

    /**
     * Python {@code _require_limit}: {@code int(raw)} that must be {@code >= 0}; {@code None} and booleans are
     * rejected.
     *
     * @param raw raw limit value
     * @return the limit
     * @throws IllegalArgumentException with {@code "max_jobs_per_user must be an integer >= 0"}
     */
    static long requireLimit(Object raw) {
        if (raw == null || raw instanceof Boolean) {
            throw new IllegalArgumentException(LIMIT_ERROR);
        }
        Number value = PyCompat.pyIntConvert(raw).orElseThrow(() -> new IllegalArgumentException(LIMIT_ERROR));
        if (PyCompat.bigInt(value).signum() < 0) {
            throw new IllegalArgumentException(LIMIT_ERROR);
        }
        return value.longValue();
    }

    /**
     * Python {@code _row_to_dict}: API view of a DB row.
     *
     * @param row DB row
     * @return the API dictionary
     */
    static Map<String, Object> rowToDict(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id"));
        out.put("cluster_id", row.get("cluster_id"));
        out.put("max_jobs_per_user", requireLimit(AuditLogConfig.attr(row, "max_jobs_per_user", 5)));
        out.put("created_at", AuditLogConfig.formatTs(row.get("created_at")).orElse(null));
        out.put("updated_at", AuditLogConfig.formatTs(row.get("updated_at")).orElse(null));
        return out;
    }

    /**
     * Python {@code _row_to_gateway_body}.
     *
     * @param row DB row
     * @return {@code {"max_jobs_per_user": limit}}
     */
    static Map<String, Object> rowToGatewayBody(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("max_jobs_per_user", requireLimit(AuditLogConfig.attr(row, "max_jobs_per_user", 5)));
        return out;
    }
}
