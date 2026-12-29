/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceresource;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/instance_resource/instance_service_resource_service.py.
 *
 * <p>Module-level constants and functions of the module (business logic of the instance service resource grants
 * {@code instance_service_resource}, where granting is instantiation). The class
 * {@link InstanceServiceResourceService} of the same module holds the stateful service.
 *
 * @since 2026-12-18
 */
public final class InstanceServiceResourceServiceModule {
    /** Table name of {@code instance_service_resource} (Python {@code _GRANT}). */
    static final String GRANT = InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF.tableName();

    /** Table name of {@code service_config_template} (Python {@code _SVC_TPL}). */
    static final String SVC_TPL = TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF.tableName();

    /** Upper bound of rows read in one listing (Python {@code _CAP}). */
    static final int CAP = 100_000;

    /** Sort fields accepted for the grant listing (Python {@code _ALLOWED_GRANT_SORT_FIELDS}). */
    static final Set<String> ALLOWED_GRANT_SORT_FIELDS = Set.of(
            "resource_id",
            "resource_name",
            "priority",
            "granted_by",
            "expires_at",
            "enabled",
            "updated_at",
            "ref_template_id");

    /** Default order of the grant listing: priority asc, then id asc (Python {@code _DEFAULT_GRANT_ORDER_BY}). */
    static final List<Map.Entry<String, Boolean>> DEFAULT_GRANT_ORDER_BY = List.of(
            new AbstractMap.SimpleImmutableEntry<>("priority", Boolean.FALSE),
            new AbstractMap.SimpleImmutableEntry<>("id", Boolean.FALSE));

    private InstanceServiceResourceServiceModule() {
    }

    /**
     * Python {@code _g(row, key, default)}: attribute lookup on an ORM row. A column that exists but holds
     * {@code None} yields {@code null}; only a missing column yields the default.
     *
     * @param row DB row
     * @param key column name
     * @param defaultValue value when the column is missing
     * @return the value
     */
    static Object g(Map<String, ?> row, String key, Object defaultValue) {
        if (row == null || !row.containsKey(key)) {
            return defaultValue;
        }
        return row.get(key);
    }

    /**
     * Python {@code _g(row, key)} with a {@code None} default.
     *
     * @param row DB row
     * @param key column name
     * @return the value or null
     */
    static Object g(Map<String, ?> row, String key) {
        return g(row, key, null);
    }

    /**
     * Python {@code str(value or "")}: falsy values become the empty string.
     *
     * @param value any value
     * @return its string form, or "" for falsy values
     */
    static String strOrEmpty(Object value) {
        if (!truthy(value)) {
            return "";
        }
        return String.valueOf(value);
    }

    /**
     * Python {@code str(_g(row, key) or "").strip()}.
     *
     * @param row DB row
     * @param key column name
     * @return the stripped string, "" when missing or falsy
     */
    static String strippedField(Map<String, ?> row, String key) {
        return strOrEmpty(g(row, key)).strip();
    }

    /**
     * Python truthiness of a scalar value read from a row or JSON payload.
     *
     * @param value any value
     * @return whether Python {@code bool(value)} is true
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0d;
        }
        if (value instanceof CharSequence cs) {
            return cs.length() > 0;
        }
        if (value instanceof java.util.Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    /**
     * Python {@code int(value or 0)}.
     *
     * @param value any value
     * @return its integer value, 0 for falsy values
     */
    static int intOrZero(Object value) {
        if (!truthy(value)) {
            return 0;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof Boolean b) {
            return b ? 1 : 0;
        }
        return Integer.parseInt(String.valueOf(value).strip());
    }

    /**
     * Python {@code _delete_where}: deletes every row matching {@code filters}, one by one by primary key.
     *
     * @param handler DB handler
     * @param table table name
     * @param filters filter conditions
     * @param pkField primary key column
     */
    static void deleteWhere(DbHandler handler, String table, Map<String, ?> filters, String pkField) {
        List<Map<String, Object>> rows = handler.listRecords(table, filters, CAP, 0);
        for (Map<String, Object> r : rows) {
            Map<String, Object> pk = new LinkedHashMap<>();
            pk.put(pkField, g(r, pkField));
            handler.delete(table, pk);
        }
    }

    /**
     * Renders an {@code instance_service_resource} row as the API dict (Python {@code grant_out}).
     *
     * @param row DB row
     * @return the API dict (field order and null values preserved)
     */
    public static Map<String, Object> grantOut(Map<String, ?> row) {
        Object expr = g(row, "match_expr");
        if (expr == null) {
            expr = new ArrayList<>();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", g(row, "id"));
        out.put("cluster_id", g(row, "cluster_id"));
        out.put("resource_id", g(row, "resource_id"));
        out.put("resource_name", g(row, "resource_name"));
        out.put("resource_desc", g(row, "resource_desc"));
        out.put("ref_template_id", g(row, "ref_template_id"));
        out.put("match_expr", expr);
        out.put("priority", intOrZero(g(row, "priority", 0)));
        out.put("granted_by", g(row, "granted_by"));
        out.put("expires_at", Utils.isoDatetime(g(row, "expires_at")));
        out.put("enabled", truthy(g(row, "enabled", Boolean.TRUE)));
        out.put("data", g(row, "data"));
        out.put("created_at", Utils.isoDatetime(g(row, "created_at")));
        out.put("updated_at", Utils.isoDatetime(g(row, "updated_at")));
        return out;
    }
}
