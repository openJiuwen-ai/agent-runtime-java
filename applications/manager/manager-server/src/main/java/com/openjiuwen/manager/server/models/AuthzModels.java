/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.models;

import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.IndexDefinition;
import com.openjiuwen.runtime.foundation.db.TableDef;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.util.List;

/**
 * Port of manager_server/models/authz_models.py.
 *
 * Manager product authorization tables: permissions, roles, role permissions and user assignments.
 *
 * @since 2026-12-18
 */
public final class AuthzModels {
    /**
     * Table {@code authz_permission}.
     */
    public static final TableDefinition AUTHZ_PERMISSION_TABLE_DEF = new TableDefinition(
            "authz_permission",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "bigint").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("permission_id", "string").length(128).nullable(false),
                ColumnDefinition.of("name", "string").length(128).nullable(false),
                ColumnDefinition.of("description", "string").length(512).nullable(true),
                ColumnDefinition.of("resource_type", "string").length(32).nullable(false),
                ColumnDefinition.of("action", "string").length(32).nullable(false),
                ColumnDefinition.of("scope", "string").length(16).nullable(false),
                ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                ColumnDefinition.of("created_at", "datetime3").nullable(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(true),
                ColumnDefinition.of("updated_at", "datetime3").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true))),
            List.of(
                new IndexDefinition(List.of("permission_id"), true)));

    /**
     * Table {@code authz_role}.
     */
    public static final TableDefinition AUTHZ_ROLE_TABLE_DEF = new TableDefinition(
            "authz_role",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "bigint").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("role_id", "string").length(64).nullable(false),
                ColumnDefinition.of("name", "string").length(128).nullable(false),
                ColumnDefinition.of("description", "string").length(512).nullable(true),
                ColumnDefinition.of("scope", "string").length(16).nullable(false),
                ColumnDefinition.of("is_system", "boolean").nullable(false).defaultValue(false),
                ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                ColumnDefinition.of("created_at", "datetime3").nullable(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(true),
                ColumnDefinition.of("updated_at", "datetime3").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true))),
            List.of(
                new IndexDefinition(List.of("role_id"), true)));

    /**
     * Table {@code authz_role_permission} (no reserve columns).
     */
    public static final TableDefinition AUTHZ_ROLE_PERMISSION_TABLE_DEF = new TableDefinition(
            "authz_role_permission",
            List.of(
                ColumnDefinition.of("id", "bigint").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("role_id", "string").length(64).nullable(false),
                ColumnDefinition.of("permission_id", "string").length(64).nullable(false),
                ColumnDefinition.of("created_at", "datetime3").nullable(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(true),
                ColumnDefinition.of("updated_at", "datetime3").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true)),
            List.of(
                new IndexDefinition(List.of("role_id", "permission_id"), true)));

    /**
     * Table {@code authz_role_user} (no reserve columns).
     */
    public static final TableDefinition AUTHZ_ROLE_USER_TABLE_DEF = new TableDefinition(
            "authz_role_user",
            List.of(
                ColumnDefinition.of("id", "bigint").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("role_id", "string").length(64).nullable(false),
                ColumnDefinition.of("user_id", "string").length(64).nullable(false),
                ColumnDefinition.of("granted_by", "string").length(64).nullable(true),
                ColumnDefinition.of("expires_at", "datetime3").nullable(true),
                ColumnDefinition.of("created_at", "datetime3").nullable(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(true),
                ColumnDefinition.of("updated_at", "datetime3").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true)),
            List.of(
                new IndexDefinition(List.of("role_id", "user_id"), true)));

    /**
     * All authorization tables, in creation order.
     */
    public static final List<TableDefinition> AUTHZ_TABLE_DEFINITIONS = List.of(
            AUTHZ_PERMISSION_TABLE_DEF,
            AUTHZ_ROLE_TABLE_DEF,
            AUTHZ_ROLE_PERMISSION_TABLE_DEF,
            AUTHZ_ROLE_USER_TABLE_DEF);

    private AuthzModels() {
    }
}
