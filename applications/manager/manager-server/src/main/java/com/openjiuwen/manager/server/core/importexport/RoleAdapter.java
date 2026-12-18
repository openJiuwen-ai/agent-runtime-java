/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import com.openjiuwen.manager.server.infrastructure.PyStrings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of manager_server/core/import_export/standalone.py {@code RoleAdapter}.
 *
 * <p>Exports Manager roles with their permissions, assignments and the assignee profiles; on import creates the
 * missing users in the identity center and the missing roles and assignments in the Manager database.
 *
 * @since 2026-12-18
 */
public class RoleAdapter implements ImportExportAdapter {
    private static final String RESOURCE_TYPE = "role";

    private final Standalone module;

    /**
     * Creates the adapter.
     *
     * @param module standalone module helpers
     */
    public RoleAdapter(Standalone module) {
        this.module = module;
    }

    /**
     * Returns the import/export resource type key.
     *
     * @return {@code role}
     */
    @Override
    public String resourceType() {
        return RESOURCE_TYPE;
    }

    /**
     * Exports one role.
     *
     * @param context import/export context
     * @param resourceId role id
     * @return the workbook
     */
    @Override
    public WorkbookData export(ImportExportContext context, String resourceId) {
        return exportMany(context, List.of(resourceId));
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
     * Exports several roles.
     *
     * @param context import/export context
     * @param resourceIds role ids
     * @return the workbook
     */
    @Override
    public WorkbookData exportMany(ImportExportContext context, List<String> resourceIds) {
        RoleRows roleRows = module.roles().collectRolesByIds(context.handler(), resourceIds);
        Set<String> userIds = new TreeSet<>(PyStrings.CODE_POINT_ORDER);
        for (Map<String, Object> item : roleRows.assignments()) {
            String userId = Standalone.strOrEmpty(item.get("user_id"));
            if (!userId.isEmpty()) {
                userIds.add(userId);
            }
        }
        List<Map<String, Object>> users = module.fetchUsers(context.authorization(), new ArrayList<>(userIds));
        List<SheetData> sheets = new ArrayList<>();
        sheets.add(new SheetData("02_Users", Standalone.USER_HEADERS, users,
                "Referenced assignee profiles; fill initial_password only for missing local users.",
                UserAdapter.passwordCells(users.size())));
        sheets.addAll(roleRows.sheets());
        return new WorkbookData(RESOURCE_TYPE, Standalone.selectionId(resourceIds),
                resourceIds.size() == 1 ? "Role" : "RoleSelection", sheets, "1.0", new LinkedHashMap<>());
    }

    /**
     * Decoded sheets of a role workbook.
     *
     * @param users {@code 02_Users} rows
     * @param roleRows role sheets
     */
    private record Decoded(List<Map<String, Object>> users, RoleRows roleRows) {
    }

    private static Decoded decode(WorkbookData workbook) {
        Map<String, SheetData> sheets = Cluster.sheetMap(workbook);
        if (!sheets.containsKey("02_Users")) {
            throw new IllegalArgumentException("missing required sheet: 02_Users");
        }
        return new Decoded(sheets.get("02_Users").rows(), Roles.decodeRoleSheets(workbook, true));
    }

    /**
     * Validates a role workbook against the identity center and the Manager database.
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
        actions.addAll(module.clusterPart2().identityActions(context.authorization(), decoded.users(), List.of()));
        actions.addAll(module.roles().rolePreflightActions(context.handler(), decoded.users(), decoded.roleRows()));
        return Standalone.report(RESOURCE_TYPE, workbook.resourceId(), actions);
    }

    /**
     * Creates the missing users, roles and assignments after a successful preflight.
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
        List<Map<String, String>> createdIdentity = module.applyUsers(context, decoded.users());
        int[] createdRoleRows =
                module.roles().applyRoleRows(context.handler(), decoded.roleRows(), context.operatorId());
        return Standalone.applyResult(RESOURCE_TYPE, workbook.resourceId(), createdRoleRows[0] + createdRoleRows[1],
                createdIdentity, report);
    }
}
