/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import com.openjiuwen.manager.server.infrastructure.PyStrings;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of manager_server/core/import_export/standalone.py {@code OrganizationAdapter}.
 *
 * <p>Exports identity-center organizations with their member profiles and memberships, and creates missing
 * organizations (plus the members they need) on import.
 *
 * @since 2026-12-18
 */
public class OrganizationAdapter implements ImportExportAdapter {
    private static final String RESOURCE_TYPE = "organization";

    private final Standalone module;

    /**
     * Creates the adapter.
     *
     * @param module standalone module helpers
     */
    public OrganizationAdapter(Standalone module) {
        this.module = module;
    }

    /**
     * Returns the import/export resource type key.
     *
     * @return {@code organization}
     */
    @Override
    public String resourceType() {
        return RESOURCE_TYPE;
    }

    /**
     * Exports one organization.
     *
     * @param context import/export context
     * @param resourceId group id
     * @return the workbook
     */
    @Override
    public WorkbookData export(ImportExportContext context, String resourceId) {
        return exportMany(context, List.of(resourceId));
    }

    private Optional<Map<String, Object>> getOrg(ImportExportContext context, String groupId) {
        return module.cluster().identityRequest("GET", "/v1/orgs/" + Standalone.quote(groupId),
                context.authorization());
    }

    /**
     * Declares that this adapter exports several resources into one workbook.
     *
     * @return {@code true}
     */
    @Override
    public boolean supportsExportMany() {
        return true;
    }

    /**
     * Exports several organizations.
     *
     * @param context import/export context
     * @param resourceIds group ids
     * @return the workbook
     * @throws NoSuchElementException when an organization does not exist
     */
    @Override
    public WorkbookData exportMany(ImportExportContext context, List<String> resourceIds) {
        List<Map<String, Object>> orgs = new ArrayList<>();
        List<Map<String, Object>> memberships = new ArrayList<>();
        Set<String> memberUserIds = new TreeSet<>(PyStrings.CODE_POINT_ORDER);
        for (String groupId : resourceIds) {
            Optional<Map<String, Object>> org = getOrg(context, groupId);
            if (org.isEmpty()) {
                throw new NoSuchElementException("organization not found: " + groupId);
            }
            Map<String, Object> orgRow = new LinkedHashMap<>();
            orgRow.put("group_id", groupId);
            orgRow.put("display_name",
                    Standalone.truthy(org.get().get("display_name")) ? org.get().get("display_name") : groupId);
            orgRow.put("status", Standalone.truthy(org.get().get("status")) ? org.get().get("status") : "active");
            orgs.add(orgRow);
            Map<String, Object> response = module.cluster()
                    .identityRequest("GET", "/v1/orgs/" + Standalone.quote(groupId) + "/members",
                            context.authorization())
                    .orElseGet(Map::of);
            for (Object member : Standalone.listOrEmpty(response.get("users"))) {
                Object rawId = member instanceof Map<?, ?> memberMap ? memberMap.get("user_id") : null;
                String userId = Standalone.strOrEmpty(rawId).strip();
                if (userId.isEmpty()) {
                    continue;
                }
                memberUserIds.add(userId);
                Map<String, Object> membership = new LinkedHashMap<>();
                membership.put("group_id", groupId);
                membership.put("user_id", userId);
                memberships.add(membership);
            }
        }
        // The organization-members endpoint intentionally returns a compact user view without the
        // authentication provider. Resolve every member through the user detail endpoint so local users remain
        // creatable after migration instead of being incorrectly exported as federated users.
        List<Map<String, Object>> users = module.fetchUsers(context.authorization(), new ArrayList<>(memberUserIds));
        return new WorkbookData(RESOURCE_TYPE, Standalone.selectionId(resourceIds),
                resourceIds.size() == 1 ? "Organization" : "OrganizationSelection",
                List.of(
                        new SheetData("02_Users", Standalone.USER_HEADERS, users,
                                "Referenced member profiles; fill initial_password only for missing local users.",
                                UserAdapter.passwordCells(users.size())),
                        new SheetData("03_Organizations", Standalone.ORG_HEADERS, orgs),
                        new SheetData("22_OrganizationMembers", List.of("group_id", "user_id"), memberships)),
                "1.0", new LinkedHashMap<>());
    }

    /**
     * Decoded sheets of an organization workbook.
     *
     * @param users {@code 02_Users} rows
     * @param orgs {@code 03_Organizations} rows
     * @param memberships {@code 22_OrganizationMembers} rows
     */
    private record Decoded(List<Map<String, Object>> users, List<Map<String, Object>> orgs,
            List<Map<String, Object>> memberships) {
    }

    private static Decoded decode(WorkbookData workbook) {
        Map<String, SheetData> sheets = Cluster.sheetMap(workbook);
        for (String required : List.of("02_Users", "03_Organizations", "22_OrganizationMembers")) {
            if (!sheets.containsKey(required)) {
                throw new IllegalArgumentException("missing required sheet: " + required);
            }
        }
        return new Decoded(sheets.get("02_Users").rows(), sheets.get("03_Organizations").rows(),
                sheets.get("22_OrganizationMembers").rows());
    }

    /**
     * Validates an organization workbook against the identity center.
     *
     * @param context import/export context
     * @param workbook parsed workbook
     * @return the preflight report
     */
    @Override
    public Map<String, Object> preflight(ImportExportContext context, WorkbookData workbook) {
        Decoded decoded = decode(workbook);
        List<Map<String, Object>> actions =
                new ArrayList<>(Standalone.identityDuplicates("user", "user_id", decoded.users()));
        actions.addAll(Standalone.identityDuplicates("organization", "group_id", decoded.orgs()));
        actions.addAll(module.clusterPart2().identityActions(context.authorization(), List.of(), decoded.orgs()));
        Set<String> userIds = new HashSet<>();
        for (Map<String, Object> row : decoded.users()) {
            userIds.add(Standalone.strOrEmpty(row.get("user_id")));
        }
        Set<String> orgIds = new LinkedHashSet<>();
        for (Map<String, Object> row : decoded.orgs()) {
            orgIds.add(Standalone.strOrEmpty(row.get("group_id")));
        }
        Set<String> missingOrgIds = new HashSet<>();
        for (String groupId : orgIds) {
            if (getOrg(context, groupId).isEmpty()) {
                missingOrgIds.add(groupId);
            }
        }
        List<Map<String, Object>> requiredUsers = requiredUsers(decoded, missingOrgIds);
        actions.addAll(module.clusterPart2().identityActions(context.authorization(), requiredUsers, List.of()));
        Set<List<String>> seen = new HashSet<>();
        for (Map<String, Object> row : decoded.memberships()) {
            List<String> key = List.of(Standalone.strOrEmpty(row.get("group_id")),
                    Standalone.strOrEmpty(row.get("user_id")));
            String detail = "";
            if (seen.contains(key)) {
                detail = "duplicate organization membership";
            } else if (!orgIds.contains(key.get(0)) || !userIds.contains(key.get(1))) {
                detail = "membership references a user or organization absent from the workbook";
            }
            if (!detail.isEmpty()) {
                Map<String, Object> action = new LinkedHashMap<>();
                action.put("scope", "workbook");
                action.put("object_type", "organization_member");
                action.put("object_id", String.join("|", key));
                action.put("action", "conflict");
                action.put("detail", detail);
                actions.add(action);
            }
            seen.add(key);
        }
        return Standalone.report(RESOURCE_TYPE, workbook.resourceId(), actions);
    }

    private static List<Map<String, Object>> requiredUsers(Decoded decoded, Set<String> orgIds) {
        Set<String> requiredUserIds = new HashSet<>();
        for (Map<String, Object> row : decoded.memberships()) {
            if (orgIds.contains(Standalone.strOrEmpty(row.get("group_id")))) {
                requiredUserIds.add(Standalone.strOrEmpty(row.get("user_id")));
            }
        }
        List<Map<String, Object>> required = new ArrayList<>();
        for (Map<String, Object> row : decoded.users()) {
            if (requiredUserIds.contains(Standalone.strOrEmpty(row.get("user_id")))) {
                required.add(row);
            }
        }
        return required;
    }

    /**
     * Creates the missing organizations, the users their memberships need, and the memberships of the new
     * organizations, after a successful preflight.
     *
     * @param context import/export context
     * @param workbook parsed workbook
     * @return the apply result
     * @throws IllegalArgumentException when the preflight reports blocking issues
     */
    @Override
    public Map<String, Object> apply(ImportExportContext context, WorkbookData workbook) {
        Decoded decoded = decode(workbook);
        Map<String, Object> report = preflight(context, workbook);
        Standalone.requireImportable(report);
        List<Map<String, String>> created = new ArrayList<>();
        Set<String> newOrgIds = new HashSet<>();
        for (Map<String, Object> org : decoded.orgs()) {
            String groupId = Standalone.strOrEmpty(org.get("group_id"));
            if (getOrg(context, groupId).isPresent()) {
                continue;
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("group_id", groupId);
            body.put("display_name", Standalone.truthy(org.get("display_name"))
                    ? Standalone.pyStr(org.get("display_name")) : groupId);
            module.cluster().identityRequest("POST", "/v1/orgs/", context.authorization(), body);
            String status = Standalone.truthy(org.get("status")) ? Standalone.pyStr(org.get("status")) : "active";
            if (!"active".equals(status)) {
                Map<String, Object> patch = new LinkedHashMap<>();
                patch.put("status", status);
                module.cluster().identityRequest("PATCH", "/v1/orgs/" + Standalone.quote(groupId),
                        context.authorization(), patch);
            }
            newOrgIds.add(groupId);
            created.add(Standalone.createdObject("organization", groupId));
        }
        created.addAll(module.applyUsers(context, requiredUsers(decoded, newOrgIds)));
        Map<String, List<String>> membersByOrg = new LinkedHashMap<>();
        for (Map<String, Object> row : decoded.memberships()) {
            String groupId = Standalone.strOrEmpty(row.get("group_id"));
            if (newOrgIds.contains(groupId)) {
                membersByOrg.computeIfAbsent(groupId, key -> new ArrayList<>())
                        .add(Standalone.strOrEmpty(row.get("user_id")));
            }
        }
        for (Map.Entry<String, List<String>> entry : membersByOrg.entrySet()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("user_ids", entry.getValue());
            module.cluster().identityRequest("POST", "/v1/orgs/" + Standalone.quote(entry.getKey()) + "/members",
                    context.authorization(), body);
        }
        return Standalone.applyResult(RESOURCE_TYPE, workbook.resourceId(), 0, created, report);
    }
}
