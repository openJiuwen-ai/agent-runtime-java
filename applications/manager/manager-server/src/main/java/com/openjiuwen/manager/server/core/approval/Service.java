/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.approval;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.openjiuwen.runtime.foundation.db.JsonColumnCodec;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/approval/service.py.
 *
 * <p>Module-level constants and pure helpers of the workspace quota expansion request / approval state machine
 * (the stateful service is {@link ApprovalService}). Rows are {@code Map<String, Object>} as returned by
 * {@link com.openjiuwen.runtime.foundation.db.DbHandler}.
 *
 * @since 2026-12-18
 */
public final class Service {
    /** Business type of a workspace quota expansion request. */
    public static final String WORKSPACE_QUOTA_EXPAND = "workspace_quota_expand";

    /** Business type of a skill upload request. */
    public static final String SKILL_UPLOAD = "skill_upload";

    /** Valid approval order statuses. */
    public static final Set<String> VALID_STATUSES = Set.of("pending", "approved", "rejected", "cancelled", "expired");

    /** Valid approver actions. */
    public static final Set<String> VALID_ACTIONS = Set.of("approve", "reject");

    /** Message of {@link PendingWorkspaceExpandExistsError}. */
    public static final String PENDING_WORKSPACE_EXPAND_EXISTS = "a pending workspace expansion request already exists";

    /** Code of {@link PendingWorkspaceExpandExistsError}. */
    public static final String PENDING_WORKSPACE_EXPAND_EXISTS_CODE = "pending_workspace_expand_exists";

    /** Python {@code _CAP}: page size used to read "all" rows. */
    static final int CAP = 100_000;

    /** Python {@code _SUBMIT_TRANSACTION_ATTEMPTS}. */
    static final int SUBMIT_TRANSACTION_ATTEMPTS = 5;

    /** Python {@code _FALLBACK_LIMIT_BYTES}: 10 TiB. */
    static final long FALLBACK_LIMIT_BYTES = 10L * 1024L * 1024L * 1024L * 1024L;

    /** Python {@code _FALLBACK_POLICY_ID}. */
    static final String FALLBACK_POLICY_ID = "local_default";

    private static final Set<String> RETRYABLE_SQLSTATES = Set.of("40001", "40P01");
    private static final Set<Integer> RETRYABLE_ERRNOS = Set.of(1205, 1213);
    private static final int MICROS_PER_NANO_DIVISOR = 1000;

    /**
     * Reader matching Python {@code json.loads}: the whole text must be one JSON value (trailing tokens fail) and
     * {@code NaN} / {@code Infinity} are accepted.
     */
    private static final ObjectReader PY_JSON_READER = JsonColumnCodec.mapper().readerFor(Object.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS);

    private Service() {
    }

    // ------------------------------------------------------------------ Python value helpers

    /**
     * Python {@code _g(row, key, default)}: dict lookup returning the default only when the key is missing.
     *
     * @param row row (may be null, like Python {@code getattr(None, key, default)})
     * @param key column
     * @param defaultValue default for a missing key
     * @return value
     */
    static Object g(Map<String, Object> row, String key, Object defaultValue) {
        if (row == null) {
            return defaultValue;
        }
        return row.getOrDefault(key, defaultValue);
    }

    /**
     * Python {@code _g(row, key)}.
     *
     * @param row row
     * @param key column
     * @return value or null
     */
    static Object g(Map<String, Object> row, String key) {
        return g(row, key, null);
    }

    /**
     * Python truthiness.
     *
     * @param value value
     * @return whether Python would treat the value as true
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0;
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
     * Python {@code str(value)}.
     *
     * @param value value
     * @return string form
     */
    static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        return String.valueOf(value);
    }

    /**
     * Python {@code str(value or "")}.
     *
     * @param value value
     * @return string form, empty for falsy values
     */
    static String strOrEmpty(Object value) {
        return truthy(value) ? pyStr(value) : "";
    }

    /**
     * Python {@code int(value)} for DB/JSON values.
     *
     * @param value value
     * @return integer value
     * @throws IllegalArgumentException when Python would raise ValueError/TypeError
     */
    static long pyInt(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value ? 1L : 0L;
        }
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value instanceof CharSequence) {
            try {
                return Long.parseLong(value.toString().strip());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("invalid literal for int() with base 10: '" + value + "'", e);
            }
        }
        throw new IllegalArgumentException("int() argument must be a string or a number, not '"
                + (value == null ? "NoneType" : value.getClass().getSimpleName()) + "'");
    }

    /**
     * Python {@code int(value or 0)}.
     *
     * @param value value
     * @return integer value, 0 for falsy values
     */
    static long intOrZero(Object value) {
        return truthy(value) ? pyInt(value) : 0L;
    }

    /**
     * Python {@code _json_value(value, default)}: JSON text is parsed; a string that is not valid JSON is returned
     * as is (JSON columns may legitimately contain a scalar string, which is the documented representation for a
     * single match expression).
     *
     * @param value raw column value
     * @param defaultValue default for null
     * @return parsed value
     */
    static Object jsonValue(Object value, Object defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof String) {
            try {
                return PY_JSON_READER.readValue((String) value);
            } catch (JsonProcessingException e) {
                // Not JSON: a plain scalar string stored in a JSON column.
                return value;
            }
        }
        return value;
    }

    /**
     * {@link #jsonValue} narrowed to a dict ({@code isinstance(x, dict)} checks of the Python code).
     *
     * @param value raw column value
     * @return the dict, or empty when the value is not a dict
     */
    @SuppressWarnings("unchecked")
    static Optional<Map<String, Object>> jsonDict(Object value) {
        Object parsed = jsonValue(value, new LinkedHashMap<String, Object>());
        if (parsed instanceof Map) {
            return Optional.of((Map<String, Object>) parsed);
        }
        return Optional.empty();
    }

    // ------------------------------------------------------------------ datetimes

    /**
     * Python {@code _as_utc}: normalises a DB datetime or ISO string to UTC; empty or invalid values give empty.
     * Naive values are taken as UTC.
     *
     * @param value value
     * @return instant
     */
    static Optional<Instant> asUtc(Object value) {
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
        if (value instanceof java.util.Date) {
            return Optional.of(((java.util.Date) value).toInstant());
        }
        if (!truthy(value)) {
            return Optional.empty();
        }
        return parseIso(pyStr(value).strip());
    }

    private static Optional<Instant> parseIso(String text) {
        String normalized = text.length() > 10 && text.charAt(10) == ' '
                ? text.substring(0, 10) + "T" + text.substring(11) : text;
        try {
            TemporalAccessor parsed = DateTimeFormatter.ISO_DATE_TIME.parseBest(normalized,
                    OffsetDateTime::from, LocalDateTime::from);
            if (parsed instanceof OffsetDateTime) {
                return Optional.of(((OffsetDateTime) parsed).toInstant());
            }
            return Optional.of(((LocalDateTime) parsed).toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException notDateTime) {
            // Python datetime.fromisoformat also accepts a bare date.
            return parseIsoDate(normalized);
        }
    }

    private static Optional<Instant> parseIsoDate(String text) {
        try {
            return Optional.of(LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException e) {
            // Python: ValueError -> None.
            return Optional.empty();
        }
    }

    /**
     * Python {@code infrastructure.utils.iso_datetime}: ISO-8601 with a trailing {@code Z} for UTC; naive values are
     * taken as UTC. Microseconds are printed only when non-zero (Python {@code isoformat}).
     *
     * @param value datetime value
     * @return formatted string, empty for null
     */
    static Optional<String> isoDatetime(Object value) {
        if (value == null) {
            return Optional.empty();
        }
        OffsetDateTime dt;
        if (value instanceof LocalDateTime) {
            dt = ((LocalDateTime) value).atOffset(ZoneOffset.UTC);
        } else if (value instanceof OffsetDateTime) {
            dt = (OffsetDateTime) value;
        } else if (value instanceof ZonedDateTime) {
            dt = ((ZonedDateTime) value).toOffsetDateTime();
        } else if (value instanceof Instant) {
            dt = ((Instant) value).atOffset(ZoneOffset.UTC);
        } else if (value instanceof java.util.Date) {
            dt = ((java.util.Date) value).toInstant().atOffset(ZoneOffset.UTC);
        } else {
            Optional<Instant> parsed = asUtc(value);
            if (parsed.isEmpty()) {
                return Optional.of(pyStr(value));
            }
            dt = parsed.get().atOffset(ZoneOffset.UTC);
        }
        StringBuilder out = new StringBuilder(String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d",
                dt.getYear(), dt.getMonthValue(), dt.getDayOfMonth(), dt.getHour(), dt.getMinute(), dt.getSecond()));
        int micros = dt.getNano() / MICROS_PER_NANO_DIVISOR;
        if (micros != 0) {
            out.append(String.format(Locale.ROOT, ".%06d", micros));
        }
        if (dt.getOffset().getTotalSeconds() == 0) {
            out.append('Z');
        } else {
            out.append(dt.getOffset().getId());
        }
        return Optional.of(out.toString());
    }

    /**
     * Python {@code infrastructure.utils.strip_optional}.
     *
     * @param value value
     * @return stripped value, empty for null or blank
     */
    static Optional<String> stripOptional(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String stripped = value.strip();
        return stripped.isEmpty() ? Optional.empty() : Optional.of(stripped);
    }

    /**
     * Ordering used by the Python {@code list.sort(key=...)} calls on DB values (datetimes, strings).
     *
     * @return comparator; nulls first, mixed types compared by string form
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static Comparator<Object> valueOrder() {
        return (left, right) -> {
            if (left == right) {
                return 0;
            }
            if (left == null) {
                return -1;
            }
            if (right == null) {
                return 1;
            }
            Optional<Instant> leftTime = left instanceof CharSequence ? Optional.empty() : asUtc(left);
            Optional<Instant> rightTime = right instanceof CharSequence ? Optional.empty() : asUtc(right);
            if (leftTime.isPresent() && rightTime.isPresent()) {
                return leftTime.get().compareTo(rightTime.get());
            }
            if (left.getClass() == right.getClass() && left instanceof Comparable) {
                return ((Comparable) left).compareTo(right);
            }
            return pyStr(left).compareTo(pyStr(right));
        };
    }

    // ------------------------------------------------------------------ skill upload orders

    /**
     * Python {@code _skill_upload_order_active}: in progress means pending, or approved but not installed yet; a
     * null {@code expires_at} never expires.
     *
     * @param row order row
     * @param now current time
     * @return whether the order is still active
     */
    static boolean skillUploadOrderActive(Map<String, Object> row, Instant now) {
        String status = strOrEmpty(g(row, "status"));
        if (!"pending".equals(status) && !"approved".equals(status)) {
            return false;
        }
        Optional<Instant> expires = asUtc(g(row, "expires_at"));
        if (expires.isPresent() && !expires.get().isAfter(now)) {
            return false;
        }
        if ("approved".equals(status)) {
            Optional<Map<String, Object>> result = jsonDict(g(row, "result_data"));
            if (result.isPresent() && "installed".equals(strOrEmpty(result.get().get("install_status")))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Python {@code _skill_upload_order_expired}: a pending skill upload order whose expiry has passed.
     *
     * @param row order row
     * @param now current time
     * @return whether the order is overdue
     */
    static boolean skillUploadOrderExpired(Map<String, Object> row, Instant now) {
        if (!SKILL_UPLOAD.equals(strOrEmpty(g(row, "business_type")))) {
            return false;
        }
        if (!"pending".equals(strOrEmpty(g(row, "status")))) {
            return false;
        }
        Optional<Instant> expires = asUtc(g(row, "expires_at"));
        return expires.isPresent() && !expires.get().isAfter(now);
    }

    /**
     * Python {@code _skill_upload_order_matches}: the same skill name or the same package (directory tree digest)
     * both count as a duplicate submission.
     *
     * @param row order row
     * @param skillName skill name
     * @param digest package digest
     * @return whether the row matches
     */
    static boolean skillUploadOrderMatches(Map<String, Object> row, String skillName, String digest) {
        Object rowApply = jsonValue(g(row, "apply_data"), new LinkedHashMap<String, Object>());
        if (!(rowApply instanceof Map)) {
            return false;
        }
        Map<?, ?> apply = (Map<?, ?>) rowApply;
        if (strOrEmpty(apply.get("skill_name")).equals(skillName)) {
            return true;
        }
        return truthy(digest) && strOrEmpty(apply.get("digest")).equals(digest);
    }

    // ------------------------------------------------------------------ quota policy helpers

    /**
     * Python {@code _escape_expr_value}.
     *
     * @param value raw value
     * @return value escaped for a single-quoted match expression literal
     */
    static String escapeExprValue(String value) {
        return value.replace("\\", "\\\\").replace("'", "\\'");
    }

    /**
     * Python {@code _personal_match_expr}.
     *
     * @param applicantId applicant
     * @param groupId group
     * @param botId bot
     * @return match expression selecting exactly this user/group/bot
     */
    static String personalMatchExpr(String applicantId, String groupId, String botId) {
        return "user_id == '" + escapeExprValue(applicantId) + "' and "
                + "group_id == '" + escapeExprValue(groupId) + "' and "
                + "bot_id == '" + escapeExprValue(botId) + "'";
    }

    /**
     * Python {@code _hashed_workspace_key}: MD5 hex of group + bot + user ({@code default_workspace_key} when
     * blank).
     *
     * @param groupId group
     * @param botId bot
     * @param userId user
     * @return workspace key
     */
    static String hashedWorkspaceKey(String groupId, String botId, String userId) {
        String logical = (nz(groupId) + nz(botId) + nz(userId)).strip();
        if (logical.isEmpty()) {
            logical = "default_workspace_key";
        }
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            return HexFormat.of().formatHex(md5.digest(logical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 is not available", e);
        }
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /**
     * Python {@code _find_enabled_policy_by_match}.
     *
     * @param rows policy rows
     * @param matchExpr match expression to find
     * @return the first enabled policy with exactly this match expression
     */
    static Optional<Map<String, Object>> findEnabledPolicyByMatch(List<Map<String, Object>> rows, Object matchExpr) {
        for (Map<String, Object> row : rows) {
            if (!truthy(g(row, "enabled", Boolean.TRUE))) {
                continue;
            }
            if (Objects.equals(jsonValue(g(row, "match_expr"), new ArrayList<>()), matchExpr)) {
                return Optional.of(row);
            }
        }
        return Optional.empty();
    }

    /**
     * Python {@code _policy_out}.
     *
     * @param row policy row (an empty map stands for Python {@code None})
     * @return policy dict
     */
    static Map<String, Object> policyOut(Map<String, Object> row) {
        Object desc = g(row, "policy_desc");
        if (desc instanceof String) {
            String stripped = ((String) desc).strip();
            desc = stripped.isEmpty() ? null : stripped;
        }
        String source = strOrEmpty(g(row, "source")).strip();
        if (source.isEmpty()) {
            source = truthy(g(row, "source_order_num")) ? "approval" : "manual";
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("policy_id", g(row, "policy_id"));
        out.put("cluster_id", g(row, "cluster_id"));
        out.put("policy_name", strOrEmpty(g(row, "policy_name")).strip());
        out.put("policy_desc", desc);
        out.put("match_expr", jsonValue(g(row, "match_expr"), new ArrayList<>()));
        out.put("priority", (int) pyInt(g(row, "priority", 0)));
        out.put("limit_bytes", pyInt(g(row, "limit_bytes", 0)));
        out.put("soft_percent", (int) pyInt(g(row, "soft_percent", 80)));
        out.put("hard_percent", (int) pyInt(g(row, "hard_percent", 100)));
        out.put("source", source);
        out.put("source_order_num", g(row, "source_order_num"));
        out.put("enabled", truthy(g(row, "enabled", Boolean.TRUE)));
        return out;
    }

    // ------------------------------------------------------------------ output shapes

    /**
     * Python {@code _record_out}.
     *
     * @param row record row
     * @return record dict
     */
    static Map<String, Object> recordOut(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("record_id", g(row, "record_id"));
        out.put("order_num", g(row, "order_num"));
        out.put("operator_id", g(row, "operator_id"));
        out.put("action", g(row, "action"));
        out.put("comment", g(row, "comment"));
        out.put("created_at", isoDatetime(g(row, "created_at")).orElse(null));
        return out;
    }

    /**
     * Python {@code _order_out}.
     *
     * @param row order row
     * @param detail whether to include result_data and finished_at
     * @return order dict
     */
    static Map<String, Object> orderOut(Map<String, Object> row, boolean detail) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cluster_id", g(row, "cluster_id"));
        out.put("order_num", g(row, "order_num"));
        out.put("business_type", g(row, "business_type"));
        out.put("title", g(row, "title"));
        out.put("status", g(row, "status"));
        out.put("applicant_id", g(row, "applicant_id"));
        out.put("approver_id", g(row, "approver_id"));
        out.put("group_id", truthy(g(row, "group_id")) ? g(row, "group_id") : "");
        out.put("bot_id", g(row, "bot_id"));
        out.put("reason", truthy(g(row, "reason")) ? g(row, "reason") : "");
        out.put("created_at", isoDatetime(g(row, "created_at")).orElse(null));
        out.put("updated_at", isoDatetime(g(row, "updated_at")).orElse(null));
        out.put("expires_at", isoDatetime(g(row, "expires_at")).orElse(null));
        // Lists need it too: the frontend renders a localised title from business type + apply_data.
        out.put("apply_data", jsonValue(g(row, "apply_data"), new LinkedHashMap<String, Object>()));
        if (detail) {
            out.put("result_data", jsonValue(g(row, "result_data"), null));
            out.put("finished_at", isoDatetime(g(row, "finished_at")).orElse(null));
        }
        return out;
    }

    /**
     * Python {@code _is_todo_for_operator}: the operator is the designated approver and not the applicant.
     *
     * @param row order row
     * @param operatorId operator
     * @return whether the order is in the operator's to-do list
     */
    static boolean isTodoForOperator(Map<String, Object> row, String operatorId) {
        if (Objects.equals(g(row, "applicant_id"), operatorId)) {
            return false;
        }
        return strOrEmpty(g(row, "approver_id")).strip().equals(operatorId);
    }

    /**
     * Python {@code _order_search_blob}: order number / stored title / reason, plus the Chinese and English title
     * aliases of the business type (as shown by the frontend).
     *
     * @param row order row
     * @return lower-cased search text
     */
    static String orderSearchBlob(Map<String, Object> row) {
        List<String> parts = new ArrayList<>();
        parts.add(strOrEmpty(g(row, "order_num")));
        parts.add(strOrEmpty(g(row, "title")));
        parts.add(strOrEmpty(g(row, "reason")));
        String businessType = strOrEmpty(g(row, "business_type"));
        if (WORKSPACE_QUOTA_EXPAND.equals(businessType)) {
            parts.add("\u5de5\u4f5c\u533a\u6269\u5bb9");
            parts.add("Workspace expansion");
        } else if (SKILL_UPLOAD.equals(businessType)) {
            parts.add("\u4e0a\u4f20\u6280\u80fd");
            parts.add("Upload skill");
            Optional<Map<String, Object>> applyData = jsonDict(g(row, "apply_data"));
            if (applyData.isPresent()) {
                String skillName = strOrEmpty(applyData.get().get("skill_name")).strip();
                if (!skillName.isEmpty()) {
                    parts.add(skillName);
                }
            }
        }
        return String.join(" ", parts).toLowerCase(Locale.ROOT);
    }

    /**
     * Python {@code _filter_orders_by_search}: case-insensitive substring match on {@link #orderSearchBlob}.
     *
     * @param rows order rows
     * @param search search text or null
     * @return matching rows (the input list when the search is blank)
     */
    static List<Map<String, Object>> filterOrdersBySearch(List<Map<String, Object>> rows, String search) {
        String needle = search == null ? "" : search.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return rows;
        }
        List<Map<String, Object>> matched = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (orderSearchBlob(row).contains(needle)) {
                matched.add(row);
            }
        }
        return matched;
    }

    // ------------------------------------------------------------------ transactions

    /**
     * Python {@code _is_retryable_transaction_error}: recognises retryable transaction conflicts returned by the
     * database for concurrent submissions.
     *
     * @param original driver exception
     * @return whether the transaction may be retried
     */
    static boolean isRetryableTransactionError(SQLException original) {
        String sqlstate = original.getSQLState();
        if (sqlstate != null && RETRYABLE_SQLSTATES.contains(sqlstate)) {
            // Serialization failure / deadlock.
            return true;
        }
        if (RETRYABLE_ERRNOS.contains(original.getErrorCode())) {
            // MySQL lock wait timeout / deadlock.
            return true;
        }
        String message = String.valueOf(original.getMessage()).toLowerCase(Locale.ROOT);
        return message.contains("database is locked") || message.contains("database table is locked");
    }
}
