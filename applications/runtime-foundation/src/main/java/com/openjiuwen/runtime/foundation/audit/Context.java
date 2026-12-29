/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.audit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of foundation/audit/context.py: request-scoped context variables plus the session routing
 * registry.
 *
 * <p>Python keyword arguments are passed as a map keyed by the Python parameter names
 * ({@code session_id}, {@code request_id}, {@code user_id}, {@code src_ip}, {@code dst_ip},
 * {@code group_id}, {@code bot_id}, {@code channel_id}); absent or {@code null} entries mean "not
 * passed". Unknown keys are rejected like Python rejects unexpected keyword arguments.
 *
 * @since 2026-12-18
 */
public final class Context {
    private static final AuditContextVar SESSION_ID = new AuditContextVar("audit_session_id");

    private static final AuditContextVar REQUEST_ID = new AuditContextVar("audit_request_id");

    private static final AuditContextVar USER_ID = new AuditContextVar("audit_user_id");

    private static final AuditContextVar SRC_IP = new AuditContextVar("audit_src_ip");

    private static final AuditContextVar DST_IP = new AuditContextVar("audit_dst_ip");

    private static final AuditContextVar GROUP_ID = new AuditContextVar("audit_group_id");

    private static final AuditContextVar BOT_ID = new AuditContextVar("audit_bot_id");

    private static final AuditContextVar CHANNEL_ID = new AuditContextVar("audit_channel_id");

    private static final Set<String> AUDIT_KEYS = Set.of(
        "session_id", "request_id", "user_id", "src_ip", "dst_ip", "group_id", "bot_id", "channel_id");

    private static final Set<String> REQUEST_KEYS = Set.of(
        "user_id", "session_id", "request_id", "group_id", "bot_id", "channel_id", "srcip", "dstip",
        "src_ip", "dst_ip");

    private static final Set<String> ROUTING_KEYS = Set.of(
        "session_id", "user_id", "request_id", "group_id", "bot_id", "channel_id");

    private static final int ROUTING_BY_SESSION_CAP = 512;

    private static final Map<String, Map<String, String>> ROUTING_BY_SESSION = new LinkedHashMap<>();

    private static final Map<String, AuditContextVar> RESET_MAPPING = Map.of(
        "session_id", SESSION_ID,
        "request_id", REQUEST_ID,
        "user_id", USER_ID,
        "src_ip", SRC_IP,
        "dst_ip", DST_IP,
        "group_id", GROUP_ID,
        "bot_id", BOT_ID,
        "channel_id", CHANNEL_ID,
        "srcip", SRC_IP,
        "dstip", DST_IP);

    private Context() {
    }

    /**
     * Writes the context variables at request entry; returns tokens to reset in {@code finally}.
     *
     * @param values Python keyword arguments (see class doc); {@code null} values are skipped
     * @return the tokens of the variables that were set
     */
    public static AuditContextTokens bindAuditContext(Map<String, String> values) {
        checkKeys(values, AUDIT_KEYS, "bind_audit_context");
        return new AuditContextTokens(
            setIfPresent(SESSION_ID, values.get("session_id")),
            setIfPresent(REQUEST_ID, values.get("request_id")),
            setIfPresent(USER_ID, values.get("user_id")),
            setIfPresent(SRC_IP, values.get("src_ip")),
            setIfPresent(DST_IP, values.get("dst_ip")),
            setIfPresent(GROUP_ID, values.get("group_id")),
            setIfPresent(BOT_ID, values.get("bot_id")),
            setIfPresent(CHANNEL_ID, values.get("channel_id")));
    }

    private static ContextToken setIfPresent(AuditContextVar var, String value) {
        return value == null ? null : var.set(value);
    }

    private static void checkKeys(Map<String, String> values, Set<String> allowed, String function) {
        for (String key : values.keySet()) {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException(function + "() got an unexpected keyword argument '" + key + "'");
            }
        }
    }

    /**
     * Restores the variables captured in the tokens; {@code null} is a no-op.
     *
     * @param tokens tokens from {@link #bindAuditContext(Map)}
     */
    public static void resetAuditContext(AuditContextTokens tokens) {
        if (tokens == null) {
            return;
        }
        resetIfPresent(SESSION_ID, tokens.sessionId());
        resetIfPresent(REQUEST_ID, tokens.requestId());
        resetIfPresent(USER_ID, tokens.userId());
        resetIfPresent(SRC_IP, tokens.srcIp());
        resetIfPresent(DST_IP, tokens.dstIp());
        resetIfPresent(GROUP_ID, tokens.groupId());
        resetIfPresent(BOT_ID, tokens.botId());
        resetIfPresent(CHANNEL_ID, tokens.channelId());
    }

    private static void resetIfPresent(AuditContextVar var, ContextToken token) {
        if (token != null) {
            var.reset(token);
        }
    }

    /**
     * Test helper: sets every context variable back to {@code null}.
     */
    public static void clearAuditContext() {
        for (AuditContextVar var : List.of(SESSION_ID, REQUEST_ID, USER_ID, SRC_IP, DST_IP, GROUP_ID, BOT_ID,
            CHANNEL_ID)) {
            var.set(null);
        }
    }

    /**
     * Snapshot of the current context variables (unset keys map to {@code null}).
     *
     * @return ordered mapping of the eight keys
     */
    public static Map<String, String> getAuditContext() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("session_id", SESSION_ID.get());
        out.put("request_id", REQUEST_ID.get());
        out.put("user_id", USER_ID.get());
        out.put("src_ip", SRC_IP.get());
        out.put("dst_ip", DST_IP.get());
        out.put("group_id", GROUP_ID.get());
        out.put("bot_id", BOT_ID.get());
        out.put("channel_id", CHANNEL_ID.get());
        return out;
    }

    /**
     * Snapshot of the non-empty context variables (aligned with the second-version
     * {@code audit_context_snapshot}).
     *
     * @return ordered mapping without empty values
     */
    public static Map<String, String> auditContextSnapshot() {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : getAuditContext().entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    /**
     * Second-version alias of {@link #bindAuditContext(Map)}; also accepts {@code srcip} /
     * {@code dstip}, which lose to {@code src_ip} / {@code dst_ip} when both are given.
     *
     * @param values Python keyword arguments
     * @return the tokens
     */
    public static AuditContextTokens bindRequestContext(Map<String, String> values) {
        checkKeys(values, REQUEST_KEYS, "bind_request_context");
        Map<String, String> mapped = new LinkedHashMap<>();
        mapped.put("session_id", values.get("session_id"));
        mapped.put("request_id", values.get("request_id"));
        mapped.put("user_id", values.get("user_id"));
        mapped.put("src_ip", values.get("src_ip") != null ? values.get("src_ip") : values.get("srcip"));
        mapped.put("dst_ip", values.get("dst_ip") != null ? values.get("dst_ip") : values.get("dstip"));
        mapped.put("group_id", values.get("group_id"));
        mapped.put("bot_id", values.get("bot_id"));
        mapped.put("channel_id", values.get("channel_id"));
        return bindAuditContext(mapped);
    }

    /**
     * Second-version alias of {@link #resetAuditContext(AuditContextTokens)}.
     *
     * @param tokens tokens, may be {@code null}
     */
    public static void resetRequestContext(AuditContextTokens tokens) {
        resetAuditContext(tokens);
    }

    /**
     * Second-version alias accepting the older dict form {@code field -> token}
     * ({@code srcip}/{@code dstip} accepted); unknown fields are ignored.
     *
     * @param tokens token map, may be {@code null}
     */
    public static void resetRequestContext(Map<String, ContextToken> tokens) {
        if (tokens == null) {
            return;
        }
        for (Map.Entry<String, ContextToken> entry : tokens.entrySet()) {
            AuditContextVar var = RESET_MAPPING.get(entry.getKey());
            if (var != null) {
                var.reset(entry.getValue());
            }
        }
    }

    /**
     * Binds the context variables and records the session in the routing registry (fallback across
     * tasks/threads). Empty strings count as "not passed" for the context variables.
     *
     * @param values Python keyword arguments session_id, user_id, request_id, group_id, bot_id,
     *               channel_id (absent means {@code ""})
     */
    public static void bindRouting(Map<String, String> values) {
        checkKeys(values, ROUTING_KEYS, "bind_routing");
        String sessionId = orEmpty(values.get("session_id"));
        String userId = orEmpty(values.get("user_id"));
        String requestId = orEmpty(values.get("request_id"));
        String groupId = orEmpty(values.get("group_id"));
        String botId = orEmpty(values.get("bot_id"));
        String channelId = orEmpty(values.get("channel_id"));
        Map<String, String> bind = new LinkedHashMap<>();
        bind.put("user_id", emptyToNull(userId));
        bind.put("session_id", emptyToNull(sessionId));
        bind.put("request_id", emptyToNull(requestId));
        bind.put("group_id", emptyToNull(groupId));
        bind.put("bot_id", emptyToNull(botId));
        bind.put("channel_id", emptyToNull(channelId));
        bindRequestContext(bind);
        if (sessionId.isEmpty()) {
            return;
        }
        Map<String, String> ctx = new LinkedHashMap<>();
        ctx.put("session_id", sessionId);
        ctx.put("user_id", userId);
        ctx.put("request_id", requestId);
        ctx.put("group_id", groupId);
        ctx.put("bot_id", botId);
        ctx.put("channel_id", channelId);
        synchronized (ROUTING_BY_SESSION) {
            if (ROUTING_BY_SESSION.size() >= ROUTING_BY_SESSION_CAP && !ROUTING_BY_SESSION.containsKey(sessionId)) {
                // Evict the oldest half (insertion order), like the Python dict slice.
                List<String> stale = new ArrayList<>(ROUTING_BY_SESSION.keySet())
                    .subList(0, ROUTING_BY_SESSION.size() / 2);
                for (String key : List.copyOf(stale)) {
                    ROUTING_BY_SESSION.remove(key);
                }
            }
            ROUTING_BY_SESSION.put(sessionId, ctx);
        }
    }

    /**
     * Looks up the routing context recorded for a session.
     *
     * @param sessionId session id
     * @return a copy of the recorded context, empty when unknown or blank
     */
    public static Map<String, String> lookupRouting(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return new LinkedHashMap<>();
        }
        synchronized (ROUTING_BY_SESSION) {
            Map<String, String> found = ROUTING_BY_SESSION.get(sessionId);
            return found == null ? new LinkedHashMap<>() : new LinkedHashMap<>(found);
        }
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String emptyToNull(String value) {
        return value.isEmpty() ? null : value;
    }
}
