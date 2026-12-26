/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import com.openjiuwen.manager.server.infrastructure.Utils;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of manager_server/core/quota/workspace_quota_usage.py (module-level functions and constants).
 *
 * <p>Workspace usage: pull the Gateway usage cache, write it to the Manager table, then query and return it. The
 * service class of the same Python module is {@link WorkspaceQuotaUsageService}.
 *
 * @since 2026-12-18
 */
public final class WorkspaceQuotaUsage {
    /** Gateway usage path. */
    static final String GATEWAY_PATH = "/api/v1/workspace-quota/usage";

    /** Page size used when scanning the usage table. */
    static final int PAGE = 500;

    /** Page size requested from the Gateway. */
    static final int GATEWAY_PAGE = 100;

    /** Valid usage statuses. */
    static final Set<String> VALID_STATUS = Set.of("ok", "warn", "block");

    /** Number of top consumers in the summary. */
    static final int SUMMARY_TOP = 10;

    private static final String SAFE_URL_CHARS = "_.-~";

    private WorkspaceQuotaUsage() {
    }

    /** Python {@code _as_int}: {@code int(value)}, or the default on TypeError/ValueError. */
    static long asInt(Object value, long defaultValue) {
        try {
            return WorkspaceQuotaPolicy.pyInt(value);
        } catch (IllegalArgumentException | IllegalStateException exc) {
            // Python: except (TypeError, ValueError) -> default.
            return defaultValue;
        }
    }

    /** Python {@code _as_int(value)} with the default 0. */
    static long asInt(Object value) {
        return asInt(value, 0L);
    }

    /** Python {@code _as_str}: the default for {@code None}, else {@code str(value)}. */
    static String asStr(Object value, String defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        return WorkspaceQuotaPolicy.pyStr(value);
    }

    /** Python {@code _as_str(value)} with the default "". */
    static String asStr(Object value) {
        return asStr(value, "");
    }

    /**
     * Python {@code _parse_reported_at}: datetimes pass through; ISO text is parsed ({@code Z} accepted); blank or
     * unparsable text yields the current UTC time.
     */
    static Object parseReportedAt(Object value) {
        if (value instanceof Temporal) {
            return value;
        }
        String text = asStr(value).strip();
        if (text.isEmpty()) {
            return Utils.utcNow();
        }
        if (text.endsWith("Z")) {
            text = text.substring(0, text.length() - 1) + "+00:00";
        }
        if (text.length() > 10 && text.charAt(10) == ' ') {
            text = text.substring(0, 10) + 'T' + text.substring(11);
        }
        try {
            return OffsetDateTime.parse(text);
        } catch (DateTimeParseException ignoredOffset) {
            // Not an aware datetime; try a naive one next (Python fromisoformat accepts both).
            try {
                return LocalDateTime.parse(text);
            } catch (DateTimeParseException ignoredLocal) {
                // Not a naive datetime either; a date-only value is midnight (Python fromisoformat).
                try {
                    return LocalDate.parse(text).atStartOfDay();
                } catch (DateTimeParseException exc) {
                    // Python: except ValueError -> utc_now().
                    return Utils.utcNow();
                }
            }
        }
    }

    /**
     * Usage status per design section 2.3: ok / warn / block. {@code limit_bytes=-1} means unlimited.
     *
     * @param usedBytes used bytes
     * @param limitBytes limit bytes
     * @param softPercent soft threshold percent
     * @param hardPercent hard threshold percent
     * @return ok, warn or block
     */
    static String usageStatus(long usedBytes, long limitBytes, long softPercent, long hardPercent) {
        if (limitBytes < 0) {
            return "ok";
        }
        if (limitBytes == 0) {
            return usedBytes > 0 ? "block" : "ok";
        }
        double soft = limitBytes * Math.max(softPercent, 0) / 100.0d;
        double hard = limitBytes * Math.max(hardPercent, 0) / 100.0d;
        if (usedBytes >= hard) {
            return "block";
        }
        if (usedBytes >= soft) {
            return "warn";
        }
        return "ok";
    }

    /** Python {@code _usage_dict}: the API/JSON shape of a usage row. */
    static Map<String, Object> usageDict(Map<String, ?> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cluster_id", asStr(WorkspaceQuotaPolicy.g(row, "cluster_id")));
        out.put("user_id", asStr(WorkspaceQuotaPolicy.g(row, "user_id")));
        out.put("group_id", asStr(WorkspaceQuotaPolicy.g(row, "group_id")));
        out.put("bot_id", asStr(WorkspaceQuotaPolicy.g(row, "bot_id")));
        out.put("used_bytes", asInt(WorkspaceQuotaPolicy.g(row, "used_bytes")));
        out.put("limit_bytes", asInt(WorkspaceQuotaPolicy.g(row, "limit_bytes")));
        out.put("source_policy_id", asStr(WorkspaceQuotaPolicy.g(row, "source_policy_id")));
        out.put("status", asStr(WorkspaceQuotaPolicy.g(row, "status"), "ok"));
        out.put("reported_at", WorkspaceQuotaPolicy.isoDatetime(WorkspaceQuotaPolicy.g(row, "reported_at")));
        return out;
    }

    static boolean matchesUsageSearch(Map<String, Object> item, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        String[] fields = {
            WorkspaceQuotaPolicy.strOrEmpty(item.get("user_id")),
            WorkspaceQuotaPolicy.strOrEmpty(item.get("group_id")),
            WorkspaceQuotaPolicy.strOrEmpty(item.get("bot_id")),
        };
        for (String field : fields) {
            if (field.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    static Map<String, Object> buildSummary(List<Map<String, Object>> rows) {
        int okCount = 0;
        int warnCount = 0;
        int blockCount = 0;
        long totalUsed = 0L;
        for (Map<String, Object> row : rows) {
            totalUsed += WorkspaceQuotaPolicy.pyInt(row.get("used_bytes"));
            Object status = row.get("status");
            if ("warn".equals(status)) {
                warnCount++;
            } else if ("block".equals(status)) {
                blockCount++;
            } else {
                okCount++;
            }
        }
        List<Map<String, Object>> sorted = new ArrayList<>(rows);
        sorted.sort(Comparator.<Map<String, Object>>comparingLong(
                item -> WorkspaceQuotaPolicy.pyInt(item.get("used_bytes"))).reversed());
        List<Map<String, Object>> topItems = new ArrayList<>();
        for (Map<String, Object> item : sorted.subList(0, Math.min(SUMMARY_TOP, sorted.size()))) {
            Map<String, Object> top = new LinkedHashMap<>();
            top.put("user_id", item.get("user_id"));
            top.put("group_id", item.get("group_id"));
            top.put("bot_id", item.get("bot_id"));
            top.put("used_bytes", item.get("used_bytes"));
            top.put("limit_bytes", item.get("limit_bytes"));
            top.put("status", item.get("status"));
            topItems.add(top);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subject_count", rows.size());
        out.put("total_used_bytes", totalUsed);
        out.put("ok_count", okCount);
        out.put("warn_count", warnCount);
        out.put("block_count", blockCount);
        out.put("top_items", topItems);
        return out;
    }

    /**
     * Python {@code urllib.parse.urlencode(params)} (with {@code quote_plus}): unreserved characters
     * {@code A-Za-z0-9_.-~} stay, spaces become {@code +}, everything else is percent-encoded as UTF-8.
     */
    static String urlencode(Map<String, ?> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, ?> entry : params.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(quotePlus(entry.getKey())).append('=')
                    .append(quotePlus(WorkspaceQuotaPolicy.pyStr(entry.getValue())));
        }
        return sb.toString();
    }

    private static String quotePlus(String text) {
        StringBuilder sb = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            boolean alnum = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
            if (alnum || (c < 0x80 && SAFE_URL_CHARS.indexOf(c) >= 0)) {
                sb.append((char) c);
            } else if (c == ' ') {
                sb.append('+');
            } else {
                sb.append('%').append(String.format(Locale.ROOT, "%02X", c));
            }
        }
        return sb.toString();
    }
}
