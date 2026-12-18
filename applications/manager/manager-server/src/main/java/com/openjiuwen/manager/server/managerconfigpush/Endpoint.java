/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.managerconfigpush;

import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule.InstanceRows;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule.InstanceRowsFilter;
import com.openjiuwen.manager.server.infrastructure.Db;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

/**
 * Port of manager_server/manager_config_push/endpoint.py.
 *
 * <p>Resolves the Gateway / Runtime HTTP entry points of an instance ({@code instance_info.gateway_host} /
 * {@code instance_info.runtime_host}).
 *
 * @since 2026-12-18
 */
@Component
public class Endpoint {
    /** Default {@code status} filter of {@code list_reachable_cluster_ids}. */
    public static final String DEFAULT_REACHABLE_STATUS = "online";

    /** Page size used by {@code list_reachable_cluster_ids}. */
    static final int REACHABLE_LIMIT = 10_000;

    private final Db db;
    private final InstanceServiceModule instanceService;

    /**
     * Creates the endpoint resolver.
     *
     * @param db DB handler provider ({@code get_db_handler})
     * @param instanceService instance row access ({@code get_instance_row} / {@code list_instance_rows})
     */
    public Endpoint(Db db, InstanceServiceModule instanceService) {
        this.db = db;
        this.instanceService = instanceService;
    }

    /**
     * Resolves the Gateway configuration delivery base URL ({@code gateway_host}).
     *
     * @param row instance row
     * @return base URL without trailing slashes, empty when unset
     */
    public static Optional<String> resolveGatewayEndpoint(Map<String, Object> row) {
        return hostColumn(row, "gateway_host");
    }

    /**
     * Resolves the Runtime {@code config_sync} base URL ({@code runtime_host}).
     *
     * @param row instance row
     * @return base URL without trailing slashes, empty when unset
     */
    public static Optional<String> resolveRuntimeEndpoint(Map<String, Object> row) {
        return hostColumn(row, "runtime_host");
    }

    /**
     * Resolves the Gateway base URL of an instance.
     *
     * @param clusterId instance ID
     * @return Gateway base URL
     * @throws IllegalArgumentException when the instance does not exist or has no {@code gateway_host}
     */
    public String requireGatewayEndpoint(String clusterId) {
        Optional<Map<String, Object>> row = instanceService.getInstanceRow(db.getDbHandler(), clusterId);
        if (row.isEmpty()) {
            throw new IllegalArgumentException("instance not found: " + Client.pyRepr(clusterId));
        }
        Optional<String> endpoint = resolveGatewayEndpoint(row.get());
        if (endpoint.isEmpty()) {
            throw new IllegalArgumentException("no gateway_host for cluster_id=" + Client.pyRepr(clusterId)
                    + "; set gateway_host on the instance");
        }
        return endpoint.get();
    }

    /**
     * Resolves the Runtime base URL of an instance ({@code runtime_host}).
     *
     * @param clusterId instance ID
     * @return Runtime base URL
     * @throws IllegalArgumentException when the instance does not exist or has no {@code runtime_host}
     */
    public String requireRuntimeEndpoint(String clusterId) {
        Optional<Map<String, Object>> row = instanceService.getInstanceRow(db.getDbHandler(), clusterId);
        if (row.isEmpty()) {
            throw new IllegalArgumentException("instance not found: " + Client.pyRepr(clusterId));
        }
        Optional<String> endpoint = resolveRuntimeEndpoint(row.get());
        if (endpoint.isEmpty()) {
            throw new IllegalArgumentException("no runtime_host for cluster_id=" + Client.pyRepr(clusterId)
                    + "; set runtime_host on the instance");
        }
        return endpoint.get();
    }

    /**
     * {@code list_reachable_cluster_ids()} with the default handler and {@code status="online"}.
     *
     * @return IDs of online instances that have a {@code gateway_host}
     */
    public List<String> listReachableClusterIds() {
        return listReachableClusterIds(null, DEFAULT_REACHABLE_STATUS);
    }

    /**
     * {@code list_reachable_cluster_ids(handler)} with {@code status="online"}.
     *
     * @param handler DB handler, or {@code null} for the default one
     * @return IDs of online instances that have a {@code gateway_host}
     */
    public List<String> listReachableClusterIds(DbHandler handler) {
        return listReachableClusterIds(handler, DEFAULT_REACHABLE_STATUS);
    }

    /**
     * Lists the instances with the given Gateway status that have a Gateway endpoint.
     *
     * @param handler DB handler, or {@code null} for the default one
     * @param status {@code gateway_status} filter (empty means no filter, like Python)
     * @return cluster IDs in DB order
     */
    public List<String> listReachableClusterIds(DbHandler handler, String status) {
        DbHandler h = handler != null ? handler : db.getDbHandler();
        InstanceRows rows = instanceService.listInstanceRows(h,
                new InstanceRowsFilter(status, null, 0, REACHABLE_LIMIT, null, null));
        List<String> out = new ArrayList<>();
        for (Map<String, Object> row : rows.rows()) {
            String jid = text(row.get("cluster_id")).strip();
            if (!jid.isEmpty() && resolveGatewayEndpoint(row).isPresent()) {
                out.add(jid);
            }
        }
        return out;
    }

    private static Optional<String> hostColumn(Map<String, Object> row, String column) {
        String host = stripTrailingSlashes(text(row == null ? null : row.get(column)).strip());
        return host.isEmpty() ? Optional.empty() : Optional.of(host);
    }

    /** Python {@code str(value or "")}: falsy values become the empty string. */
    private static String text(Object value) {
        if (value == null || Boolean.FALSE.equals(value)) {
            return "";
        }
        if (value instanceof Number number && number.doubleValue() == 0.0) {
            return "";
        }
        return String.valueOf(value);
    }

    /** Python {@code str.rstrip("/")}. */
    static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }
}
