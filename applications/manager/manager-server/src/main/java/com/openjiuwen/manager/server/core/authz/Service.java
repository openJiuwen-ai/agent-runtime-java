/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.authz;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.AuthzModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Port of manager_server/core/authz/service.py (module-level constants and functions).
 *
 * <p>Roles, permissions, assignments and permission resolution: this class holds the module constants
 * ({@code PLATFORM_ADMIN_ROLE_ID}, {@code VALID_SCOPES}, {@code PERMISSION_SEEDS}), the pure row helpers used by
 * {@link AuthzService} and the idempotent seeding {@link #seedAuthzDefaults(DbHandler)}.
 *
 * @since 2026-12-18
 */
@Component
public class Service {
    /** Preset platform administrator role id. */
    public static final String PLATFORM_ADMIN_ROLE_ID = "platform_admin";

    /** Valid role / permission scopes. */
    public static final Set<String> VALID_SCOPES = Set.of("admin", "user");

    /** Python {@code sorted(VALID_SCOPES)} rendered with {@code str()}, used in error messages. */
    static final String VALID_SCOPES_TEXT = "['admin', 'user']";

    /** Permission codes seeded by {@link #seedAuthzDefaults(DbHandler)} (name/description are UI data). */
    public static final List<Map<String, String>> PERMISSION_SEEDS = List.of(
            seed("deployment:read",
                    "\u67e5\u770b\u90e8\u7f72\u4efb\u52a1",
                    "\u67e5\u770b\u7ba1\u7406\u9762\u53d1\u8d77\u7684\u4ea7\u54c1\u9762\u90e8\u7f72\u4efb\u52a1"
                            + "\u4e0e\u65e5\u5fd7\uff08v1 \u8bbf\u95ee\u6302 admin \u5b88\u536b\uff0c\u6b64\u6743"
                            + "\u9650\u4e3a\u540e\u7eed\u89d2\u8272\u5316\u9884\u7559\uff09",
                    "deployment", "read"),
            seed("deployment:execute",
                    "\u53d1\u8d77\u90e8\u7f72",
                    "\u53d1\u8d77/\u53d6\u6d88\u4ea7\u54c1\u9762\u90e8\u7f72\u4efb\u52a1\u3001\u4fee\u6539\u9ed8"
                            + "\u8ba4\u90e8\u7f72\u53c2\u6570\uff08v1 \u8bbf\u95ee\u6302 admin \u5b88\u536b\uff0c"
                            + "\u6b64\u6743\u9650\u4e3a\u540e\u7eed\u89d2\u8272\u5316\u9884\u7559\uff09",
                    "deployment", "execute"),
            seed("quota:read",
                    "\u67e5\u770b\u914d\u989d",
                    "\u67e5\u770b\u914d\u989d\u7b56\u7565\u3001\u751f\u6548\u7ed3\u679c\u4e0e\u7528\u91cf\u6392"
                            + "\u884c",
                    "quota", "read"),
            seed("quota:write",
                    "\u7ba1\u7406\u914d\u989d",
                    "\u65b0\u589e\u3001\u4fee\u6539\u3001\u505c\u7528\u6216\u5220\u9664\u914d\u989d\u7b56\u7565",
                    "quota", "write"),
            seed("approval:read",
                    "\u67e5\u770b\u5ba1\u6279",
                    "\u67e5\u770b\u6269\u5bb9\u5ba1\u6279\u5355",
                    "approval", "read"),
            seed("approval:act",
                    "\u5904\u7406\u5ba1\u6279",
                    "\u901a\u8fc7\u6216\u9a73\u56de\u6269\u5bb9\u5ba1\u6279\u5355",
                    "approval", "act"),
            seed("iam:role:read",
                    "\u67e5\u770b\u89d2\u8272",
                    "\u67e5\u770b\u89d2\u8272\u3001\u6743\u9650\u548c\u89d2\u8272\u6307\u6d3e",
                    "iam", "read"),
            seed("iam:role:write",
                    "\u7ba1\u7406\u89d2\u8272",
                    "\u65b0\u5efa\u3001\u4fee\u6539\u3001\u505c\u7528\u81ea\u5b9a\u4e49\u89d2\u8272\uff0c\u7ed1"
                            + "\u5b9a\u6743\u9650\u7801\uff0c\u4ee5\u53ca\u628a\u89d2\u8272\u6307\u6d3e\u7ed9\u7528"
                            + "\u6237",
                    "iam", "write"));

    /** Name of the seeded platform administrator role ("Platform administrator"). */
    static final String PLATFORM_ADMIN_ROLE_NAME = "\u5e73\u53f0\u7ba1\u7406\u5458";

    /** Description of the seeded platform administrator role. */
    static final String PLATFORM_ADMIN_ROLE_DESCRIPTION =
            "\u7cfb\u7edf\u9884\u7f6e\u89d2\u8272\uff0c\u62e5\u6709\u5de5\u4f5c\u533a\u914d\u989d\u3001\u5ba1"
                    + "\u6279\u4e0e\u89d2\u8272\u7ba1\u7406\u6743\u9650";

    static final String PERMISSION_TABLE = AuthzModels.AUTHZ_PERMISSION_TABLE_DEF.tableName();

    static final String ROLE_TABLE = AuthzModels.AUTHZ_ROLE_TABLE_DEF.tableName();

    static final String ROLE_PERMISSION_TABLE = AuthzModels.AUTHZ_ROLE_PERMISSION_TABLE_DEF.tableName();

    static final String ROLE_USER_TABLE = AuthzModels.AUTHZ_ROLE_USER_TABLE_DEF.tableName();

    static final int CAP = 100_000;

    static final Set<String> ALLOWED_SORT_FIELDS = Set.of("name", "description", "updated_at", "role_id");

    static final Set<String> ALLOWED_ROLE_USER_SORT_FIELDS = Set.of(
            "user_id", "granted_by", "expires_at", "created_at", "updated_at");

    static final Pattern ROLE_ID_RE = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private static final Logger LOG = LoggerFactory.getLogger(Service.class);

    /** Deprecated permission codes merged into others: iam:role:assign -> iam:role:write, etc. */
    private static final List<String> DEPRECATED_PERMISSION_IDS = List.of("iam:role:assign", "quota:usage:read");

    private static final int MYSQL_DUPLICATE_ENTRY = 1062;

    private static final String PG_UNIQUE_VIOLATION = "23505";

    private static final String SYSTEM = "system";

    private final Clock clock;

    /**
     * Creates the bean with the system UTC clock.
     */
    public Service() {
        this(Clock.systemUTC());
    }

    /**
     * Creates the bean with an explicit clock (tests).
     *
     * @param clock clock used for timestamps
     */
    Service(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    private static Map<String, String> seed(String permissionId, String name, String description,
            String resourceType, String action) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("permission_id", permissionId);
        out.put("name", name);
        out.put("description", description);
        out.put("resource_type", resourceType);
        out.put("action", action);
        out.put("scope", "admin");
        return java.util.Collections.unmodifiableMap(out);
    }

    // ------------------------------------------------------------------ Python value helpers

    /**
     * Python {@code _g(row, key, default)}: the column value, or {@code dflt} when the key is absent.
     *
     * @param row record
     * @param key column name
     * @param dflt default when the key is absent
     * @return the value
     */
    static Object g(Map<String, ?> row, String key, Object dflt) {
        if (row == null || !row.containsKey(key)) {
            return dflt;
        }
        return row.get(key);
    }

    /**
     * Python {@code _g(row, key)} with default {@code None}.
     *
     * @param row record
     * @param key column name
     * @return the value or null
     */
    static Object g(Map<String, ?> row, String key) {
        return g(row, key, null);
    }

    /**
     * Python truthiness of a value.
     *
     * @param value value
     * @return {@code bool(value)}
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
        if (value instanceof Collection) {
            return !((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        return true;
    }

    /**
     * Python {@code str(value)} for the scalar values stored in authz rows.
     *
     * @param value value
     * @return text ({@code "None"} for null)
     */
    static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        return value.toString();
    }

    /**
     * Python {@code str(value or "")}.
     *
     * @param value value
     * @return text, empty for falsy values
     */
    static String textOrEmpty(Object value) {
        return truthy(value) ? pyStr(value) : "";
    }

    /**
     * Python {@code _active_assignment}: an assignment without {@code expires_at} never expires; unparsable or
     * non-datetime values count as expired; naive datetimes are UTC.
     *
     * @param row assignment row
     * @param clock clock giving {@code utc_now()}
     * @return whether the assignment is still active
     */
    static boolean activeAssignment(Map<String, ?> row, Clock clock) {
        Object expiresAt = g(row, "expires_at");
        if (expiresAt == null) {
            return true;
        }
        Optional<Instant> instant = toInstant(expiresAt);
        return instant.isPresent() && instant.get().isAfter(Instant.now(clock));
    }

    private static Optional<Instant> toInstant(Object value) {
        if (value instanceof LocalDateTime) {
            return Optional.of(((LocalDateTime) value).toInstant(ZoneOffset.UTC));
        }
        if (value instanceof OffsetDateTime) {
            return Optional.of(((OffsetDateTime) value).toInstant());
        }
        if (value instanceof ZonedDateTime) {
            return Optional.of(((ZonedDateTime) value).toInstant());
        }
        if (value instanceof Instant) {
            return Optional.of((Instant) value);
        }
        if (value instanceof Date) {
            return Optional.of(((Date) value).toInstant());
        }
        if (value instanceof String) {
            return parseIsoformat((String) value);
        }
        return Optional.empty();
    }

    /** Python {@code datetime.fromisoformat}: aware, naive (UTC) or date-only text; failure is empty. */
    private static Optional<Instant> parseIsoformat(String raw) {
        String text = raw;
        if (text.length() > 10 && text.charAt(10) == ' ') {
            text = text.substring(0, 10) + 'T' + text.substring(11);
        }
        try {
            return Optional.of(OffsetDateTime.parse(text).toInstant());
        } catch (DateTimeParseException aware) {
            LOG.trace("expires_at is not an aware ISO datetime: {}", aware.getMessage());
        }
        try {
            return Optional.of(LocalDateTime.parse(text).toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException naive) {
            LOG.trace("expires_at is not a naive ISO datetime: {}", naive.getMessage());
        }
        try {
            return Optional.of(LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException dateOnly) {
            LOG.trace("expires_at is not an ISO date: {}", dateOnly.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Python {@code _permission_out}.
     *
     * @param row permission row
     * @return API view
     */
    static Map<String, Object> permissionOut(Map<String, ?> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("permission_id", g(row, "permission_id"));
        out.put("name", g(row, "name"));
        out.put("description", g(row, "description"));
        out.put("resource_type", g(row, "resource_type"));
        out.put("action", g(row, "action"));
        out.put("scope", g(row, "scope"));
        out.put("enabled", truthy(g(row, "enabled", Boolean.TRUE)));
        return out;
    }

    private static boolean matchesAny(Map<String, ?> row, String query, List<String> keys) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        for (String key : keys) {
            if (textOrEmpty(g(row, key, "")).toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Python {@code _matches_role_search}: role id, name or description contains the needle.
     *
     * @param row role row
     * @param query search text
     * @return whether the row matches
     */
    static boolean matchesRoleSearch(Map<String, ?> row, String query) {
        return matchesAny(row, query, List.of("role_id", "name", "description"));
    }

    /**
     * Python {@code _matches_permission_search}: permission id, name or description contains the needle.
     *
     * @param row permission row
     * @param query search text
     * @return whether the row matches
     */
    static boolean matchesPermissionSearch(Map<String, ?> row, String query) {
        return matchesAny(row, query, List.of("permission_id", "name", "description"));
    }

    /**
     * Python {@code _matches_role_user_search}: user id or granting user contains the needle.
     *
     * @param row role-user row
     * @param query search text
     * @return whether the row matches
     */
    static boolean matchesRoleUserSearch(Map<String, ?> row, String query) {
        return matchesAny(row, query, List.of("user_id", "granted_by"));
    }

    /**
     * Python {@code _role_user_out}.
     *
     * @param row role-user row
     * @return API view
     */
    static Map<String, Object> roleUserOut(Map<String, ?> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("role_id", g(row, "role_id"));
        out.put("user_id", g(row, "user_id"));
        out.put("granted_by", g(row, "granted_by"));
        out.put("expires_at", Utils.isoDatetime(g(row, "expires_at")));
        out.put("created_at", Utils.isoDatetime(g(row, "created_at")));
        out.put("created_by", g(row, "created_by"));
        out.put("updated_at", Utils.isoDatetime(g(row, "updated_at")));
        out.put("updated_by", g(row, "updated_by"));
        return out;
    }

    /**
     * Python {@code _parse_sort_spec}: parses the sort field and direction; invalid input yields empty.
     *
     * @param sortBy sort field
     * @param sortOrder sort direction
     * @param allowedFields allowed fields
     * @return (field, order) or empty
     */
    static Optional<Map.Entry<String, String>> parseSortSpec(String sortBy, String sortOrder,
            Set<String> allowedFields) {
        String field = sortBy == null ? "" : sortBy.strip();
        String order = sortOrder == null ? "" : sortOrder.strip().toLowerCase(Locale.ROOT);
        if (field.isEmpty() || order.isEmpty()) {
            return Optional.empty();
        }
        if (!allowedFields.contains(field) || !("asc".equals(order) || "desc".equals(order))) {
            return Optional.empty();
        }
        return Optional.of(Map.entry(field, order));
    }

    /**
     * Python {@code _sort_role_user_items}: sorts in place; without a sort spec by user_id ascending.
     *
     * @param items role-user views
     * @param sortBy sort field
     * @param sortOrder sort direction
     */
    static void sortRoleUserItems(List<Map<String, Object>> items, String sortBy, String sortOrder) {
        sortItems(items, sortBy, sortOrder, ALLOWED_ROLE_USER_SORT_FIELDS, "user_id",
                Comparator.comparing(item -> textOrEmpty(item.get("user_id")), Service::compareCodePoints));
    }

    /**
     * Python {@code _sort_role_items}: sorts in place; without a sort spec system roles first, then role_id
     * ascending.
     *
     * @param items role views
     * @param sortBy sort field
     * @param sortOrder sort direction
     */
    static void sortRoleItems(List<Map<String, Object>> items, String sortBy, String sortOrder) {
        Comparator<Map<String, Object>> systemFirst = Comparator.comparing(
                item -> !truthy(item.get("is_system")));
        sortItems(items, sortBy, sortOrder, ALLOWED_SORT_FIELDS, "role_id", systemFirst.thenComparing(
                item -> textOrEmpty(item.get("role_id")), Service::compareCodePoints));
    }

    private static void sortItems(List<Map<String, Object>> items, String sortBy, String sortOrder,
            Set<String> allowed, String tieField, Comparator<Map<String, Object>> fallback) {
        Optional<Map.Entry<String, String>> parsed = parseSortSpec(sortBy, sortOrder, allowed);
        if (parsed.isEmpty()) {
            items.sort(fallback);
            return;
        }
        // resolve_order_by on an already validated spec yields (field, order == "desc") as primary key.
        String primaryField = parsed.get().getKey();
        boolean isDesc = "desc".equals(parsed.get().getValue());
        Comparator<Map<String, Object>> byKey = (left, right) -> {
            int cmp = compareValues(valueOrEmpty(left.get(primaryField)), valueOrEmpty(right.get(primaryField)));
            if (cmp != 0) {
                return cmp;
            }
            return compareCodePoints(textOrEmpty(left.get(tieField)), textOrEmpty(right.get(tieField)));
        };
        // Python sort(reverse=True) stays stable, as does List.sort with a reversed comparator.
        items.sort(isDesc ? byKey.reversed() : byKey);
    }

    private static Object valueOrEmpty(Object value) {
        return value == null ? "" : value;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compareValues(Object left, Object right) {
        if (left instanceof String && right instanceof String) {
            return compareCodePoints((String) left, (String) right);
        }
        if (left instanceof Comparable && left.getClass().equals(right.getClass())) {
            return ((Comparable) left).compareTo(right);
        }
        return compareCodePoints(pyStr(left), pyStr(right));
    }

    /**
     * Python string ordering (by code point).
     *
     * @param left left text
     * @param right right text
     * @return comparison result
     */
    static int compareCodePoints(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(j);
            if (a != b) {
                return Integer.compare(a, b);
            }
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }

    /**
     * Python {@code repr(list_of_str)} for log lines.
     *
     * @param items strings
     * @return {@code ['a', 'b']}
     */
    static String reprList(Collection<String> items) {
        List<String> parts = new ArrayList<>(items.size());
        for (String item : items) {
            parts.add("'" + item.replace("\\", "\\\\").replace("'", "\\'") + "'");
        }
        return "[" + String.join(", ", parts) + "]";
    }

    // ------------------------------------------------------------------ seeding

    /**
     * Python {@code _seed_insert}: replicas that start at the same time race to insert the same preset rows; a
     * unique-key conflict means another replica already wrote it, so it is logged and ignored. MySQL/MariaDB
     * 1062 / PostgreSQL 23505; every other conflict is rethrown.
     */
    private static void seedInsert(DbHandler handler, String table, Map<String, Object> values) {
        try {
            handler.create(table, values);
        } catch (DataIntegrityViolationException exc) {
            SQLException orig = findSqlException(exc);
            Integer errno = orig == null ? null : orig.getErrorCode();
            String pgcode = orig == null ? null : orig.getSQLState();
            boolean mysqlDuplicate = errno != null && errno == MYSQL_DUPLICATE_ENTRY;
            if (mysqlDuplicate || PG_UNIQUE_VIOLATION.equals(pgcode)) {
                LOG.warn("seed_authz_defaults raced with concurrent creator (table={}, errno={}), "
                        + "treated as idempotent", table, mysqlDuplicate ? errno : pgcode);
                return;
            }
            throw exc;
        }
    }

    private static SQLException findSqlException(Throwable exc) {
        Throwable cur = exc;
        SQLException found = null;
        while (cur != null && found == null) {
            if (cur instanceof SQLException) {
                found = (SQLException) cur;
            }
            cur = cur.getCause() == cur ? null : cur.getCause();
        }
        return found;
    }

    /**
     * Python {@code seed_authz_defaults}: idempotently seeds the permission codes, the platform administrator
     * role, its permission bindings and the local {@code admin} user assignment, then removes the merged legacy
     * permission codes.
     *
     * @param handler database handler
     */
    public void seedAuthzDefaults(DbHandler handler) {
        OffsetDateTime now = Utils.utcNow(clock);
        for (Map<String, String> seed : PERMISSION_SEEDS) {
            String permissionId = seed.get("permission_id");
            Optional<Map<String, Object>> existing = handler.get(PERMISSION_TABLE,
                    Map.of("permission_id", permissionId));
            Map<String, Object> values = new LinkedHashMap<>(seed);
            values.put("enabled", Boolean.TRUE);
            values.put("updated_at", now);
            values.put("updated_by", SYSTEM);
            if (existing.isEmpty()) {
                values.put("created_at", now);
                values.put("created_by", SYSTEM);
                seedInsert(handler, PERMISSION_TABLE, values);
            } else {
                handler.update(PERMISSION_TABLE, Map.of("permission_id", permissionId), values);
            }
        }

        if (handler.get(ROLE_TABLE, Map.of("role_id", PLATFORM_ADMIN_ROLE_ID)).isEmpty()) {
            Map<String, Object> role = new LinkedHashMap<>();
            role.put("role_id", PLATFORM_ADMIN_ROLE_ID);
            role.put("name", PLATFORM_ADMIN_ROLE_NAME);
            role.put("description", PLATFORM_ADMIN_ROLE_DESCRIPTION);
            role.put("scope", "admin");
            role.put("is_system", Boolean.TRUE);
            role.put("enabled", Boolean.TRUE);
            role.put("updated_at", now);
            role.put("updated_by", SYSTEM);
            role.put("created_at", now);
            role.put("created_by", SYSTEM);
            seedInsert(handler, ROLE_TABLE, role);
        }

        for (Map<String, String> seed : PERMISSION_SEEDS) {
            Map<String, Object> filters = new LinkedHashMap<>();
            filters.put("role_id", PLATFORM_ADMIN_ROLE_ID);
            filters.put("permission_id", seed.get("permission_id"));
            if (handler.get(ROLE_PERMISSION_TABLE, filters).isEmpty()) {
                Map<String, Object> binding = new LinkedHashMap<>(filters);
                binding.put("created_at", now);
                binding.put("created_by", SYSTEM);
                binding.put("updated_at", now);
                binding.put("updated_by", SYSTEM);
                seedInsert(handler, ROLE_PERMISSION_TABLE, binding);
            }
        }

        // Preset assignment of the local admin user to platform_admin (no identity_user.is_admin short-circuit).
        Map<String, Object> adminAssignment = new LinkedHashMap<>();
        adminAssignment.put("role_id", PLATFORM_ADMIN_ROLE_ID);
        adminAssignment.put("user_id", "admin");
        if (handler.get(ROLE_USER_TABLE, adminAssignment).isEmpty()) {
            Map<String, Object> assignment = new LinkedHashMap<>(adminAssignment);
            assignment.put("granted_by", SYSTEM);
            assignment.put("expires_at", null);
            assignment.put("created_at", now);
            assignment.put("created_by", SYSTEM);
            assignment.put("updated_at", now);
            assignment.put("updated_by", SYSTEM);
            seedInsert(handler, ROLE_USER_TABLE, assignment);
        }

        // Merge legacy permission codes: iam:role:assign -> iam:role:write; quota:usage:read -> quota:read.
        for (String deprecatedId : DEPRECATED_PERMISSION_IDS) {
            for (Map<String, Object> binding : handler.listRecords(ROLE_PERMISSION_TABLE,
                    Map.of("permission_id", deprecatedId), CAP, 0)) {
                Map<String, Object> filters = new LinkedHashMap<>();
                filters.put("role_id", g(binding, "role_id"));
                filters.put("permission_id", deprecatedId);
                handler.delete(ROLE_PERMISSION_TABLE, filters);
            }
            if (handler.get(PERMISSION_TABLE, Map.of("permission_id", deprecatedId)).isPresent()) {
                handler.delete(PERMISSION_TABLE, Map.of("permission_id", deprecatedId));
            }
        }
    }
}
