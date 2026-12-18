/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Port of manager_server/core/import_export/roles.py ({@code RoleRows} dataclass).
 *
 * <p>Role definitions, role-permission bindings and role-user assignments carried by a workbook. Lists are kept
 * mutable (as in Python) so adapters can extend them.
 *
 * @param roles rows of sheet {@code 40_Roles}
 * @param permissions rows of sheet {@code 41_RolePermissions}
 * @param assignments rows of sheet {@code 42_RoleAssignments}
 * @param present whether the role sheets exist in the workbook
 * @since 2026-12-18
 */
public record RoleRows(
        List<Map<String, Object>> roles,
        List<Map<String, Object>> permissions,
        List<Map<String, Object>> assignments,
        boolean present) {

    /**
     * Creates role rows that are present in the workbook.
     *
     * @param roles role definitions
     * @param permissions permission bindings
     * @param assignments user-role assignments
     */
    public RoleRows(
            List<Map<String, Object>> roles,
            List<Map<String, Object>> permissions,
            List<Map<String, Object>> assignments) {
        this(roles, permissions, assignments, true);
    }

    /**
     * Builds the three role sheets in export order.
     *
     * @return sheets {@code 40_Roles}, {@code 41_RolePermissions}, {@code 42_RoleAssignments}
     */
    public List<SheetData> sheets() {
        return List.of(
                new SheetData(
                        "40_Roles",
                        Roles.ROLE_HEADERS,
                        roles,
                        "Role definitions referenced by the exported user-role assignments.",
                        new HashSet<>()),
                new SheetData(
                        "41_RolePermissions",
                        Roles.ROLE_PERMISSION_HEADERS,
                        permissions,
                        "Permission bindings for exported roles; permission definitions are target-owned.",
                        new HashSet<>()),
                new SheetData(
                        "42_RoleAssignments",
                        Roles.ROLE_ASSIGNMENT_HEADERS,
                        assignments,
                        "Exported user-role assignments, including assignment expiration.",
                        new HashSet<>()));
    }
}
