/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.QuotaModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Function;

/**
 * Port of manager_server/core/quota/cluster_sync.py.
 *
 * <p>Replays the stored Manager policy configuration (workspace quota, team quota, team swarmflow) when a Gateway
 * comes online.
 *
 * @since 2026-12-18
 */
@Component
public class ClusterSync {
    private static final Logger LOG = LoggerFactory.getLogger(ClusterSync.class);

    private static final int PAGE_SIZE = 500;

    /** Python {@code order_by=[("id", True)]}: primary key, descending. */
    private static final List<Map.Entry<String, Boolean>> ORDER_BY = List.of(Map.entry("id", Boolean.TRUE));

    private final Client gatewayClient;

    /**
     * Creates the component.
     *
     * @param gatewayClient config push client used for Gateway requests
     */
    public ClusterSync(Client gatewayClient) {
        this.gatewayClient = gatewayClient;
    }

    /**
     * Replays each policy and reports both successful and failed writes per table. A rejected policy does not stop
     * the replay; failures other than key/type/value errors propagate like in Python.
     *
     * @param handler Manager database handler
     * @param clusterId cluster id
     * @return per table name: synced count and failed policy ids
     */
    public Map<String, QuotaPolicySyncResult> syncQuotaPoliciesToGateway(DbHandler handler, String clusterId) {
        List<Map.Entry<String, Function<Map<String, Object>, Map.Entry<String, Map<String, Object>>>>> policies =
                List.of(
                        Map.entry(QuotaModels.WORKSPACE_QUOTA_POLICY_TABLE_DEF.tableName(),
                                WorkspaceQuotaPolicy::gatewayUpsertRequest),
                        Map.entry(QuotaModels.TEAM_QUOTA_POLICY_TABLE_DEF.tableName(),
                                TeamQuotaPolicy::gatewayUpsertRequest),
                        Map.entry(QuotaModels.TEAM_SWARMFLOW_POLICY_TABLE_DEF.tableName(),
                                TeamSwarmflowPolicy::gatewayUpsertRequest));
        Map<String, QuotaPolicySyncResult> result = new LinkedHashMap<>();
        for (Map.Entry<String, Function<Map<String, Object>, Map.Entry<String, Map<String, Object>>>> policy
                : policies) {
            String table = policy.getKey();
            int offset = 0;
            int synced = 0;
            List<String> failedPolicyIds = new ArrayList<>();
            while (true) {
                List<Map<String, Object>> rows = handler.listRecords(
                        table, Map.of("cluster_id", clusterId), PAGE_SIZE, offset, ORDER_BY);
                for (Map<String, Object> row : rows) {
                    if (replay(clusterId, table, row, policy.getValue(), failedPolicyIds)) {
                        synced += 1;
                    }
                }
                offset += rows.size();
                if (rows.size() < PAGE_SIZE) {
                    break;
                }
            }
            result.put(table, new QuotaPolicySyncResult(synced, failedPolicyIds));
        }
        return result;
    }

    private boolean replay(String clusterId, String table, Map<String, Object> row,
            Function<Map<String, Object>, Map.Entry<String, Map<String, Object>>> gatewayUpsert,
            List<String> failedPolicyIds) {
        try {
            Map.Entry<String, Map<String, Object>> request = gatewayUpsert.apply(row);
            gatewayClient.gatewayRequest(clusterId, "PUT", request.getKey(), request.getValue());
            return true;
        } catch (IllegalArgumentException | IllegalStateException | ClassCastException | NullPointerException
                | NoSuchElementException exc) {
            // Python catches (KeyError, TypeError, ValueError): the Java equivalents are NoSuchElementException,
            // ClassCastException / NullPointerException / IllegalStateException, and IllegalArgumentException.
            Object raw = row.get("policy_id");
            String policyId = raw == null ? null : raw.toString();
            failedPolicyIds.add(policyId);
            LOG.warn("Quota policy replay failed cluster_id={} table={} policy_id={} error_type={}",
                    clusterId, table, policyId, exc.getClass().getSimpleName());
            return false;
        }
    }
}
