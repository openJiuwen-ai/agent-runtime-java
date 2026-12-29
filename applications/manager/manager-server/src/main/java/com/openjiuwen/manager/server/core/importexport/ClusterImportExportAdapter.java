/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import com.openjiuwen.manager.server.core.template.PushTemplateToGateway;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of manager_server/core/import_export/cluster.py.
 *
 * <p>{@code ClusterImportExportAdapter}: exports one cluster (instance) with its referenced templates,
 * identities and roles into a workbook, preflights a workbook against the target, and applies it by creating
 * only missing objects. Registered in the {@link AdapterRegistry} under resource type {@code cluster}
 * (Python registers it at import time with {@code adapter_registry.register(...)}).
 */
@Component
public class ClusterImportExportAdapter implements ImportExportAdapter {

    /** Resource type key of this adapter. */
    public static final String RESOURCE_TYPE = "cluster";

    private static final Logger LOG = LoggerFactory.getLogger(ClusterImportExportAdapter.class);

    private final Cluster cluster;
    private final ClusterPart2 part2;
    private final Roles roles;
    private final PushTemplateToGateway pushTemplateToGateway;
    private final AdapterRegistry adapterRegistry;

    /**
     * Creates the adapter.
     *
     * @param cluster first half of the cluster module (row collection, sheet builders, identity client)
     * @param part2 second half of the cluster module (decoding, preflight checks)
     * @param roles role sheet import/export helpers
     * @param pushTemplateToGateway gateway template-ref index rebuilder
     * @param adapterRegistry shared adapter registry
     */
    public ClusterImportExportAdapter(
            Cluster cluster,
            ClusterPart2 part2,
            Roles roles,
            PushTemplateToGateway pushTemplateToGateway,
            AdapterRegistry adapterRegistry) {
        this.cluster = cluster;
        this.part2 = part2;
        this.roles = roles;
        this.pushTemplateToGateway = pushTemplateToGateway;
        this.adapterRegistry = adapterRegistry;
    }

    /**
     * Registers this adapter (Python: module-level {@code adapter_registry.register(ClusterImportExportAdapter())}).
     */
    @PostConstruct
    public void register() {
        adapterRegistry.register(this);
    }

    /**
     * Returns the resource type handled by this adapter.
     *
     * @return {@code cluster}
     */
    @Override
    public String resourceType() {
        return RESOURCE_TYPE;
    }

    /**
     * Exports a cluster with its directly referenced configuration, identities and roles.
     *
     * @param context import/export context
     * @param resourceId cluster id
     * @return workbook data
     * @throws IllegalArgumentException when an organization member disappears during the export
     */
    @Override
    public WorkbookData export(ImportExportContext context, String resourceId) {
        Map<String, List<Map<String, Object>>> rows = Cluster.collectRows(context.handler(), resourceId);
        List<Set<String>> subjects = Cluster.referencedSubjectIds(rows);
        Set<String> users = new HashSet<>(subjects.get(0));
        Set<String> groups = subjects.get(1);
        RoleRows roleRows = roles.collectRolesForUsers(context.handler(), new HashSet<>(users));
        List<Map<String, Object>> orgRows = new ArrayList<>();
        List<Map<String, Object>> memberRows = new ArrayList<>();
        for (String groupId : new TreeSet<>(groups)) {
            String orgPath = "/v1/orgs/" + ClusterPart2.quote(groupId);
            Optional<Map<String, Object>> org =
                    cluster.identityRequest("GET", orgPath, context.authorization(), null);
            if (org.isEmpty()) {
                continue;
            }
            Map<String, Object> orgRow = new LinkedHashMap<>();
            orgRow.put("group_id", groupId);
            orgRow.put("display_name", orElse(org.get().get("display_name"), groupId));
            orgRow.put("status", orElse(org.get().get("status"), "active"));
            orgRows.add(orgRow);
            Optional<Map<String, Object>> response =
                    cluster.identityRequest("GET", orgPath + "/members", context.authorization(), null);
            Set<String> memberIds = new TreeSet<>();
            Object members = response.map(value -> value.get("users")).orElse(null);
            if (members instanceof List<?> list) {
                for (Object member : list) {
                    if (member instanceof Map<?, ?> item && ClusterPart2.truthy(item.get("user_id"))) {
                        memberIds.add(ClusterPart2.pyStr(item.get("user_id")));
                    }
                }
            }
            users.addAll(memberIds);
            for (String userId : memberIds) {
                Map<String, Object> memberRow = new LinkedHashMap<>();
                memberRow.put("group_id", groupId);
                memberRow.put("user_id", userId);
                memberRows.add(memberRow);
            }
        }

        List<Map<String, Object>> userRows = new ArrayList<>();
        for (String userId : new TreeSet<>(users)) {
            Optional<Map<String, Object>> user = cluster.identityRequest(
                    "GET", "/v1/users/" + ClusterPart2.quote(userId), context.authorization(), null);
            if (user.isPresent() && !user.get().isEmpty()) {
                Map<String, Object> userRow = new LinkedHashMap<>();
                userRow.put("user_id", userId);
                userRow.put("username", orElse(user.get().get("username"), userId));
                userRow.put("identity_provider", orElse(user.get().get("identity_provider"), "federated"));
                userRow.put("display_name", orElse(user.get().get("display_name"), userId));
                userRow.put("status", orElse(user.get().get("status"), "active"));
                userRow.put("initial_password", "");
                userRows.add(userRow);
            }
        }
        Set<Object> foundUserIds = new HashSet<>();
        for (Map<String, Object> row : userRows) {
            foundUserIds.add(row.get("user_id"));
        }
        for (Map<String, Object> row : memberRows) {
            if (!foundUserIds.contains(row.get("user_id"))) {
                throw new IllegalArgumentException("organization member disappeared during export; retry the export");
            }
        }

        List<Map<String, Object>> extras = new ArrayList<>();
        List<SheetData> sheets = new ArrayList<>();
        for (TableSpec spec : Cluster.TABLE_SPECS) {
            sheets.add(Cluster.tableSheet(spec, rows.getOrDefault(spec.table(), List.of()), extras));
        }
        sheets.addAll(Cluster.specialSheets(rows));
        sheets.add(Cluster.settingsSheet(rows));
        Set<Map.Entry<Integer, String>> passwordCells = new LinkedHashSet<>();
        for (int index = 0; index < userRows.size(); index++) {
            passwordCells.add(Map.entry(index, "initial_password"));
        }
        sheets.add(new SheetData(
                "02_Users",
                List.of("user_id", "username", "identity_provider", "display_name", "status", "initial_password"),
                userRows,
                Cluster.SHEET_NOTES.get("02_Users"),
                passwordCells));
        sheets.add(new SheetData(
                "03_Organizations",
                List.of("group_id", "display_name", "status"),
                orgRows,
                Cluster.SHEET_NOTES.get("03_Organizations"),
                new LinkedHashSet<>()));
        sheets.add(new SheetData(
                "22_OrganizationMembers",
                List.of("group_id", "user_id"),
                memberRows,
                Cluster.SHEET_NOTES.get("22_OrganizationMembers"),
                new LinkedHashSet<>()));
        sheets.addAll(roleRows.sheets());
        Set<Map.Entry<Integer, String>> extraCells = new LinkedHashSet<>();
        for (int index = 0; index < extras.size(); index++) {
            if (Workbook.SENSITIVE_REDACTED.equals(extras.get(index).get("value"))) {
                extraCells.add(Map.entry(index, "value"));
            }
        }
        sheets.add(new SheetData(
                "90_ExtraFields",
                List.of("object_type", "object_id", "field_path", "value_type", "value"),
                extras,
                Cluster.SHEET_NOTES.get("90_ExtraFields"),
                extraCells));
        Map<String, Integer> order = new HashMap<>();
        for (int index = 0; index < Cluster.SHEET_ORDER.size(); index++) {
            order.put(Cluster.SHEET_ORDER.get(index), index);
        }
        for (SheetData sheet : sheets) {
            if (!order.containsKey(sheet.name())) {
                throw new IllegalStateException("sheet missing from the sheet order: " + sheet.name());
            }
        }
        sheets.sort((left, right) -> Integer.compare(order.get(left.name()), order.get(right.name())));
        Map<String, Object> instance = rows.get("instance_info").get(0);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("exported_at", ClusterPart2.isoformat(ClusterPart2.utcNow()));
        return new WorkbookData(
                RESOURCE_TYPE,
                resourceId,
                orElse(instance.get("cluster_name"), resourceId),
                sheets,
                "1.0",
                metadata);
    }

    /**
     * Checks a workbook against the target without changing anything.
     *
     * @param context import/export context
     * @param workbook parsed workbook
     * @return preflight report ({@code can_import}, {@code summary}, {@code actions})
     */
    @Override
    public Map<String, Object> preflight(ImportExportContext context, WorkbookData workbook) {
        ClusterPart2.DecodedWorkbook decoded = ClusterPart2.decodeWorkbook(workbook);
        Map<String, List<Map<String, Object>>> rows = decoded.rows();
        List<Map<String, Object>> users = decoded.users();
        List<Map<String, Object>> organizations = decoded.organizations();
        RoleRows roleRows = Roles.decodeRoleSheets(workbook, false);
        ClusterPart2.organizationMembers(workbook, users, organizations);
        List<Map<String, Object>> actions = ClusterPart2.structuralActions(workbook, rows, users, organizations);
        actions.addAll(ClusterPart2.validateImportRows(rows));
        actions.addAll(part2.identityActions(context.authorization(), users, organizations));
        actions.addAll(part2.identityDependencyActions(context.authorization(), rows, users, organizations));
        actions.addAll(part2.managerActions(context.handler(), rows));
        actions.addAll(part2.instanceHostActions(context.handler(), rows));
        actions.addAll(part2.dependencyActions(context.handler(), rows));
        actions.addAll(part2.runtimeConfigActions(context.handler(), rows));
        actions.addAll(part2.a2aSemanticActions(context.handler(), rows));
        actions.addAll(roles.rolePreflightActions(context.handler(), users, roleRows));
        return ClusterPart2.report(actions, workbook.resourceId());
    }

    /**
     * Applies a workbook: creates missing identities, roles and manager rows, then rebuilds the gateway
     * template-ref index of the imported clusters.
     *
     * @param context import/export context
     * @param workbook parsed workbook
     * @return apply result
     * @throws IllegalArgumentException when the preflight reports blocking issues
     */
    @Override
    public Map<String, Object> apply(ImportExportContext context, WorkbookData workbook) {
        ClusterPart2.DecodedWorkbook decoded = ClusterPart2.decodeWorkbook(workbook);
        Map<String, List<Map<String, Object>>> rows = decoded.rows();
        List<Map<String, Object>> users = decoded.users();
        List<Map<String, Object>> organizations = decoded.organizations();
        RoleRows roleRows = Roles.decodeRoleSheets(workbook, false);
        Map<String, Object> report = preflight(context, workbook);
        if (!Boolean.TRUE.equals(report.get("can_import"))) {
            throw new IllegalArgumentException("workbook has blocking preflight issues");
        }
        ClusterPart2.validateImportRows(rows);
        Map<String, List<String>> members = ClusterPart2.organizationMembers(workbook, users, organizations);
        List<Map<String, String>> createdIdentity = new ArrayList<>();
        List<Map<String, Object>> newOrgs = createMissingOrganizations(context, organizations, createdIdentity);
        createMissingUsers(context, users, createdIdentity);
        for (Map<String, Object> org : newOrgs) {
            String groupId = ClusterPart2.pyStr(org.get("group_id")).strip();
            String orgPath = "/v1/orgs/" + ClusterPart2.quote(groupId);
            if (members.containsKey(groupId)) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("user_ids", members.get(groupId));
                cluster.identityRequest("POST", orgPath + "/members", context.authorization(), body);
            }
            String status = orElse(org.get("status"), "active");
            if (!"active".equals(status)) {
                cluster.identityRequest("PATCH", orgPath, context.authorization(), Map.of("status", status));
            }
        }

        int[] roleCounts = roles.applyRoleRows(context.handler(), roleRows, context.operatorId());
        int createdRoles = roleCounts[0];
        int createdAssignments = roleCounts[1];

        DbHandler handler = context.handler();
        List<Map.Entry<String, Map<String, Object>>> createRows = new ArrayList<>();
        for (String table : Cluster.IMPORT_ORDER) {
            TableDefinition tableDef = Cluster.DEF_BY_TABLE.get(table);
            if (tableDef == null) {
                continue;
            }
            for (Map<String, Object> row : rows.getOrDefault(table, List.of())) {
                if (handler.get(table, ClusterPart2.uniqueFilters(table, row)).isEmpty()) {
                    createRows.add(Map.entry(table, ClusterPart2.prepareInsert(tableDef, row)));
                }
            }
        }

        boolean hasChanges = !createRows.isEmpty();
        // The normal health probe syncs the complete configuration when an instance comes online.
        // Mark existing instances pending as well if the import added configuration.
        Map<String, Object> pendingStatus = new LinkedHashMap<>();
        pendingStatus.put("gateway_status", "pending");
        pendingStatus.put("runtime_status", "pending");
        if (handler instanceof SQLAlchemyHandler sqlHandler) {
            sqlHandler.inTransaction(status -> writeRows(sqlHandler, createRows, hasChanges, pendingStatus,
                    workbook.resourceId()));
        } else {
            writeRows(handler, createRows, hasChanges, pendingStatus, workbook.resourceId());
        }

        Set<String> clusterIds = new LinkedHashSet<>();
        for (Map<String, Object> row : rows.getOrDefault("instance_info", List.of())) {
            clusterIds.add(ClusterPart2.orEmpty(row.get("cluster_id")));
        }
        Set<String> pendingSync = hasChanges ? new TreeSet<>(clusterIds) : new TreeSet<>();
        for (String clusterId : clusterIds) {
            try {
                pushTemplateToGateway.rebuildJidTemplateRefForGateway(handler, clusterId);
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception": sync errors are reported for retry, not fatal.
                LOG.debug("[import] rebuild of jid template ref failed for cluster {}; marked pending sync",
                        clusterId, exc);
                pendingSync.add(clusterId);
            }
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) report.get("summary");
        Object reused = summary.get("reuse");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("resource_type", RESOURCE_TYPE);
        result.put("resource_id", workbook.resourceId());
        result.put("created_manager_objects", createRows.size() + createdRoles + createdAssignments);
        result.put("created_identity_objects", createdIdentity);
        result.put("reused_objects", reused == null ? 0 : reused);
        result.put("pending_sync", new ArrayList<>(pendingSync));
        return result;
    }

    private List<Map<String, Object>> createMissingOrganizations(
            ImportExportContext context, List<Map<String, Object>> organizations,
            List<Map<String, String>> createdIdentity) {
        List<Map<String, Object>> newOrgs = new ArrayList<>();
        for (Map<String, Object> org : organizations) {
            String groupId = ClusterPart2.orEmpty(org.get("group_id")).strip();
            Optional<Map<String, Object>> existing = cluster.identityRequest(
                    "GET", "/v1/orgs/" + ClusterPart2.quote(groupId), context.authorization(), null);
            if (existing.isEmpty()) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("group_id", groupId);
                body.put("display_name", orElse(org.get("display_name"), groupId));
                cluster.identityRequest("POST", "/v1/orgs/", context.authorization(), body);
                newOrgs.add(org);
                createdIdentity.add(identityObject("organization", groupId));
            }
        }
        return newOrgs;
    }

    private void createMissingUsers(
            ImportExportContext context, List<Map<String, Object>> users, List<Map<String, String>> createdIdentity) {
        for (Map<String, Object> user : users) {
            String userId = ClusterPart2.orEmpty(user.get("user_id")).strip();
            String userPath = "/v1/users/" + ClusterPart2.quote(userId);
            Optional<Map<String, Object>> existing =
                    cluster.identityRequest("GET", userPath, context.authorization(), null);
            if (existing.isEmpty()) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("user_id", userId);
                body.put("username", orElse(user.get("username"), userId));
                body.put("display_name", orElse(user.get("display_name"), userId));
                body.put("is_admin", false);
                body.put("password", ClusterPart2.orEmpty(user.get("initial_password")));
                cluster.identityRequest("POST", "/v1/users/", context.authorization(), body);
                String status = orElse(user.get("status"), "active");
                if (!"active".equals(status)) {
                    cluster.identityRequest("PATCH", userPath, context.authorization(), Map.of("status", status));
                }
                createdIdentity.add(identityObject("user", userId));
            }
        }
    }

    private static int writeRows(
            DbHandler handler,
            List<Map.Entry<String, Map<String, Object>>> createRows,
            boolean hasChanges,
            Map<String, Object> pendingStatus,
            String resourceId) {
        for (Map.Entry<String, Map<String, Object>> entry : createRows) {
            handler.create(entry.getKey(), entry.getValue());
        }
        if (hasChanges) {
            handler.update("instance_info", Map.of("cluster_id", resourceId), pendingStatus);
        }
        return createRows.size();
    }

    private static Map<String, String> identityObject(String objectType, String objectId) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("object_type", objectType);
        out.put("object_id", objectId);
        return out;
    }

    private static String orElse(Object value, String fallback) {
        return ClusterPart2.truthy(value) ? ClusterPart2.pyStr(value) : fallback;
    }
}
