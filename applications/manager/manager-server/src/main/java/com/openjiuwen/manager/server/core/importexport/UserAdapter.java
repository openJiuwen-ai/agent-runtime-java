/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/import_export/standalone.py {@code UserAdapter}.
 *
 * <p>Exports identity-center user profiles to a {@code 02_Users} sheet and creates missing users on import.
 * Passwords are never exported.
 *
 * @since 2026-12-18
 */
public class UserAdapter implements ImportExportAdapter {
    private static final String RESOURCE_TYPE = "user";

    private final Standalone module;

    /**
     * Creates the adapter.
     *
     * @param module standalone module helpers
     */
    public UserAdapter(Standalone module) {
        this.module = module;
    }

    /**
     * Returns the import/export resource type key.
     *
     * @return {@code user}
     */
    @Override
    public String resourceType() {
        return RESOURCE_TYPE;
    }

    /**
     * Exports one user.
     *
     * @param context import/export context
     * @param resourceId user id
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
     * Exports several users.
     *
     * @param context import/export context
     * @param resourceIds user ids
     * @return the workbook
     */
    @Override
    public WorkbookData exportMany(ImportExportContext context, List<String> resourceIds) {
        List<Map<String, Object>> users = module.fetchUsers(context.authorization(), resourceIds);
        return new WorkbookData(RESOURCE_TYPE, Standalone.selectionId(resourceIds),
                resourceIds.size() == 1 ? "User" : "UserSelection",
                List.of(new SheetData("02_Users", Standalone.USER_HEADERS, users,
                        "Selected user profiles. Passwords are never exported; "
                                + "fill initial_password for missing local users.",
                        passwordCells(users.size()))),
                "1.0", new LinkedHashMap<>());
    }

    /**
     * Marks the {@code initial_password} cell of every user row as sensitive.
     *
     * @param count number of user rows
     * @return sensitive cell coordinates
     */
    static Set<Map.Entry<Integer, String>> passwordCells(int count) {
        Set<Map.Entry<Integer, String>> cells = new LinkedHashSet<>();
        for (int index = 0; index < count; index++) {
            cells.add(Map.entry(index, "initial_password"));
        }
        return cells;
    }

    private static List<Map<String, Object>> decode(WorkbookData workbook) {
        SheetData sheet = Cluster.sheetMap(workbook).get("02_Users");
        if (sheet == null) {
            throw new IllegalArgumentException("missing required sheet: 02_Users");
        }
        return sheet.rows();
    }

    /**
     * Validates a users workbook against the identity center.
     *
     * @param context import/export context
     * @param workbook parsed workbook
     * @return the preflight report
     */
    @Override
    public Map<String, Object> preflight(ImportExportContext context, WorkbookData workbook) {
        List<Map<String, Object>> users = decode(workbook);
        List<Map<String, Object>> actions = new ArrayList<>(Standalone.identityDuplicates("user", "user_id", users));
        actions.addAll(module.clusterPart2().identityActions(context.authorization(), users, List.of()));
        return Standalone.report(RESOURCE_TYPE, workbook.resourceId(), actions);
    }

    /**
     * Creates the missing users of a workbook after a successful preflight.
     *
     * @param context import/export context
     * @param workbook parsed workbook
     * @return the apply result
     * @throws IllegalArgumentException when the preflight reports blocking issues
     */
    @Override
    public Map<String, Object> apply(ImportExportContext context, WorkbookData workbook) {
        List<Map<String, Object>> users = decode(workbook);
        Map<String, Object> report = preflight(context, workbook);
        Standalone.requireImportable(report);
        List<Map<String, String>> created = module.applyUsers(context, users);
        return Standalone.applyResult(RESOURCE_TYPE, workbook.resourceId(), 0, created, report);
    }
}
