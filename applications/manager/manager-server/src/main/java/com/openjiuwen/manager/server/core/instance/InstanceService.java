/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import com.openjiuwen.manager.server.core.instance.InstanceServiceModule.InstanceRows;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule.InstanceRowsFilter;
import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.CreateInstanceBody;
import com.openjiuwen.manager.server.schemas.InstanceDetail;
import com.openjiuwen.manager.server.schemas.InstanceListQuery;
import com.openjiuwen.manager.server.schemas.InstanceUpdateBody;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Port of manager_server/core/instance/instance_service.py ({@code class InstanceService}).
 *
 * <p>Instance CRUD used by the instance router. Python builds one service per request around the request's
 * {@code DBHandler}; the Java bean uses the application {@link DbHandler}.
 *
 * @since 2026-12-18
 */
@Service
public class InstanceService {
    /** Fields of {@code InstanceUpdateBody} whose values are stripped. */
    static final List<String> STRIP_FIELDS = List.of(
            "cluster_name",
            "description",
            "namespace",
            "space_id",
            "updated_by");

    private static final Logger LOG = LoggerFactory.getLogger(InstanceService.class);

    private static final int MAX_PAGE_SIZE = 200;

    private static final int MEMORY_SEARCH_LIMIT = 10_000;

    private final DbHandler handler;

    private final InstanceServiceModule module;

    private final DevMode devMode;

    private final ConfigHostProbe configHostProbe;

    private final ObjectProvider<RuntimeIdentity> runtimeIdentity;

    private final ObjectProvider<InstanceDataLifecycle> instanceDataLifecycle;

    /**
     * Creates the service.
     *
     * @param handler DB handler
     * @param module module-level functions of instance_service.py
     * @param devMode offline development switch
     * @param configHostProbe config host reachability probe
     * @param runtimeIdentity runtime identity fetcher (lazy, Python imports it inside the method)
     * @param instanceDataLifecycle instance data purge (lazy, Python imports it inside the method)
     */
    public InstanceService(
            DbHandler handler,
            InstanceServiceModule module,
            DevMode devMode,
            ConfigHostProbe configHostProbe,
            ObjectProvider<RuntimeIdentity> runtimeIdentity,
            ObjectProvider<InstanceDataLifecycle> instanceDataLifecycle) {
        this.handler = handler;
        this.module = module;
        this.devMode = devMode;
        this.configHostProbe = configHostProbe;
        this.runtimeIdentity = runtimeIdentity;
        this.instanceDataLifecycle = instanceDataLifecycle;
    }

    /**
     * Creates an instance after checking both config hosts are free and reachable.
     *
     * @param body create body
     * @return {@code cluster_id}, {@code namespace} and host/status of both sides
     * @throws IllegalArgumentException on validation, conflict or reachability failures (HTTP 400)
     */
    public Map<String, Object> create(CreateInstanceBody body) {
        boolean offline = devMode.offlineDevEnabled();
        String clusterId = module.resolveClusterId(handler, body.clusterId());
        String gatewayHost = InstanceServiceModule.normHost(body.gatewayHost()).orElse(null);
        String runtimeHost = InstanceServiceModule.normHost(body.runtimeHost()).orElse(null);
        if (gatewayHost == null) {
            throw new IllegalArgumentException("gateway_host is required");
        }
        if (runtimeHost == null) {
            throw new IllegalArgumentException("runtime_host is required");
        }
        module.assertConfigHostAvailable(handler, gatewayHost, "gateway_host", null);
        module.assertConfigHostAvailable(handler, runtimeHost, "runtime_host", null);
        Map<String, Object> data = InstanceServiceModule.instanceDataForStore(body.data(), false);
        configHostProbe.requireConfigHostsReachable(
                gatewayHost, ConfigHostProbe.runtimeProbeEnabled() ? runtimeHost : null);
        String namespace = InstanceServiceModule.normNamespace(body.namespace());
        String createdBy = orDefault(body.createdBy(), "system");
        Map<String, Object> rowData = new LinkedHashMap<>();
        rowData.put("cluster_id", clusterId);
        rowData.put("cluster_name", body.clusterName().strip());
        rowData.put("description", body.description());
        rowData.put("namespace", namespace);
        rowData.put("gateway_host", gatewayHost);
        rowData.put("gateway_status", "pending");
        rowData.put("runtime_host", runtimeHost);
        rowData.put("runtime_status", "pending");
        rowData.put("data", data);
        rowData.put("space_id", orDefault(body.spaceId(), "default"));
        rowData.put("created_by", createdBy);
        rowData.put("updated_by", createdBy);
        Map<String, Object> row = module.createInstanceRow(handler, rowData);

        if (!offline) {
            // The probe succeeded during creation: go online now instead of waiting for the periodic scan.
            module.applyHealthProbeResult(handler, clusterId, InstanceServiceModule.SIDE_GATEWAY, true);
            row = module.getInstanceRow(handler, clusterId).orElse(row);
        }

        if (ConfigHostProbe.runtimeProbeEnabled() && !offline) {
            try {
                // Only checks that the Runtime is reachable.
                runtimeIdentity.getObject().fetchRuntimeIdentityFromHealth(runtimeHost);
            } catch (IllegalArgumentException exc) {
                module.deleteInstanceRow(handler, clusterId);
                throw exc;
            }
            module.applyHealthProbeResult(handler, clusterId, InstanceServiceModule.SIDE_RUNTIME, true);
            row = module.getInstanceRow(handler, clusterId).orElse(row);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cluster_id", clusterId);
        out.put("namespace", attr(row, "namespace", namespace));
        out.put("gateway_host", attr(row, "gateway_host", gatewayHost));
        out.put("gateway_status", attr(row, "gateway_status", "pending"));
        out.put("runtime_host", attr(row, "runtime_host", runtimeHost));
        out.put("runtime_status", attr(row, "runtime_status", "pending"));
        return out;
    }

    /** Python {@code (value or default).strip() or default}. */
    private static String orDefault(String value, String fallback) {
        String text = (value == null || value.isEmpty() ? fallback : value).strip();
        return text.isEmpty() ? fallback : text;
    }

    /** Python {@code getattr(row, key, default)}: the column value when present (even None). */
    private static Object attr(Map<String, Object> row, String key, Object fallback) {
        return row.containsKey(key) ? row.get(key) : fallback;
    }

    /**
     * Lists instances. A search term filters in memory over at most 10 000 rows; otherwise the DB pages.
     *
     * @param query list query
     * @return {@code items}, {@code total}, {@code page}, {@code page_size}
     */
    public Map<String, Object> listInstances(InstanceListQuery query) {
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), MAX_PAGE_SIZE);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        String sortBy = query.sortBy() == null || query.sortBy().strip().isEmpty() ? null : query.sortBy().strip();
        boolean needsMemory = !searchQuery.isEmpty();

        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.gatewayStatus() != null && !query.gatewayStatus().isEmpty()) {
            filters.put("gateway_status", query.gatewayStatus());
        }
        if (query.runtimeStatus() != null && !query.runtimeStatus().isEmpty()) {
            filters.put("runtime_status", query.runtimeStatus());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        if (needsMemory) {
            List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(
                    sortBy != null && InstanceServiceModule.DB_INSTANCE_SORT_FIELDS.contains(sortBy) ? sortBy : null,
                    query.sortOrder(),
                    InstanceServiceModule.DB_INSTANCE_SORT_FIELDS,
                    InstanceServiceModule.DEFAULT_INSTANCE_ORDER_BY);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> row : handler.listRecords(
                    InstanceServiceModule.INSTANCE_TABLE, filters, MEMORY_SEARCH_LIMIT, 0, orderBy)) {
                if (InstanceServiceModule.matchesInstanceSearch(row, searchQuery)) {
                    rows.add(row);
                }
            }
            int total = rows.size();
            int offset = (page - 1) * pageSize;
            List<Map<String, Object>> items = new ArrayList<>();
            for (int i = offset; i < Math.min(offset + pageSize, total); i++) {
                items.add(InstanceServiceModule.instanceRowToSummary(rows.get(i)));
            }
            result.put("items", items);
            result.put("total", total);
            result.put("page", page);
            result.put("page_size", pageSize);
            return result;
        }

        int offset = (page - 1) * pageSize;
        InstanceRows rows = module.listInstanceRows(handler, new InstanceRowsFilter(
                query.gatewayStatus(), query.runtimeStatus(), offset, pageSize, sortBy, query.sortOrder()));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows.rows()) {
            items.add(InstanceServiceModule.instanceRowToSummary(row));
        }
        result.put("items", items);
        result.put("total", rows.total());
        result.put("page", page);
        result.put("page_size", pageSize);
        return result;
    }

    /**
     * Reads one instance.
     *
     * @param clusterId instance ID
     * @return the detail or empty
     */
    public Optional<InstanceDetail> get(String clusterId) {
        return module.getInstanceRow(handler, clusterId).map(InstanceServiceModule::instanceRowToDetail);
    }

    /**
     * Deletes an instance: purges remote and local instance data (best-effort), then the instance row.
     *
     * @param clusterId instance ID
     * @return false when the instance does not exist
     */
    public boolean delete(String clusterId) {
        if (module.getInstanceRow(handler, clusterId).isEmpty()) {
            return false;
        }
        try {
            instanceDataLifecycle.getObject().purgeInstanceAllData(handler, clusterId);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": a purge failure must not block deleting the instance row.
            LOG.warn("[Instance] purge instance data failed for {}", clusterId, exc);
        }
        module.deleteInstanceRow(handler, clusterId);
        return true;
    }

    /**
     * Updates instance_info from the request body; fields not sent are left unchanged.
     *
     * @param clusterId instance ID
     * @param body update body (tracks which fields were sent)
     * @return the updated detail, or empty when the instance does not exist
     * @throws IllegalArgumentException on validation, conflict or reachability failures (HTTP 400)
     */
    public Optional<InstanceDetail> update(String clusterId, InstanceUpdateBody body) {
        return update(clusterId, body.modelDumpExcludeUnset());
    }

    /**
     * Updates instance_info; fields not sent are left unchanged. Gateway / Runtime status and last_alive are
     * maintained by the Manager probe and cannot be changed here.
     *
     * @param clusterId instance ID
     * @param setFields {@code InstanceUpdateBody.model_dump(exclude_unset=True)}: only the keys the client sent
     * @return the updated detail, or empty when the instance does not exist
     * @throws IllegalArgumentException on validation, conflict or reachability failures (HTTP 400)
     */
    public Optional<InstanceDetail> update(String clusterId, Map<String, Object> setFields) {
        String jid = clusterId == null ? "" : clusterId.strip();
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        Map<String, Object> updates = new LinkedHashMap<>(setFields);
        if (updates.isEmpty()) {
            return get(jid);
        }
        Optional<Map<String, Object>> found = module.getInstanceRow(handler, jid);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = found.get();

        for (String field : STRIP_FIELDS) {
            if (updates.get(field) != null) {
                updates.put(field, String.valueOf(updates.get(field)).strip());
            }
        }
        if (updates.get("namespace") != null) {
            updates.put("namespace", InstanceServiceModule.normNamespace(updates.get("namespace")));
        }
        if (updates.containsKey("gateway_host")) {
            updates.put("gateway_host", InstanceServiceModule.normHost(updates.get("gateway_host")).orElse(null));
        }
        if (updates.containsKey("runtime_host")) {
            updates.put("runtime_host", InstanceServiceModule.normHost(updates.get("runtime_host")).orElse(null));
        }
        if (updates.containsKey("data")) {
            updates.put("data", InstanceServiceModule.instanceDataForStore(
                    updates.get("data"), InstanceServiceModule.clusterIdentityPushPending(row)));
        }

        assertHostChangeAvailable(row, updates, "gateway_host", jid);
        assertHostChangeAvailable(row, updates, "runtime_host", jid);

        configHostProbe.requireConfigHostsReachable(
                updates.containsKey("gateway_host") ? (String) updates.get("gateway_host") : null,
                ConfigHostProbe.runtimeProbeEnabled() && updates.containsKey("runtime_host")
                        ? (String) updates.get("runtime_host") : null);

        updates.put("updated_at", Utils.utcNow());
        Object updatedBy = updates.get("updated_by");
        if (updatedBy == null || "".equals(updatedBy)) {
            updates.put("updated_by", "api");
        }
        if (handler.update(InstanceServiceModule.INSTANCE_TABLE, InstanceServiceModule.byClusterId(jid), updates)
                .isEmpty()) {
            return Optional.empty();
        }
        if (updates.containsKey("cluster_name") || updates.containsKey("namespace")) {
            module.pushClusterIdentity(handler, jid);
        }
        return get(jid);
    }

    private void assertHostChangeAvailable(Map<String, Object> row, Map<String, Object> updates, String column,
            String jid) {
        if (!updates.containsKey(column)) {
            return;
        }
        String host = (String) updates.get(column);
        if (host != null && !host.isEmpty()
                && !host.equals(InstanceServiceModule.normHost(row.get(column)).orElse(null))) {
            module.assertConfigHostAvailable(handler, host, column, jid);
        }
    }
}
