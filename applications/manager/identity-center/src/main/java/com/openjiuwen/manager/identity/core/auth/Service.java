/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.auth;

import com.openjiuwen.manager.identity.infrastructure.Settings;
import com.openjiuwen.manager.identity.infrastructure.Utils;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Port of identity_center/core/auth/service.py (module-level functions: {@code public_user} and seeding).
 *
 * <p>Idempotent bootstrap seeding of the "no organization" reserved row plus the bootstrap admin (and optionally
 * {@code user1}). No business or demo data is seeded.
 *
 * @since 2026-12-18
 */
@Component
public class Service {
    private static final Logger LOG = LoggerFactory.getLogger(Service.class);

    /** Display name of the reserved "no organization" row; the literal is "No organization" in Chinese. */
    static final String NO_ORG_DISPLAY_NAME = "\u65e0\u7ec4\u7ec7";

    private static final String IDENTITY_USER = IdentityModels.IDENTITY_USER_TABLE_DEF.tableName();
    private static final String AUTH_IDENTITY = IdentityModels.AUTH_IDENTITY_TABLE_DEF.tableName();
    private static final String IDENTITY_ORG = IdentityModels.IDENTITY_ORG_TABLE_DEF.tableName();

    private final Settings settings;
    private final Clock clock;

    /**
     * Creates the bean.
     *
     * @param settings identity settings
     * @param clockProvider optional clock bean; defaults to {@link Clock#systemUTC()}
     */
    @Autowired
    public Service(Settings settings, ObjectProvider<Clock> clockProvider) {
        this(settings, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    /**
     * Creates the bean with an explicit clock (tests).
     *
     * @param settings identity settings
     * @param clock clock for {@code created_at}/{@code updated_at}
     */
    public Service(Settings settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
    }

    /**
     * Public view of a user row.
     *
     * @param row {@code identity_user} row
     * @return {@code user_id}, {@code display_name}, {@code is_admin}, {@code status}
     */
    public static Map<String, Object> publicUser(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user_id", row.get("user_id"));
        out.put("display_name", row.get("display_name"));
        out.put("is_admin", truthy(row.get("is_admin")));
        out.put("status", row.get("status"));
        return out;
    }

    /**
     * Python truthiness for column values ({@code bool(x)}).
     *
     * @param value value
     * @return truthiness
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0d;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof java.util.Collection) {
            return !((java.util.Collection<?>) value).isEmpty();
        }
        return true;
    }

    /**
     * Idempotent seeding: the "no organization" reserved row plus the bootstrap admin (optionally user1).
     *
     * @param handler identity database handler
     * @throws IllegalStateException when a user must be seeded but its password setting is empty
     */
    public void seedDefaults(DbHandler handler) {
        ensureOrg(handler, IdentityModels.NO_ORG_GROUP_ID, NO_ORG_DISPLAY_NAME);
        if (settings.seedAdmin()) {
            ensureLocalUser(handler, new SeedUser("admin", "Administrator", true, "admin"),
                    settings.adminPassword());
        }
        if (settings.seedUser1()) {
            ensureLocalUser(handler, new SeedUser("user1", "User One", false, "user1"),
                    settings.user1Password());
        }
    }

    private OffsetDateTime utcNow() {
        return Utils.utcNow(clock);
    }

    private void ensureOrg(DbHandler handler, String groupId, String displayName) {
        if (handler.get(IDENTITY_ORG, Map.of("group_id", groupId)).isPresent()) {
            return;
        }
        OffsetDateTime now = utcNow();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("group_id", groupId);
        row.put("display_name", displayName);
        row.put("status", "active");
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create(IDENTITY_ORG, row);
    }

    private void ensureLocalUser(DbHandler handler, SeedUser user, String password) {
        if (handler.get(IDENTITY_USER, Map.of("user_id", user.userId())).isPresent()) {
            return;
        }
        if (password == null || password.isEmpty()) {
            throw new IllegalStateException("Set IDENTITY_" + user.userId().toUpperCase(Locale.ROOT)
                    + "_PASSWORD before seeding " + user.userId());
        }
        OffsetDateTime now = utcNow();
        Map<String, Object> userRow = new LinkedHashMap<>();
        userRow.put("user_id", user.userId());
        userRow.put("display_name", user.displayName());
        userRow.put("is_admin", user.isAdmin());
        userRow.put("status", "active");
        userRow.put("created_at", now);
        userRow.put("updated_at", now);
        handler.create(IDENTITY_USER, userRow);
        Map<String, Object> identityRow = new LinkedHashMap<>();
        identityRow.put("user_id", user.userId());
        identityRow.put("provider", LocalPasswordProvider.NAME);
        identityRow.put("external_subject", user.username());
        identityRow.put("credential", Password.hashPassword(password));
        identityRow.put("created_at", now);
        identityRow.put("updated_at", now);
        handler.create(AUTH_IDENTITY, identityRow);
        LOG.info("[auth] seeded user user_id={} is_admin={}", user.userId(), user.isAdmin());
    }

    /** Keyword arguments of Python {@code _ensure_local_user} except the password. */
    private record SeedUser(String userId, String displayName, boolean isAdmin, String username) {
    }
}
