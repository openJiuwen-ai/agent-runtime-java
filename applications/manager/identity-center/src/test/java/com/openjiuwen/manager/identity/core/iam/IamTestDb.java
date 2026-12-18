/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.iam;

import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.manager.identity.models.TableInit;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Test fixture: a temporary SQLite identity database with every identity table, like the Python
 * {@code SQLiteHandler(tmp_path / "identity.db")} + {@code init_all_tables} setup.
 *
 * @since 2026-12-18
 */
final class IamTestDb {
    /** Fixed instant used by the test clock. */
    static final Instant NOW = Instant.parse("2026-01-02T03:04:05.123456Z");

    /** ISO form of {@link #NOW} as rendered by {@code iso_datetime}. */
    static final String NOW_ISO = "2026-01-02T03:04:05.123456Z";

    /** Fixed UTC clock at {@link #NOW}. */
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private IamTestDb() {
    }

    /**
     * Opens a connected SQLite handler on {@code dir/identity.db} with all identity tables created.
     *
     * @param dir temporary directory
     * @return connected handler
     */
    static DbHandler open(Path dir) {
        SQLiteHandler handler = new SQLiteHandler(dir.resolve("identity.db").toString());
        handler.initDatabase();
        handler.connect();
        new TableInit().initAllTables(handler);
        return handler;
    }

    /**
     * Inserts a raw identity_user row (no local identity), like a federated virtual user.
     *
     * @param handler DB handler
     * @param userId user id
     * @param displayName display name
     * @param createdAt creation time
     */
    static void insertUser(DbHandler handler, String userId, String displayName, OffsetDateTime createdAt) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("user_id", userId);
        row.put("display_name", displayName);
        row.put("is_admin", false);
        row.put("status", "active");
        row.put("created_at", createdAt);
        row.put("updated_at", createdAt);
        handler.create(IdentityModels.IDENTITY_USER_TABLE_DEF.tableName(), row);
    }

    /**
     * Inserts a federation connection bound to an org.
     *
     * @param handler DB handler
     * @param connectionId connection id
     * @param groupId bound org
     */
    static void insertConnection(DbHandler handler, String connectionId, String groupId) {
        OffsetDateTime now = OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("connection_id", connectionId);
        row.put("provider_type", "oidc");
        row.put("issuer", "https://issuer.test");
        row.put("group_id", groupId);
        row.put("name", "Enterprise");
        row.put("default_role", "member");
        row.put("status", "active");
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create(IdentityModels.FEDERATION_CONNECTION_TABLE_DEF.tableName(), row);
    }

    /**
     * Single-entry map.
     *
     * @param key key
     * @param value value
     * @return mutable map
     */
    static Map<String, Object> m(String key, Object value) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(key, value);
        return out;
    }
}
