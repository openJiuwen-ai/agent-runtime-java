/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.importexport;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.openjiuwen.manager.server.core.authz.AuthzService;
import com.openjiuwen.manager.server.models.AuthzModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

/**
 * Port of manager_server/core/import_export/roles.py.
 *
 * <p>Shared role dependency handling for standalone and cluster workbooks: collecting the roles referenced by
 * exported users, decoding the role sheets, preflight analysis and applying missing roles/assignments.
 *
 * @since 2026-12-18
 */
@Component
public class Roles {
    /** Names of the three role sheets, in workbook order. */
    public static final List<String> ROLE_SHEET_NAMES =
            List.of("40_Roles", "41_RolePermissions", "42_RoleAssignments");

    /** Header row of {@code 40_Roles}. */
    public static final List<String> ROLE_HEADERS =
            List.of("role_id", "name", "description", "scope", "is_system", "enabled");

    /** Header row of {@code 41_RolePermissions}. */
    public static final List<String> ROLE_PERMISSION_HEADERS = List.of("role_id", "permission_id");

    /** Header row of {@code 42_RoleAssignments}. */
    public static final List<String> ROLE_ASSIGNMENT_HEADERS = List.of("role_id", "user_id", "expires_at");

    private static final int CAP = 100_000;
    private static final Pattern ROLE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+$");
    private static final Pattern ISO_DATETIME = Pattern.compile(
            "(\\d{4})-(\\d{2})-(\\d{2})"
                    + "(?:[T ](\\d{2})(?::(\\d{2})(?::(\\d{2})(?:[.,](\\d{1,9}))?)?)?)?"
                    + "(?:(Z)|([+-])(\\d{2}):?(\\d{2})(?::?(\\d{2}))?)?");
    private static final Set<String> TRUE_TEXT = Set.of("true", "1", "yes");
    private static final Set<String> FALSE_TEXT = Set.of("false", "0", "no", "");

    private static final String ROLE_TABLE = AuthzModels.AUTHZ_ROLE_TABLE_DEF.tableName();
    private static final String ROLE_PERMISSION_TABLE = AuthzModels.AUTHZ_ROLE_PERMISSION_TABLE_DEF.tableName();
    private static final String ROLE_USER_TABLE = AuthzModels.AUTHZ_ROLE_USER_TABLE_DEF.tableName();
    private static final String PERMISSION_TABLE = AuthzModels.AUTHZ_PERMISSION_TABLE_DEF.tableName();

    private final Clock clock;

    /**
     * Creates the bean.
     *
     * @param clock optional clock bean; defaults to {@link Clock#systemUTC()}
     */
    @Autowired
    public Roles(ObjectProvider<Clock> clock) {
        this(clock.getIfAvailable(Clock::systemUTC));
    }

    /**
     * Creates the helper with an explicit clock (tests).
     *
     * @param clock clock used for {@code utc_now()}
     */
    public Roles(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    // ------------------------------------------------------------------ export

    /**
     * Collects role definitions, permission bindings and (optionally filtered) assignments for the given roles.
     *
     * @param handler database handler
     * @param roleIds role ids to export
     * @return role rows
     * @throws NoSuchElementException when a role does not exist ({@code LookupError} in Python)
     */
    public RoleRows collectRolesByIds(DbHandler handler, Collection<?> roleIds) {
        return collectRolesByIds(handler, roleIds, null);
    }

    /**
     * Collects role definitions, permission bindings and assignments for the given roles.
     *
     * @param handler database handler
     * @param roleIds role ids to export
     * @param assignmentUserIds when non-null, only assignments of these users are exported
     * @return role rows
     * @throws NoSuchElementException when a role does not exist ({@code LookupError} in Python)
     */
    public RoleRows collectRolesByIds(DbHandler handler, Collection<?> roleIds, Set<String> assignmentUserIds) {
        List<Map<String, Object>> roles = new ArrayList<>();
        List<Map<String, Object>> permissions = new ArrayList<>();
        List<Map<String, Object>> assignments = new ArrayList<>();
        TreeSet<String> normalized = new TreeSet<>();
        for (Object item : roleIds) {
            String text = pyStr(item).strip();
            if (!text.isEmpty()) {
                normalized.add(text);
            }
        }
        for (String roleId : normalized) {
            Map<String, Object> role = handler.get(ROLE_TABLE, Map.of("role_id", roleId))
                    .orElseThrow(() -> new NoSuchElementException("role not found: " + roleId));
            roles.add(roleDict(role));
            for (Map<String, Object> binding : list(handler, ROLE_PERMISSION_TABLE, Map.of("role_id", roleId))) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("role_id", roleId);
                item.put("permission_id", pyStrOrEmpty(binding.get("permission_id")));
                permissions.add(item);
            }
            for (Map<String, Object> binding : list(handler, ROLE_USER_TABLE, Map.of("role_id", roleId))) {
                String userId = pyStrOrEmpty(binding.get("user_id"));
                if (assignmentUserIds != null && !assignmentUserIds.contains(userId)) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("role_id", roleId);
                item.put("user_id", userId);
                item.put("expires_at", binding.get("expires_at"));
                assignments.add(item);
            }
        }
        permissions.sort(Comparator.comparing((Map<String, Object> m) -> (String) m.get("role_id"))
                .thenComparing(m -> (String) m.get("permission_id")));
        assignments.sort(Comparator.comparing((Map<String, Object> m) -> (String) m.get("role_id"))
                .thenComparing(m -> (String) m.get("user_id")));
        return new RoleRows(roles, permissions, assignments);
    }

    /**
     * Collects every role assigned to the given users, exporting only those users' assignments.
     *
     * @param handler database handler
     * @param userIds exported user ids
     * @return role rows
     */
    public RoleRows collectRolesForUsers(DbHandler handler, Collection<?> userIds) {
        Set<String> normalizedUserIds = new HashSet<>();
        for (Object item : userIds) {
            String text = pyStr(item).strip();
            if (!text.isEmpty()) {
                normalizedUserIds.add(text);
            }
        }
        Set<String> roleIds = new HashSet<>();
        for (String userId : new TreeSet<>(normalizedUserIds)) {
            for (Map<String, Object> binding : list(handler, ROLE_USER_TABLE, Map.of("user_id", userId))) {
                String roleId = pyStrOrEmpty(binding.get("role_id"));
                if (!roleId.isEmpty()) {
                    roleIds.add(roleId);
                }
            }
        }
        return collectRolesByIds(handler, roleIds, normalizedUserIds);
    }

    // ------------------------------------------------------------------ decode

    /**
     * Extracts the role sheets from a decoded workbook.
     *
     * @param workbook decoded workbook
     * @param required whether the role sheets must exist
     * @return role rows ({@code present=false} when optional sheets are absent)
     * @throws IllegalArgumentException when the sheets are required but missing, or only partially present
     */
    public static RoleRows decodeRoleSheets(WorkbookData workbook, boolean required) {
        Map<String, SheetData> sheets = new HashMap<>();
        for (SheetData sheet : workbook.sheets()) {
            sheets.put(sheet.name(), sheet);
        }
        Set<String> present = new HashSet<>();
        for (String name : ROLE_SHEET_NAMES) {
            if (sheets.containsKey(name)) {
                present.add(name);
            }
        }
        if (present.isEmpty()) {
            if (required) {
                throw new IllegalArgumentException(
                        "missing required role sheets: " + String.join(" / ", ROLE_SHEET_NAMES));
            }
            return new RoleRows(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), false);
        }
        if (present.size() != ROLE_SHEET_NAMES.size()) {
            List<String> missing = new ArrayList<>();
            for (String name : ROLE_SHEET_NAMES) {
                if (!present.contains(name)) {
                    missing.add(name);
                }
            }
            throw new IllegalArgumentException("incomplete role sheet set; missing: " + String.join(", ", missing));
        }
        return new RoleRows(
                sheets.get("40_Roles").rows(),
                sheets.get("41_RolePermissions").rows(),
                sheets.get("42_RoleAssignments").rows());
    }

    // ------------------------------------------------------------------ preflight

    /**
     * Computes the preflight actions for the role sheets of an import.
     *
     * @param handler database handler
     * @param users user rows of the workbook (only {@code user_id} is read)
     * @param roleRows decoded role sheets
     * @return actions with keys scope, object_type, object_id, action, detail
     */
    public List<Map<String, Object>> rolePreflightActions(
            DbHandler handler, List<Map<String, Object>> users, RoleRows roleRows) {
        if (!roleRows.present()) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> roles = roleRows.roles();
        List<Map<String, Object>> permissions = roleRows.permissions();
        List<Map<String, Object>> assignments = roleRows.assignments();
        List<Map<String, Object>> actions = duplicateActions(roles, "authz_role", List.of("role_id"));
        actions.addAll(duplicateActions(permissions, "authz_role_permission", List.of("role_id", "permission_id")));
        actions.addAll(duplicateActions(assignments, "authz_role_user", List.of("role_id", "user_id")));

        Map<String, Map<String, Object>> roleById = new LinkedHashMap<>();
        for (Map<String, Object> row : roles) {
            String roleId = keyText(row, "role_id");
            if (!roleId.isEmpty()) {
                roleById.put(roleId, row);
            }
        }
        Set<String> userIds = new HashSet<>();
        for (Map<String, Object> row : users) {
            String userId = keyText(row, "user_id");
            if (!userId.isEmpty()) {
                userIds.add(userId);
            }
        }
        Map<String, Set<String>> permissionMap = new LinkedHashMap<>();
        for (String roleId : roleById.keySet()) {
            permissionMap.put(roleId, new HashSet<>());
        }
        for (Map<String, Object> item : permissions) {
            String roleId = keyText(item, "role_id");
            String permissionId = keyText(item, "permission_id");
            if (roleId.isEmpty() || permissionId.isEmpty()) {
                continue;
            }
            Map<String, Object> role = roleById.get(roleId);
            if (role == null) {
                actions.add(action("workbook", "authz_role_permission", roleId + "|" + permissionId,
                        "missing_dependency", "permission binding references a role absent from 40_Roles"));
                continue;
            }
            permissionMap.get(roleId).add(permissionId);
            Optional<Map<String, Object>> target =
                    handler.get(PERMISSION_TABLE, Map.of("permission_id", permissionId));
            if (target.isEmpty() || !asBool(getOr(target.get(), "enabled", Boolean.TRUE))) {
                actions.add(action("manager", "authz_permission", permissionId, "missing_dependency",
                        "permission required by role " + roleId + " is missing or disabled"));
            } else if (!pyStrOrEmpty(target.get().get("scope")).equals(pyStrOrEmpty(role.get("scope")))) {
                actions.add(action("manager", "authz_permission", permissionId, "conflict",
                        "permission scope does not match role " + roleId));
            }
        }

        Map<String, String> roleActions = new HashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : roleById.entrySet()) {
            String roleId = entry.getKey();
            Map<String, Object> role = entry.getValue();
            validateRoleCreateBody(roleId, role.get("name"), role.get("description"), role.get("scope"),
                    permissionMap.get(roleId).size()).ifPresent(message -> actions.add(action(
                            "workbook", "authz_role", roleId, "conflict",
                            "invalid role configuration: " + message)));
            Optional<Map<String, Object>> existing = handler.get(ROLE_TABLE, Map.of("role_id", roleId));
            String verdict;
            String detail;
            if (existing.isEmpty()) {
                if (asBool(role.get("is_system"))) {
                    verdict = "conflict";
                    detail = "system roles may only be reused";
                } else {
                    verdict = "create";
                    detail = "";
                }
            } else {
                Map<String, Object> current = existing.get();
                List<Object> desired = List.of(
                        nullable(role.get("name")),
                        nullable(role.get("description")),
                        nullable(role.get("scope")),
                        asBool(role.get("is_system")),
                        asBool(getOr(role, "enabled", Boolean.TRUE)));
                List<Object> existingValue = List.of(
                        nullable(current.get("name")),
                        nullable(current.get("description")),
                        nullable(current.get("scope")),
                        asBool(getOr(current, "is_system", Boolean.FALSE)),
                        asBool(getOr(current, "enabled", Boolean.TRUE)));
                Set<String> currentPermissions = new HashSet<>();
                for (Map<String, Object> item : list(handler, ROLE_PERMISSION_TABLE, Map.of("role_id", roleId))) {
                    currentPermissions.add(pyStrOrEmpty(item.get("permission_id")));
                }
                if (pyListEquals(existingValue, desired) && currentPermissions.equals(permissionMap.get(roleId))) {
                    verdict = "reuse";
                    detail = "existing role is reused without modification";
                } else {
                    verdict = "conflict";
                    detail = "same role_id exists with different role or permission configuration";
                }
            }
            roleActions.put(roleId, verdict);
            actions.add(action("manager", "authz_role", roleId, verdict, detail));
        }

        for (Map<String, Object> item : assignments) {
            String roleId = keyText(item, "role_id");
            String userId = keyText(item, "user_id");
            if (roleId.isEmpty() || userId.isEmpty()) {
                continue;
            }
            String objectId = roleId + "|" + userId;
            if (!roleById.containsKey(roleId) || !userIds.contains(userId)) {
                actions.add(action("workbook", "authz_role_user", objectId, "missing_dependency",
                        "assignment references a role or user absent from the workbook"));
                continue;
            }
            OffsetDateTime desiredExpiry;
            try {
                desiredExpiry = normalizeExpiry(item.get("expires_at"));
            } catch (IllegalArgumentException exc) {
                actions.add(action("workbook", "authz_role_user", objectId, "conflict",
                        Objects.toString(exc.getMessage(), "")));
                continue;
            }
            Optional<Map<String, Object>> existing =
                    handler.get(ROLE_USER_TABLE, Map.of("role_id", roleId, "user_id", userId));
            String verdict;
            String detail;
            if (existing.isEmpty()) {
                verdict = "create";
                detail = "missing role assignment will be added";
            } else if (sameExpiry(existing.get().get("expires_at"), desiredExpiry)) {
                verdict = "reuse";
                detail = "existing role assignment is reused";
            } else {
                verdict = "conflict";
                detail = "same role and user assignment exists with a different expiration";
            }
            actions.add(action("manager", "authz_role_user", objectId, verdict, detail));
            Map<String, Object> role = roleById.get(roleId);
            String roleVerdict = roleActions.get(roleId);
            boolean effective = isEffective(desiredExpiry);
            boolean shouldWarn = "create".equals(verdict)
                    && ("create".equals(roleVerdict) || "reuse".equals(roleVerdict))
                    && "admin".equals(pyStrOrEmpty(role.get("scope")))
                    && effective;
            if (shouldWarn) {
                actions.add(action("manager", "authz_role_user", objectId, "warning",
                        "import creates an effective admin-scope role assignment"));
            }
        }
        return actions;
    }

    // ------------------------------------------------------------------ apply

    /**
     * Creates missing roles (with their permissions) and missing role assignments; existing ones are kept.
     *
     * @param handler database handler
     * @param roleRows decoded role sheets
     * @param operatorId operator recorded in audit columns
     * @return {@code [created_roles, created_assignments]} (the Python tuple)
     */
    public int[] applyRoleRows(DbHandler handler, RoleRows roleRows, String operatorId) {
        if (!roleRows.present()) {
            return new int[] {0, 0};
        }
        Map<String, List<String>> permissionMap = new HashMap<>();
        for (Map<String, Object> item : roleRows.permissions()) {
            String roleId = keyText(item, "role_id");
            String permissionId = keyText(item, "permission_id");
            if (!roleId.isEmpty() && !permissionId.isEmpty()) {
                permissionMap.computeIfAbsent(roleId, key -> new ArrayList<>()).add(permissionId);
            }
        }

        int createdRoles = 0;
        AuthzService service = new AuthzService(handler);
        for (Map<String, Object> role : roleRows.roles()) {
            String roleId = keyText(role, "role_id");
            if (handler.get(ROLE_TABLE, Map.of("role_id", roleId)).isPresent()) {
                continue;
            }
            Object rawName = role.get("name");
            Object rawScope = role.get("scope");
            Object rawDescription = role.get("description");
            service.createRole(new AuthzService.RoleCreateParams(
                    roleId,
                    isTruthy(rawName) ? pyStr(rawName) : roleId,
                    rawDescription == null ? null : pyStr(rawDescription),
                    isTruthy(rawScope) ? pyStr(rawScope) : "admin",
                    permissionMap.getOrDefault(roleId, new ArrayList<>()),
                    operatorId));
            if (!asBool(getOr(role, "enabled", Boolean.TRUE))) {
                service.updateRole(roleId,
                        new AuthzService.RoleUpdateParams(null, null, null, Boolean.FALSE, null, operatorId));
            }
            createdRoles++;
        }

        int createdAssignments = 0;
        OffsetDateTime now = OffsetDateTime.now(clock.withZone(ZoneOffset.UTC));
        for (Map<String, Object> item : roleRows.assignments()) {
            String roleId = keyText(item, "role_id");
            String userId = keyText(item, "user_id");
            Map<String, Object> filters = new LinkedHashMap<>();
            filters.put("role_id", roleId);
            filters.put("user_id", userId);
            if (handler.get(ROLE_USER_TABLE, filters).isPresent()) {
                continue;
            }
            Map<String, Object> data = new LinkedHashMap<>(filters);
            data.put("granted_by", operatorId);
            data.put("expires_at", normalizeExpiry(item.get("expires_at")));
            data.put("created_at", now);
            data.put("created_by", operatorId);
            data.put("updated_at", now);
            data.put("updated_by", operatorId);
            handler.create(ROLE_USER_TABLE, data);
            createdAssignments++;
        }
        return new int[] {createdRoles, createdAssignments};
    }

    // ------------------------------------------------------------------ private helpers

    private static List<Map<String, Object>> list(DbHandler handler, String table, Map<String, ?> filters) {
        return new ArrayList<>(handler.listRecords(table, filters, CAP, 0));
    }

    private static Map<String, Object> roleDict(Map<String, Object> row) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role_id", pyStrOrEmpty(row.get("role_id")));
        result.put("name", getOr(row, "name", ""));
        result.put("description", row.get("description"));
        result.put("scope", getOr(row, "scope", "admin"));
        result.put("is_system", asBool(getOr(row, "is_system", Boolean.FALSE)));
        result.put("enabled", asBool(getOr(row, "enabled", Boolean.TRUE)));
        return result;
    }

    private static List<Map<String, Object>> duplicateActions(
            List<Map<String, Object>> rows, String objectType, List<String> keys) {
        List<Map<String, Object>> actions = new ArrayList<>();
        Set<List<String>> seen = new HashSet<>();
        int index = 2;
        for (Map<String, Object> row : rows) {
            List<String> signature = new ArrayList<>(keys.size());
            List<String> missing = new ArrayList<>();
            for (String key : keys) {
                String value = keyText(row, key);
                signature.add(value);
                if (value.isEmpty()) {
                    missing.add(key);
                }
            }
            String joined = String.join("|", signature);
            String objectId = joined.isEmpty() ? "row:" + index : joined;
            if (!missing.isEmpty()) {
                actions.add(action("workbook", objectType, objectId, "missing_dependency",
                        "missing business key column(s): " + String.join(", ", missing)));
                index++;
                continue;
            }
            if (seen.contains(signature)) {
                actions.add(action("workbook", objectType, objectId, "conflict",
                        "duplicate relationship at decoded row " + index));
            }
            seen.add(signature);
            index++;
        }
        return actions;
    }

    private static Map<String, Object> action(
            String scope, String objectType, String objectId, String action, String detail) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scope", scope);
        result.put("object_type", objectType);
        result.put("object_id", objectId);
        result.put("action", action);
        result.put("detail", detail);
        return result;
    }

    /** Python {@code str(row.get(key) or "").strip()}. */
    private static String keyText(Map<String, Object> row, String key) {
        return pyStrOrEmpty(row.get(key)).strip();
    }

    /** Python {@code dict.get(key, default)}: the default applies only to missing keys. */
    private static Object getOr(Map<String, Object> row, String key, Object defaultValue) {
        return row.containsKey(key) ? row.get(key) : defaultValue;
    }

    private static Object nullable(Object value) {
        return value == null ? NoneMarker.NONE : value;
    }

    /** Placeholder for Python {@code None} inside {@code List.of(...)}, which rejects nulls. */
    private enum NoneMarker {
        NONE
    }

    private static boolean pyListEquals(List<Object> left, List<Object> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (int i = 0; i < left.size(); i++) {
            if (!pyEquals(left.get(i), right.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** Python {@code ==}: numbers (and bools) compare by value across types. */
    private static boolean pyEquals(Object left, Object right) {
        Object l = left instanceof Boolean ? Integer.valueOf((Boolean) left ? 1 : 0) : left;
        Object r = right instanceof Boolean ? Integer.valueOf((Boolean) right ? 1 : 0) : right;
        if (l instanceof Number && r instanceof Number) {
            if (isNan(l) || isNan(r)) {
                return false;
            }
            return new BigDecimal(l.toString()).compareTo(new BigDecimal(r.toString())) == 0;
        }
        return Objects.equals(left, right);
    }

    private static boolean isNan(Object value) {
        return (value instanceof Double && ((Double) value).isNaN())
                || (value instanceof Float && ((Float) value).isNaN());
    }

    /** Python {@code _as_bool}: recognised strings map explicitly, everything else uses truthiness. */
    static boolean asBool(Object value) {
        if (value instanceof String) {
            String text = ((String) value).strip().toLowerCase(Locale.ROOT);
            if (TRUE_TEXT.contains(text)) {
                return true;
            }
            if (FALSE_TEXT.contains(text)) {
                return false;
            }
        }
        return isTruthy(value);
    }

    /** Python truthiness ({@code bool(value)}). */
    static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            return !((String) value).isEmpty();
        }
        if (value instanceof BigDecimal) {
            return ((BigDecimal) value).signum() != 0;
        }
        if (value instanceof BigInteger) {
            return ((BigInteger) value).signum() != 0;
        }
        if (value instanceof Double || value instanceof Float) {
            return ((Number) value).doubleValue() != 0.0d;
        }
        if (value instanceof Number) {
            return ((Number) value).longValue() != 0L;
        }
        if (value instanceof Collection) {
            return !((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        return true;
    }

    /** Python {@code str(value or "")}. */
    static String pyStrOrEmpty(Object value) {
        return isTruthy(value) ? pyStr(value) : "";
    }

    /** Python {@code str(value)} for the value types that flow through rows and workbooks. */
    static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof String) {
            return (String) value;
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        if (value instanceof Double || value instanceof Float) {
            // Python float repr (shortest round-trip digits, exponent form outside [1e-4, 1e16)).
            return Cluster.pyStr(value);
        }
        if (value instanceof LocalDateTime) {
            return pyDateTime((LocalDateTime) value, "");
        }
        if (value instanceof OffsetDateTime) {
            OffsetDateTime odt = (OffsetDateTime) value;
            return pyDateTime(odt.toLocalDateTime(), pyOffset(odt.getOffset().getTotalSeconds()));
        }
        if (value instanceof Map) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(pyRepr(entry.getKey())).append(": ").append(pyRepr(entry.getValue()));
            }
            return sb.append('}').toString();
        }
        if (value instanceof List) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object item : (List<?>) value) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(pyRepr(item));
            }
            return sb.append(']').toString();
        }
        return value.toString();
    }

    private static String pyRepr(Object value) {
        return value instanceof String ? Workbook.pyRepr((String) value) : pyStr(value);
    }

    private static String pyDateTime(LocalDateTime value, String offset) {
        int micros = value.getNano() / 1000;
        String time = String.format(Locale.ROOT, "%02d:%02d:%02d", value.getHour(), value.getMinute(),
                value.getSecond());
        String fraction = micros == 0 ? "" : String.format(Locale.ROOT, ".%06d", micros);
        return value.toLocalDate() + " " + time + fraction + offset;
    }

    private static String pyOffset(int totalSeconds) {
        char sign = totalSeconds < 0 ? '-' : '+';
        int abs = Math.abs(totalSeconds);
        return String.format(Locale.ROOT, "%c%02d:%02d", sign, abs / 3600, (abs % 3600) / 60);
    }

    /**
     * Python {@code _normalize_expiry}: blank means "never expires"; naive datetimes are UTC.
     *
     * @throws IllegalArgumentException for values that are not ISO-8601 datetimes (Python TypeError/ValueError)
     */
    private static OffsetDateTime normalizeExpiry(Object value) {
        if (value == null || "".equals(value)) {
            return null;
        }
        Object current = value;
        if (current instanceof String) {
            current = parseIsoformat((String) current);
        }
        if (current instanceof OffsetDateTime) {
            return ((OffsetDateTime) current).withOffsetSameInstant(ZoneOffset.UTC);
        }
        if (current instanceof ZonedDateTime) {
            return ((ZonedDateTime) current).toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC);
        }
        if (current instanceof LocalDateTime) {
            return ((LocalDateTime) current).atOffset(ZoneOffset.UTC);
        }
        if (current instanceof Instant) {
            return ((Instant) current).atOffset(ZoneOffset.UTC);
        }
        if (current instanceof Timestamp) {
            return ((Timestamp) current).toInstant().atOffset(ZoneOffset.UTC);
        }
        throw new IllegalArgumentException("expires_at must be an ISO-8601 datetime");
    }

    /** Python {@code datetime.fromisoformat} (3.11+ grammar, after replacing a trailing {@code Z}). */
    private static Object parseIsoformat(String raw) {
        String text = raw.strip();
        Matcher m = ISO_DATETIME.matcher(text);
        if (!m.matches()) {
            throw new IllegalArgumentException("Invalid isoformat string: " + Workbook.pyRepr(text));
        }
        try {
            LocalDate date = LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3)));
            int hour = m.group(4) == null ? 0 : Integer.parseInt(m.group(4));
            int minute = m.group(5) == null ? 0 : Integer.parseInt(m.group(5));
            int second = m.group(6) == null ? 0 : Integer.parseInt(m.group(6));
            int nanos = 0;
            if (m.group(7) != null) {
                String digits = (m.group(7) + "000000000").substring(0, 9);
                nanos = Integer.parseInt(digits.substring(0, 6) + "000");
            }
            LocalDateTime local = LocalDateTime.of(date, LocalTime.of(hour, minute, second, nanos));
            if (m.group(8) != null) {
                return local.atOffset(ZoneOffset.UTC);
            }
            if (m.group(9) != null) {
                int seconds = Integer.parseInt(m.group(10)) * 3600 + Integer.parseInt(m.group(11)) * 60
                        + (m.group(12) == null ? 0 : Integer.parseInt(m.group(12)));
                return local.atOffset(ZoneOffset.ofTotalSeconds("-".equals(m.group(9)) ? -seconds : seconds));
            }
            return local;
        } catch (DateTimeException exc) {
            throw new IllegalArgumentException(Objects.toString(exc.getMessage(), "invalid datetime"), exc);
        }
    }

    private static boolean sameExpiry(Object left, Object right) {
        return Objects.equals(normalizeExpiry(left), normalizeExpiry(right));
    }

    private boolean isEffective(OffsetDateTime normalized) {
        return normalized == null || normalized.isAfter(OffsetDateTime.now(clock.withZone(ZoneOffset.UTC)));
    }

    /**
     * Mirrors {@code RoleCreateBody.model_validate(...)} from manager_server/schemas/authz_schemas.py and returns
     * a pydantic-style message on failure.
     */
    private static Optional<String> validateRoleCreateBody(
            String roleId, Object name, Object description, Object scope, int permissionCount) {
        List<String> errors = new ArrayList<>();
        int roleIdLength = roleId.codePointCount(0, roleId.length());
        if (roleIdLength < 1) {
            errors.add(fieldError("role_id", "String should have at least 1 character", "string_too_short",
                    roleId));
        } else if (roleIdLength > 64) {
            errors.add(fieldError("role_id", "String should have at most 64 characters", "string_too_long",
                    roleId));
        } else if (!ROLE_ID_PATTERN.matcher(roleId).find()) {
            errors.add(fieldError("role_id", "String should match pattern '^[A-Za-z0-9_-]+$'",
                    "string_pattern_mismatch", roleId));
        }
        if (!(name instanceof String)) {
            errors.add(fieldError("name", "Input should be a valid string", "string_type", name));
        } else {
            int length = ((String) name).codePointCount(0, ((String) name).length());
            if (length < 1) {
                errors.add(fieldError("name", "String should have at least 1 character", "string_too_short", name));
            } else if (length > 128) {
                errors.add(fieldError("name", "String should have at most 128 characters", "string_too_long",
                        name));
            }
        }
        if (description != null) {
            if (!(description instanceof String)) {
                errors.add(fieldError("description", "Input should be a valid string", "string_type", description));
            } else if (((String) description).codePointCount(0, ((String) description).length()) > 512) {
                errors.add(fieldError("description", "String should have at most 512 characters",
                        "string_too_long", description));
            }
        }
        if (!"admin".equals(scope) && !"user".equals(scope)) {
            errors.add(fieldError("scope", "Input should be 'admin' or 'user'", "literal_error", scope));
        }
        if (permissionCount > 128) {
            errors.add("permission_ids\n  List should have at most 128 items after validation, not "
                    + permissionCount + " [type=too_long, input_type=list]");
        }
        if (errors.isEmpty()) {
            return Optional.empty();
        }
        String header = errors.size() + " validation error" + (errors.size() == 1 ? "" : "s")
                + " for RoleCreateBody";
        return Optional.of(header + "\n" + String.join("\n", errors));
    }

    private static String fieldError(String field, String message, String type, Object input) {
        return field + "\n  " + message + " [type=" + type + ", input_value=" + pyRepr(input)
                + ", input_type=" + pyTypeName(input) + "]";
    }

    private static String pyTypeName(Object value) {
        if (value == null) {
            return "NoneType";
        }
        if (value instanceof String) {
            return "str";
        }
        if (value instanceof Boolean) {
            return "bool";
        }
        if (value instanceof Double || value instanceof Float) {
            return "float";
        }
        if (value instanceof Number) {
            return "int";
        }
        if (value instanceof LocalDateTime || value instanceof OffsetDateTime) {
            return "datetime";
        }
        if (value instanceof Map) {
            return "dict";
        }
        if (value instanceof List) {
            return "list";
        }
        return value.getClass().getSimpleName();
    }
}
