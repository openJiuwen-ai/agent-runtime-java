/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.infrastructure.PyStrings;
import com.openjiuwen.manager.server.schemas.CommonSchemas;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/quota/workspace_quota_policy.py (module-level functions and constants).
 *
 * <p>Workspace quota policies: routing (effective policy selection), write validation, and "push to the Gateway
 * first, then write the Manager table". The service class of the same Python module is
 * {@link WorkspaceQuotaPolicyService}.
 *
 * <p>Python {@code ValueError} is ported as {@link IllegalArgumentException} with the same message; routers map it
 * to HTTP 400 (or 404 when the message contains "not found").
 *
 * @since 2026-12-18
 */
public final class WorkspaceQuotaPolicy {
    /**
     * Negative priorities are reserved for special operations; policies written by an approved request all use -1
     * (several may coexist; they are exempt from the per-cluster priority uniqueness constraint).
     */
    public static final int APPROVAL_POLICY_PRIORITY = -1;

    /** Policy source: created by an administrator. */
    public static final String SOURCE_MANUAL = "manual";

    /** Policy source: written by the approval flow. */
    public static final String SOURCE_APPROVAL = "approval";

    /** Valid policy sources. */
    public static final Set<String> VALID_SOURCES = Set.of(SOURCE_MANUAL, SOURCE_APPROVAL);

    /** Gateway collection path of workspace quota policies. */
    static final String GATEWAY_COLLECTION = "/api/v1/workspace-quota/policies";

    /** Page size used when scanning the policy table. */
    static final int PAGE = 500;

    static final Set<String> ALLOWED_SORT_FIELDS = Set.of(
            "policy_name",
            "policy_desc",
            "priority",
            "match_expr",
            "limit_bytes",
            "soft_percent",
            "hard_percent",
            "source",
            "source_order_num",
            "updated_at");

    static final List<Map.Entry<String, Boolean>> DEFAULT_ORDER_BY = List.of(Map.entry("priority", Boolean.FALSE));

    static final Set<String> INT_SORT_FIELDS = Set.of("priority", "limit_bytes", "soft_percent", "hard_percent");

    static final Set<String> TEXT_SORT_FIELDS = Set.of("policy_name", "policy_desc", "source", "source_order_num");

    /** Fields an administrator may change on an approval-sourced policy (only disable/enable). */
    static final Set<String> APPROVAL_LOCK_ALLOWED_FIELDS = Set.of("enabled");

    private static final int POLICY_NAME_MAX = 128;

    private static final int POLICY_DESC_MAX = 512;

    private WorkspaceQuotaPolicy() {
    }

    // ------------------------------------------------------------------------------------------------------------
    // Python value semantics helpers (shared with WorkspaceQuotaUsage)
    // ------------------------------------------------------------------------------------------------------------

    /**
     * Python {@code _g(row, name, default)}: the value when the key is present (even if null), else the default.
     */
    static Object g(Map<String, ?> row, String name, Object defaultValue) {
        if (row == null) {
            return defaultValue;
        }
        return row.containsKey(name) ? row.get(name) : defaultValue;
    }

    /** Python {@code _g(row, name)} with a {@code None} default. */
    static Object g(Map<String, ?> row, String name) {
        return g(row, name, null);
    }

    /** Python truthiness ({@code bool(value)}). */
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

    /** Python {@code str(value)} for scalars ({@code None} -> "None", booleans -> "True"/"False"). */
    static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        return value.toString();
    }

    /** Python {@code str(value or "")}. */
    static String strOrEmpty(Object value) {
        return truthy(value) ? pyStr(value) : "";
    }

    /**
     * Python {@code int(value)}: booleans become 0/1, numbers are truncated, strings are parsed after trimming.
     *
     * @throws IllegalArgumentException (Python {@code ValueError}) when a string is not an integer literal
     * @throws IllegalStateException (Python {@code TypeError}) when the value is null or of another type
     */
    static long pyInt(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value ? 1L : 0L;
        }
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value instanceof CharSequence) {
            String text = value.toString().strip().replace("_", "");
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException exc) {
                throw new IllegalArgumentException(
                        "invalid literal for int() with base 10: '" + value + "'", exc);
            }
        }
        String typeName = value == null ? "NoneType" : value.getClass().getSimpleName();
        throw new IllegalStateException(
                "int() argument must be a string, a bytes-like object or a real number, not '" + typeName + "'");
    }

    /** Python {@code int(_g(row, name, default))} narrowed to a Java int. */
    static int intField(Map<String, ?> row, String name, Object defaultValue) {
        return (int) pyInt(g(row, name, defaultValue));
    }

    /**
     * Python {@code datetime.isoformat()}: {@code YYYY-MM-DDTHH:MM:SS[.ffffff][+HH:MM]}; naive values have no
     * offset. Other values fall back to {@code str(value)}.
     */
    static String isoformat(Object value) {
        if (value instanceof LocalDateTime) {
            return localIso((LocalDateTime) value);
        }
        if (value instanceof OffsetDateTime) {
            OffsetDateTime odt = (OffsetDateTime) value;
            return localIso(odt.toLocalDateTime()) + offsetText(odt.getOffset());
        }
        if (value instanceof ZonedDateTime) {
            ZonedDateTime zdt = (ZonedDateTime) value;
            return localIso(zdt.toLocalDateTime()) + offsetText(zdt.getOffset());
        }
        if (value instanceof Instant) {
            return localIso(LocalDateTime.ofInstant((Instant) value, ZoneOffset.UTC)) + "+00:00";
        }
        if (value instanceof java.sql.Timestamp) {
            return localIso(((java.sql.Timestamp) value).toLocalDateTime());
        }
        if (value instanceof LocalDate) {
            return value.toString();
        }
        return String.valueOf(value);
    }

    /**
     * Port of manager_server/infrastructure/utils.py {@code iso_datetime}: ISO-8601 UTC text ending in {@code Z};
     * naive values are treated as UTC; {@code None} stays {@code null}.
     */
    static String isoDatetime(Object value) {
        if (value == null) {
            return null;
        }
        String text;
        if (value instanceof LocalDateTime) {
            text = localIso((LocalDateTime) value) + "+00:00";
        } else if (value instanceof java.sql.Timestamp) {
            text = localIso(LocalDateTime.ofInstant(((java.sql.Timestamp) value).toInstant(), ZoneOffset.UTC))
                    + "+00:00";
        } else {
            text = isoformat(value);
        }
        return text.replace("+00:00", "Z");
    }

    private static String localIso(LocalDateTime value) {
        StringBuilder sb = new StringBuilder(32);
        sb.append(String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d", value.getYear(),
                value.getMonthValue(), value.getDayOfMonth(), value.getHour(), value.getMinute(), value.getSecond()));
        int micros = value.getNano() / 1000;
        if (micros != 0) {
            sb.append(String.format(Locale.ROOT, ".%06d", micros));
        }
        return sb.toString();
    }

    private static String offsetText(ZoneOffset offset) {
        return ZoneOffset.UTC.equals(offset) ? "+00:00" : offset.getId();
    }

    // ------------------------------------------------------------------------------------------------------------
    // Module functions of workspace_quota_policy.py
    // ------------------------------------------------------------------------------------------------------------

    static boolean enabled(Map<String, ?> row) {
        return truthy(g(row, "enabled", Boolean.TRUE));
    }

    /**
     * Policy source: manual / approval. Legacy rows without {@code source} are inferred from
     * {@code source_order_num}.
     */
    static String normalizeSource(Map<String, ?> row) {
        String raw = strOrEmpty(g(row, "source")).strip().toLowerCase(Locale.ROOT);
        if (VALID_SOURCES.contains(raw)) {
            return raw;
        }
        if (!strOrEmpty(g(row, "source_order_num")).strip().isEmpty()) {
            return SOURCE_APPROVAL;
        }
        return SOURCE_MANUAL;
    }

    static boolean isApprovalSourced(Map<String, ?> row) {
        return SOURCE_APPROVAL.equals(normalizeSource(row));
    }

    static void requireAdminPriority(long priority) {
        if (priority < 0) {
            throw new IllegalArgumentException(
                    "priority < 0 is reserved for approval-sourced policies; use priority >= 0");
        }
    }

    static boolean isFullMatch(Object expr) {
        return MatchExpr.matchExprIsUnconditional(expr);
    }

    /**
     * Among the enabled rows of one cluster, returns the matching row with the smallest priority (ties broken by
     * policy id).
     *
     * @param rows policy rows of one cluster
     * @param userId request user id
     * @param groupId request group id
     * @param botId request bot id
     * @return the effective policy row, or empty when none matches
     */
    public static Optional<Map<String, Object>> selectEffectivePolicy(
            List<? extends Map<String, Object>> rows, String userId, String groupId, String botId) {
        List<Map<String, Object>> hits = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (!enabled(row)) {
                continue;
            }
            if (MatchExpr.evaluateMatchExpr(g(row, "match_expr"), userId, groupId, botId)) {
                hits.add(row);
            }
        }
        if (hits.isEmpty()) {
            return Optional.empty();
        }
        hits.sort(Comparator.<Map<String, Object>>comparingLong(row -> pyInt(g(row, "priority", 0)))
                .thenComparing(row -> strOrEmpty(g(row, "policy_id")), PyStrings.CODE_POINT_ORDER));
        return Optional.of(hits.get(0));
    }

    /** Python {@code _policy_dict}: the API/JSON shape of a stored policy row. */
    static Map<String, Object> policyDict(Map<String, ?> row) {
        Object desc = g(row, "policy_desc");
        if (desc instanceof String) {
            String text = ((String) desc).strip();
            desc = text.isEmpty() ? null : text;
        }
        String source = normalizeSource(row);
        Object sourceOrderNum = g(row, "source_order_num");
        if (sourceOrderNum instanceof String) {
            String text = ((String) sourceOrderNum).strip();
            sourceOrderNum = text.isEmpty() ? null : text;
        }
        if (!SOURCE_APPROVAL.equals(source)) {
            sourceOrderNum = null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("policy_id", g(row, "policy_id"));
        out.put("cluster_id", g(row, "cluster_id"));
        out.put("policy_name", strOrEmpty(g(row, "policy_name")).strip());
        out.put("policy_desc", desc);
        out.put("match_expr", g(row, "match_expr"));
        out.put("priority", intField(row, "priority", 0));
        out.put("limit_bytes", pyInt(g(row, "limit_bytes")));
        out.put("soft_percent", intField(row, "soft_percent", null));
        out.put("hard_percent", intField(row, "hard_percent", null));
        out.put("source", source);
        out.put("source_order_num", sourceOrderNum);
        out.put("locked", SOURCE_APPROVAL.equals(source));
        out.put("enabled", enabled(row));
        out.put("created_at", isoDatetime(g(row, "created_at")));
        out.put("created_by", g(row, "created_by"));
        out.put("updated_at", isoDatetime(g(row, "updated_at")));
        out.put("updated_by", g(row, "updated_by"));
        return out;
    }

    /** Python {@code _gateway_body}: the Gateway upsert payload of a policy dict. */
    static Map<String, Object> gatewayBody(Map<String, ?> row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("policy_id", row.get("policy_id"));
        body.put("policy_name", row.get("policy_name"));
        body.put("policy_desc", row.get("policy_desc"));
        body.put("match_expr", row.get("match_expr"));
        body.put("priority", row.get("priority"));
        body.put("limit_bytes", row.get("limit_bytes"));
        body.put("soft_percent", row.get("soft_percent"));
        body.put("hard_percent", row.get("hard_percent"));
        Object source = row.get("source");
        body.put("source", truthy(source) ? source : SOURCE_MANUAL);
        body.put("source_order_num", row.get("source_order_num"));
        body.put("enabled", row.get("enabled"));
        return body;
    }

    /**
     * Returns the Gateway path and upsert payload for a stored policy.
     *
     * @param row stored policy row
     * @return (path, payload) pair
     */
    public static Map.Entry<String, Map<String, Object>> gatewayUpsertRequest(Map<String, ?> row) {
        return Map.entry(GATEWAY_COLLECTION, gatewayBody(policyDict(row)));
    }

    /**
     * Python {@code _require_percents}: both percents must be in [0, 100] and hard must exceed soft.
     *
     * @param softPercent soft threshold percent
     * @param hardPercent hard threshold percent
     * @throws IllegalArgumentException with the Python error message when the percents are invalid
     */
    public static void requirePercents(long softPercent, long hardPercent) {
        if (!(0 <= softPercent && softPercent <= 100 && 0 <= hardPercent && hardPercent <= 100)) {
            throw new IllegalArgumentException("soft_percent and hard_percent must be between 0 and 100");
        }
        if (hardPercent <= softPercent) {
            throw new IllegalArgumentException("hard_percent must be greater than soft_percent");
        }
    }

    /**
     * 0 means a zero quota (no space allocated); -1 means unlimited; anything else must be a positive integer. The
     * upper bound must match the schema and the frontend {@code QUOTA_MAX_BYTES}; the frontend maps the message to
     * a localized text until a stable backend error-code protocol exists.
     */
    static void requireLimit(long limitBytes) {
        if (limitBytes == -1 || (0 <= limitBytes && limitBytes <= CommonSchemas.QUOTA_MAX_BYTES)) {
            return;
        }
        throw new IllegalArgumentException(
                "limit_bytes must be -1 or between 0 and " + CommonSchemas.QUOTA_MAX_BYTES);
    }

    static String normalizePolicyName(Object value) {
        String name = strOrEmpty(value).strip();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("policy_name is required");
        }
        if (name.codePointCount(0, name.length()) > POLICY_NAME_MAX) {
            throw new IllegalArgumentException("policy_name must be at most 128 characters");
        }
        return name;
    }

    static String normalizePolicyDesc(Object value) {
        if (value == null) {
            return null;
        }
        String text = pyStr(value).strip();
        if (text.isEmpty()) {
            return null;
        }
        if (text.codePointCount(0, text.length()) > POLICY_DESC_MAX) {
            throw new IllegalArgumentException("policy_desc must be at most 512 characters");
        }
        return text;
    }

    /** Match scope text as shown by the management editor; used for search and sorting. */
    static String matchExprText(Object expr) {
        if (expr == null) {
            return "";
        }
        if (expr instanceof List) {
            List<String> parts = new ArrayList<>();
            for (Object item : (List<?>) expr) {
                String text = pyStr(item).strip();
                if (!text.isEmpty()) {
                    parts.add(text);
                }
            }
            if (parts.isEmpty()) {
                return "";
            }
            if (parts.size() == 1) {
                return parts.get(0);
            }
            return jsonDumpsStrings(parts);
        }
        return pyStr(expr).strip();
    }

    /** Python {@code json.dumps(list_of_str, ensure_ascii=False)} with the default separators. */
    private static String jsonDumpsStrings(List<String> parts) {
        JsonStringEncoder encoder = JsonStringEncoder.getInstance();
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('"').append(encoder.quoteAsString(parts.get(i))).append('"');
        }
        return sb.append(']').toString();
    }

    static boolean matchesSearch(Map<String, ?> row, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        List<String> fields = List.of(
                strOrEmpty(g(row, "policy_id")),
                strOrEmpty(g(row, "policy_name")),
                strOrEmpty(g(row, "policy_desc")),
                matchExprText(g(row, "match_expr")),
                strOrEmpty(g(row, "source")),
                strOrEmpty(g(row, "source_order_num")),
                pyStr(g(row, "priority", "")),
                pyStr(g(row, "limit_bytes", "")),
                pyStr(g(row, "soft_percent", "")),
                pyStr(g(row, "hard_percent", "")));
        for (String field : fields) {
            if (field.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Comparable<Object> sortValue(String field, Map<String, ?> row) {
        if ("match_expr".equals(field)) {
            return (Comparable) matchExprText(g(row, "match_expr")).toLowerCase(Locale.ROOT);
        }
        if (TEXT_SORT_FIELDS.contains(field)) {
            return (Comparable) strOrEmpty(g(row, field)).toLowerCase(Locale.ROOT);
        }
        if ("updated_at".equals(field)) {
            Object value = g(row, "updated_at");
            if (value == null) {
                return (Comparable) "";
            }
            return (Comparable) isoformat(value);
        }
        if (INT_SORT_FIELDS.contains(field)) {
            Object value = g(row, field, 0);
            if (!truthy(value)) {
                return (Comparable) Long.valueOf(0L);
            }
            try {
                return (Comparable) Long.valueOf(pyInt(value));
            } catch (IllegalArgumentException | IllegalStateException exc) {
                // Python: int(...) raising TypeError/ValueError sorts the row as 0.
                return (Comparable) Long.valueOf(0L);
            }
        }
        return (Comparable) "";
    }

    /** Python {@code <} on two sort values of one field: strings by code point, numbers numerically. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compareSortValues(Comparable<Object> left, Comparable<Object> right) {
        Object a = left;
        Object b = right;
        if (a instanceof String leftText && b instanceof String rightText) {
            return PyStrings.compareCodePoints(leftText, rightText);
        }
        return ((Comparable) left).compareTo(right);
    }

    /** Sorts rows in place by the requested field (falls back to priority ascending), then by policy id. */
    static void sortRows(List<Map<String, Object>> rows, String sortBy, String sortOrder) {
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(
                sortBy, sortOrder, ALLOWED_SORT_FIELDS, DEFAULT_ORDER_BY);
        String field = orderBy.get(0).getKey();
        boolean isDesc = Boolean.TRUE.equals(orderBy.get(0).getValue());
        Comparator<Map<String, Object>> key = Comparator
                .<Map<String, Object>, Comparable<Object>>comparing(row -> sortValue(field, row),
                        WorkspaceQuotaPolicy::compareSortValues)
                .thenComparing(row -> strOrEmpty(g(row, "policy_id")), PyStrings.CODE_POINT_ORDER);
        rows.sort(isDesc ? key.reversed() : key);
    }
}
