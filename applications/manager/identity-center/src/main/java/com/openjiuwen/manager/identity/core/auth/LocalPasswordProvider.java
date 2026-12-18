/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.auth;

import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of identity_center/core/auth/providers.py {@code LocalPasswordProvider}.
 *
 * <p>Local password authentication: looks up the identity by
 * {@code (provider='local', external_subject=username)} and verifies the password hash.
 *
 * @since 2026-12-18
 */
public class LocalPasswordProvider implements AuthProvider {
    /** Provider name. */
    public static final String NAME = "local";

    private static final String AUTH_IDENTITY_TABLE = IdentityModels.AUTH_IDENTITY_TABLE_DEF.tableName();

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Optional<String> authenticate(DbHandler handler, String username, String password) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("provider", NAME);
        filters.put("external_subject", username);
        List<Map<String, Object>> rows = handler.listRecords(AUTH_IDENTITY_TABLE, filters, 1, 0);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = rows.get(0);
        Object credential = row.get("credential");
        if (!Password.verifyPassword(password, credential == null ? null : credential.toString())) {
            return Optional.empty();
        }
        Object userId = row.get("user_id");
        String text = userId == null ? "" : userId.toString();
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }
}
