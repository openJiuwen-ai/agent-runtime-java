/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of foundation/audit/attributes.py: assembles the OTEL LogRecord attributes according to the
 * format field list.
 *
 * @since 2026-12-18
 */
public final class Attributes {
    private static final Logger LOG = LoggerFactory.getLogger(Attributes.class);

    private static final String AUDIT_PACKAGE_PREFIX = "com.openjiuwen.runtime.foundation.audit";

    /** Bridge keys that only map inputs and must never be written out under their own name. */
    private static final Set<String> BRIDGE_ALIAS_KEYS = Set.of(
        "audit_type",
        "submdl",
        "proc",
        "session_id",
        "request_id",
        "user_id",
        "bot_id",
        "group_id",
        "channel_id",
        "outcome");

    /** Bridge key in extra -> canonical field (filled only while the canonical field is a placeholder). */
    private static final Map<String, String> BRIDGE_TO_CANONICAL = Map.of(
        "session_id", "trace_id",
        "request_id", "txn_seq",
        "user_id", "UID");

    /** Required fields that are often legitimately a placeholder in this phase: no warning for them. */
    private static final Set<String> PLACEHOLDER_OK_REQUIRED = Set.of(
        "UID", "CUSTID", "SRCIP", "DSTIP", "timestamp", "level");

    private Attributes() {
    }

    /**
     * Walks the stack and returns {@code Class.method:line} of the first frame outside the audit
     * package (Python: {@code module.function:line} skipping this package's frames).
     *
     * @return caller text or the default placeholder
     */
    public static String captureCaller() {
        return captureCaller(List.of(AUDIT_PACKAGE_PREFIX));
    }

    /**
     * Same as {@link #captureCaller()} with custom skipped prefixes.
     *
     * @param skipPrefixes class-name prefixes to skip
     * @return caller text or the default placeholder
     */
    public static String captureCaller(List<String> skipPrefixes) {
        Optional<String> found = StackWalker.getInstance().walk(frames -> frames
            .filter(frame -> skipPrefixes.stream().noneMatch(prefix -> frame.getClassName().startsWith(prefix)))
            .findFirst()
            .map(frame -> {
                String className = frame.getClassName();
                String shortName = className.isEmpty()
                    ? "<unknown>" : className.substring(className.lastIndexOf('.') + 1);
                return shortName + "." + frame.getMethodName() + ":" + frame.getLineNumber();
            }));
        return found.orElse(Constants.PLACEHOLDER_DEFAULT);
    }

    private static String stringify(Object value, String placeholder) {
        if (value == null) {
            return placeholder;
        }
        String text = value instanceof String ? (String) value : PyCoerce.str(value);
        if (text.isEmpty()) {
            return placeholder;
        }
        return text;
    }

    private static String truncate(String value, int maxLen) {
        if (maxLen <= 0 || value.codePointCount(0, value.length()) <= maxLen) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, maxLen));
    }

    private static String tidString() {
        return "tid-" + Long.toHexString(Thread.currentThread().getId());
    }

    /**
     * Builds the attributes with default options (local clock, captured caller).
     *
     * @param snapshot configuration snapshot
     * @param eventType {@code UA} or {@code EVT}
     * @param level normalized level
     * @param fields explicit fields (Python {@code **fields}), may be {@code null}
     * @return ordered attribute map
     */
    public static Map<String, String> buildAuditAttributes(
        AuditSnapshot snapshot, String eventType, String level, Map<String, ?> fields) {
        return buildAuditAttributes(snapshot, eventType, level, fields, AttributeOptions.DEFAULT);
    }

    /**
     * Merges configuration / automatic fields / context variables / explicit arguments, then filters
     * by format.
     *
     * <p>Priority: explicit fields &gt; context variables &gt; automatic / configuration. CUSTID is
     * always the placeholder (the fixed {@code -} semantics of this phase are expressed by the
     * placeholder). UID comes only from an explicit value (including {@code system}) or the
     * user_id context variable; otherwise it is the placeholder.
     *
     * @param snapshot configuration snapshot
     * @param eventType {@code UA} or {@code EVT}
     * @param level normalized level
     * @param fields explicit fields, may be {@code null}
     * @param options clock / caller overrides
     * @return ordered attribute map
     */
    public static Map<String, String> buildAuditAttributes(
        AuditSnapshot snapshot, String eventType, String level, Map<String, ?> fields, AttributeOptions options) {
        FormatSpec fmt = snapshot.format();
        String placeholder = fmt.placeholder() == null || fmt.placeholder().isEmpty()
            ? Constants.PLACEHOLDER_DEFAULT : fmt.placeholder();
        int maxLen = snapshot.attributeValueMaxLength() != 0
            ? snapshot.attributeValueMaxLength() : Constants.ATTRIBUTE_VALUE_MAX_LENGTH_DEFAULT;
        Map<String, Object> explicit = fields == null ? new LinkedHashMap<>() : new LinkedHashMap<>(fields);
        Map<String, String> ctx = Context.getAuditContext();
        AttributeOptions opts = options == null ? AttributeOptions.DEFAULT : options;
        LocalClock timeSource = opts.clock() != null ? opts.clock() : new LocalClock();

        Map<String, Object> merged = new LinkedHashMap<>();

        // Injected from configuration.
        merged.put("schema_version", fmt.schemaVersion());
        merged.put("data_center", snapshot.identity().dataCenter());
        merged.put("system_code", snapshot.identity().systemCode());
        merged.put("node", snapshot.identity().node());

        // Automatic.
        merged.put("timestamp", Clock.formatTimestamp(timeSource.now(), fmt.timestampFormat()));
        merged.put("level", level);
        merged.put("pid", String.valueOf(ProcessHandle.current().pid()));
        merged.put("tid", tidString());
        merged.put("caller", opts.caller() != null ? opts.caller() : captureCaller());

        // Context variables.
        putIfNotEmpty(merged, "trace_id", ctx.get("session_id"));
        putIfNotEmpty(merged, "txn_seq", ctx.get("request_id"));
        putIfNotEmpty(merged, "UID", ctx.get("user_id"));
        putIfNotEmpty(merged, "SRCIP", ctx.get("src_ip"));
        putIfNotEmpty(merged, "DSTIP", ctx.get("dst_ip"));

        // Explicit overrides (including UID=system); CUSTID is always the placeholder in this phase
        // and cannot be overridden.
        for (Map.Entry<String, Object> entry : explicit.entrySet()) {
            String key = entry.getKey();
            if (Constants.EVENT_TYPE_ATTR.equals(key) || "CUSTID".equals(key)) {
                continue;
            }
            merged.put(key, entry.getValue());
        }
        merged.put("CUSTID", placeholder);

        // Design section 6.4: session_id -> trace_id, request_id -> txn_seq (explicit arguments and
        // context variables share the same source).
        applySessionRequestMapping(merged, placeholder);

        // Filter by format and fill placeholders.
        Map<String, String> attributes = new LinkedHashMap<>();
        for (String name : fmt.enabledFields()) {
            attributes.put(name, truncate(stringify(merged.get(name), placeholder), maxLen));
        }

        // event_type is always written.
        attributes.put(Constants.EVENT_TYPE_ATTR, eventType);

        warnMissingRequired(fmt.requiredFields(), attributes, eventType, placeholder);
        mergeExtraAttributes(attributes, explicit, maxLen, placeholder);
        return attributes;
    }

    private static void putIfNotEmpty(Map<String, Object> merged, String key, String value) {
        if (value != null && !value.isEmpty()) {
            merged.put(key, value);
        }
    }

    private static boolean isBlankOrPlaceholder(Object value, String placeholder) {
        if (value == null) {
            return true;
        }
        String text = (value instanceof String ? (String) value : PyCoerce.str(value)).strip();
        return text.isEmpty() || text.equals(placeholder);
    }

    /**
     * Without trace_id/txn_seq, back-fill them from session_id/request_id (design section 6.4).
     */
    private static void applySessionRequestMapping(Map<String, Object> merged, String placeholder) {
        if (isBlankOrPlaceholder(merged.get("trace_id"), placeholder)) {
            Object sid = merged.get("session_id");
            if (!isBlankOrPlaceholder(sid, placeholder)) {
                merged.put("trace_id", sid);
            }
        }
        if (isBlankOrPlaceholder(merged.get("txn_seq"), placeholder)) {
            Object rid = merged.get("request_id");
            if (!isBlankOrPlaceholder(rid, placeholder)) {
                merged.put("txn_seq", rid);
            }
        }
    }

    /**
     * Merges the {@code extra} mapping of a logging call (alias bridge keys are not written under
     * their own name).
     */
    private static void mergeExtraAttributes(
        Map<String, String> attributes, Map<String, Object> fields, int maxLen, String placeholder) {
        Object extra = fields.get("extra");
        if (!(extra instanceof Map)) {
            return;
        }
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) extra).entrySet()) {
            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            String key = entry.getKey() instanceof String ? (String) entry.getKey() : PyCoerce.str(entry.getKey());
            String text = stringify(value, "");
            if (text.isEmpty() || text.equals(placeholder)) {
                continue;
            }
            // Bridge keys: map to the canonical field, then drop the original name (avoid leaking
            // session_id/request_id into the attributes).
            if (BRIDGE_ALIAS_KEYS.contains(key)) {
                String canonical = BRIDGE_TO_CANONICAL.get(key);
                if (canonical != null && isBlankOrPlaceholder(attributes.get(canonical), placeholder)) {
                    attributes.put(canonical, truncate(text, maxLen));
                }
                continue;
            }
            // May overwrite a placeholder already written by the format (for example COST=-), but
            // keeps a non-empty business value.
            String existing = attributes.get(key);
            if (existing != null && !isBlankOrPlaceholder(existing, placeholder)) {
                continue;
            }
            attributes.put(key, truncate(text, maxLen));
        }
    }

    /**
     * Logs a warning when required fields are missing or business-critical fields are still the
     * placeholder; the caller still emits.
     */
    private static void warnMissingRequired(
        List<String> requiredFields, Map<String, String> attributes, String eventType, String placeholder) {
        List<String> missing = new ArrayList<>();

        for (String name : requiredFields) {
            if (!attributes.containsKey(name)) {
                missing.add(name);
            }
        }

        if (Constants.KEYWORD_UA.equals(eventType)) {
            if (attributes.getOrDefault("UA", placeholder).equals(placeholder)) {
                missing.add("UA");
            }
        } else if (Constants.KEYWORD_EVT.equals(eventType)) {
            if (attributes.getOrDefault("EVT", placeholder).equals(placeholder)) {
                missing.add("EVT");
            }
        } else {
            LOG.debug("audit event_type {} has no keyword body field", eventType);
        }

        for (String name : requiredFields) {
            if (PLACEHOLDER_OK_REQUIRED.contains(name) || "UA".equals(name) || "EVT".equals(name)) {
                continue;
            }
            if (attributes.getOrDefault(name, placeholder).equals(placeholder)) {
                missing.add(name);
            }
        }

        if (missing.isEmpty()) {
            return;
        }
        Set<String> ordered = new LinkedHashSet<>(missing);
        LOG.warn("audit required fields missing or placeholder: {} (event_type={})", String.join(", ", ordered),
            eventType);
    }
}
