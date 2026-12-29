/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.iam;

import com.openjiuwen.manager.identity.infrastructure.Utils;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Port of identity_center/core/iam/services.py.
 *
 * <p>Module-level constants and helpers of the identity directory management services (org / user / membership
 * CRUD and batch operations; the identity database is authoritative). Bot / visibility / template platform
 * configuration is not handled here (it stays in the claw_manager management database). DB records are
 * {@code Map<String, Object>} keyed by column name; {@link #g} reads a column.
 *
 * @since 2026-12-18
 */
final class Services {
    /** Table name of {@code identity_user}. */
    static final String IDENTITY_USER = IdentityModels.IDENTITY_USER_TABLE_DEF.tableName();

    /** Table name of {@code auth_identity}. */
    static final String AUTH_IDENTITY = IdentityModels.AUTH_IDENTITY_TABLE_DEF.tableName();

    /** Table name of {@code auth_session}. */
    static final String AUTH_SESSION = IdentityModels.AUTH_SESSION_TABLE_DEF.tableName();

    /** Table name of the federated identity table. */
    static final String FEDERATED_IDENTITY = IdentityModels.FEDERATED_IDENTITY_TABLE_DEF.tableName();

    /** Table name of the federation connection table. */
    static final String FEDERATION_CONNECTION = IdentityModels.FEDERATION_CONNECTION_TABLE_DEF.tableName();

    /** Table name of the federation login code table. */
    static final String FEDERATION_LOGIN_CODE = IdentityModels.FEDERATION_LOGIN_CODE_TABLE_DEF.tableName();

    /** Table name of {@code identity_org}. */
    static final String IDENTITY_ORG = IdentityModels.IDENTITY_ORG_TABLE_DEF.tableName();

    /** Table name of the user/org membership table. */
    static final String MEMBERSHIP = IdentityModels.IDENTITY_USER_ORG_MEMBERSHIP_TABLE_DEF.tableName();

    /** Provider name of local (password) identities. */
    static final String LOCAL = "local";

    /** Upper bound used when a query must read "all" rows. */
    static final int CAP = 100_000;

    /** Sort fields accepted by the org list. */
    static final Set<String> ORG_SORT_FIELDS = Set.of("group_id", "display_name", "status", "created_at",
            "updated_at");

    /** Sort fields accepted by the user list. */
    static final Set<String> USER_SORT_FIELDS = Set.of("user_id", "display_name", "is_admin", "status",
            "created_at", "updated_at");

    private Services() {
    }

    /**
     * Reads a column from a record ({@code getattr(row, key, None)}).
     *
     * @param row record
     * @param key column name
     * @return the value or null
     */
    static Object g(Map<String, Object> row, String key) {
        return row == null ? null : row.get(key);
    }

    /**
     * Python {@code str(value or "")}.
     *
     * @param value any value
     * @return the string form, empty for null/falsy strings
     */
    static String strOrEmpty(Object value) {
        return value == null ? "" : value.toString();
    }

    /**
     * Python {@code bool(value)} for DB column values (booleans, 0/1 integers, strings).
     *
     * @param value column value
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
        return true;
    }

    /**
     * Resolves the ORDER BY spec: the requested field/direction when valid, otherwise the default.
     *
     * @param sortBy requested sort field
     * @param sortOrder requested direction ({@code asc}/{@code desc})
     * @param allowed allowed fields
     * @param defaultOrder default (field, descending) pairs
     * @return (field, descending) pairs
     */
    static List<Map.Entry<String, Boolean>> resolveOrderBy(String sortBy, String sortOrder, Set<String> allowed,
            List<Map.Entry<String, Boolean>> defaultOrder) {
        String field = (sortBy == null ? "" : sortBy).strip();
        String order = (sortOrder == null ? "" : sortOrder).strip().toLowerCase(Locale.ROOT);
        if (field.isEmpty() || !allowed.contains(field) || !("asc".equals(order) || "desc".equals(order))) {
            return new ArrayList<>(defaultOrder);
        }
        List<Map.Entry<String, Boolean>> out = new ArrayList<>();
        out.add(Map.entry(field, "desc".equals(order)));
        return out;
    }

    /**
     * Whether an org row matches a case-insensitive search on group_id or display_name.
     *
     * @param row org record
     * @param query search text
     * @return true on match
     */
    static boolean orgMatchesSearch(Map<String, Object> row, String query) {
        String q = query.toLowerCase(Locale.ROOT);
        return strOrEmpty(g(row, "group_id")).toLowerCase(Locale.ROOT).contains(q)
                || strOrEmpty(g(row, "display_name")).toLowerCase(Locale.ROOT).contains(q);
    }

    /**
     * Whether a user row matches a case-insensitive search on user_id or display_name.
     *
     * @param row user record
     * @param query search text
     * @return true on match
     */
    static boolean userMatchesSearch(Map<String, Object> row, String query) {
        String q = query.toLowerCase(Locale.ROOT);
        return strOrEmpty(g(row, "user_id")).toLowerCase(Locale.ROOT).contains(q)
                || strOrEmpty(g(row, "display_name")).toLowerCase(Locale.ROOT).contains(q);
    }

    /**
     * Deletes every record matching the filters one by one, by primary key.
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
     * Paging/sorting options (groups the paging parameters into a named object to avoid long parameter lists).
     *
     * @param page 1-based page number
     * @param pageSize page size
     * @param orderBy (field, descending) pairs or null
     */
    record PageOpts(int page, int pageSize, List<Map.Entry<String, Boolean>> orderBy) {
    }

    /**
     * Pages through a table: clamps page/page_size, lists one page and counts the total.
     *
     * @param handler DB handler
     * @param table table name
     * @param filters filter conditions
     * @param rowOut record projection
     * @param opts paging options
     * @return {@code {"items", "total", "page", "page_size"}}
     */
    static Map<String, Object> paginate(DbHandler handler, String table, Map<String, ?> filters,
            Function<Map<String, Object>, Map<String, Object>> rowOut, PageOpts opts) {
        int page = Math.max(opts.page(), 1);
        int pageSize = Math.min(Math.max(opts.pageSize(), 1), 200);
        int offset = (page - 1) * pageSize;
        List<Map<String, Object>> rows = handler.listRecords(table, filters, pageSize, offset, opts.orderBy());
        long total = handler.countRecords(table, filters);
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            items.add(rowOut.apply(r));
        }
        return pageResult(items, total, page, pageSize);
    }

    /**
     * Builds the page response body.
     *
     * @param items page items
     * @param total total count
     * @param page page number
     * @param pageSize page size
     * @return response body
     */
    static Map<String, Object> pageResult(List<Map<String, Object>> items, long total, int page, int pageSize) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    /**
     * Pages an in-memory search result (used when a search filter is applied after loading all rows).
     *
     * @param items all matching items
     * @param page clamped page number
     * @param pageSize clamped page size
     * @return response body
     */
    static Map<String, Object> slicePage(List<Map<String, Object>> items, int page, int pageSize) {
        int total = items.size();
        long offsetL = (long) (page - 1) * pageSize;
        int from = (int) Math.min(offsetL, total);
        int to = (int) Math.min(offsetL + pageSize, total);
        return pageResult(new ArrayList<>(items.subList(from, to)), total, page, pageSize);
    }

    /**
     * Org projection.
     *
     * @param row org record
     * @return API representation
     */
    static Map<String, Object> orgOut(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("group_id", g(row, "group_id"));
        out.put("display_name", g(row, "display_name"));
        out.put("status", g(row, "status"));
        out.put("created_at", Utils.isoDatetime(g(row, "created_at")));
        out.put("updated_at", Utils.isoDatetime(g(row, "updated_at")));
        return out;
    }

    /**
     * User projection.
     *
     * @param row user record
     * @return API representation
     */
    static Map<String, Object> userOut(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user_id", g(row, "user_id"));
        out.put("display_name", g(row, "display_name"));
        out.put("is_admin", truthy(g(row, "is_admin")));
        out.put("status", g(row, "status"));
        out.put("created_at", Utils.isoDatetime(g(row, "created_at")));
        out.put("updated_at", Utils.isoDatetime(g(row, "updated_at")));
        return out;
    }

    /**
     * Builds a single-entry filter map (Python dict literal {@code {key: value}}).
     *
     * @param key column
     * @param value value
     * @return mutable filter map
     */
    static Map<String, Object> filter(String key, Object value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(key, value);
        return m;
    }

    /**
     * Builds a two-entry filter map.
     *
     * @param k1 first column
     * @param v1 first value
     * @param k2 second column
     * @param v2 second value
     * @return mutable filter map
     */
    static Map<String, Object> filter(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> m = filter(k1, v1);
        m.put(k2, v2);
        return m;
    }

    /**
     * Python {@code str(value)} used for ids read back from records.
     *
     * @param value value
     * @return string form ({@code "None"} for null, as Python would render it)
     */
    static String pyStr(Object value) {
        return Objects.toString(value, "None");
    }
}
