/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/core/instance/cluster_identity.py.
 *
 * <p>Pushes the cluster identity of an {@code instance_info} row to the single identity row of the Gateway database.
 *
 * @since 2026-12-18
 */
@Component
public class ClusterIdentity {
    /** Python {@code _GATEWAY_PATH}. */
    static final String GATEWAY_PATH = "/api/v1/cluster-identity";

    private final Client client;

    /**
     * Creates the bean.
     *
     * @param client Manager to Gateway config push client ({@code gateway_request})
     */
    public ClusterIdentity(Client client) {
        this.client = client;
    }

    /**
     * Extracts the three fields the Gateway {@code cluster_identity} row stores from an {@code instance_info} row.
     *
     * @param row instance_info row (column map)
     * @return {@code cluster_id}, {@code cluster_name} and {@code namespace} (defaults to {@code default})
     */
    public static Map<String, String> clusterIdentityBody(Map<String, ?> row) {
        String clusterId = text(row, "cluster_id");
        String namespace = text(row, "namespace");
        if (namespace.isEmpty()) {
            namespace = "default";
        }
        Map<String, String> body = new LinkedHashMap<>();
        body.put("cluster_id", clusterId);
        body.put("cluster_name", text(row, "cluster_name"));
        body.put("namespace", namespace);
        return body;
    }

    /**
     * PUTs the id, display name and namespace of the instance to its Gateway.
     *
     * @param handler database handler
     * @param clusterId instance id
     * @return the Gateway response envelope, or {@code {success_flag: true, result: {synced: false}}} when the
     *     instance row does not exist
     * @throws IllegalArgumentException when {@code clusterId} is blank
     */
    public Map<String, Object> pushClusterIdentityToGateway(DbHandler handler, String clusterId) {
        String jid = clusterId == null ? "" : clusterId.strip();
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Optional<Map<String, Object>> row = handler.get(
                InstanceModels.INSTANCE_INFO_TABLE_DEF.tableName(), Map.of("cluster_id", jid));
        if (row.isEmpty()) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success_flag", Boolean.TRUE);
            result.put("result", new LinkedHashMap<>(Map.of("synced", Boolean.FALSE)));
            result.put("transport", "http");
            return result;
        }
        Map<String, Object> body = new LinkedHashMap<>(clusterIdentityBody(row.get()));
        return client.gatewayRequest(jid, "PUT", GATEWAY_PATH, body);
    }

    /** Python {@code str(getattr(row, key, "") or "").strip()}. */
    private static String text(Map<String, ?> row, String key) {
        Object value = row == null ? null : row.get(key);
        if (value == null) {
            return "";
        }
        return String.valueOf(value).strip();
    }
}
