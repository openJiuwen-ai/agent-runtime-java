/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Port of agent_runtime/session_manager/routing.py.
 *
 * <p>One delivered scope: scope_id / index / referenced template / routing_rules expression.
 *
 * <p>{@code expr} is the storage carrier on the wire, in the DB and in the snapshot (the original string;
 * empty means wildcard); {@code rule} is its parse product ({@code null} for the wildcard). The constructing
 * side (the parse entry point) guarantees that both agree. {@code expiresAt} controls activation: an expired
 * scope takes part in neither matching nor pre-warming. Lifecycle = <b>existence + expires_at</b>
 * (2026-09-drop-enabled-fields): the natural way to switch a scope "off" is to delete it from the payload
 * (diffusion step 3, graceful drain); the boolean switch has been removed.
 *
 * @param scopeId scope id (matches {@link Routing#SCOPE_ID_RE})
 * @param index match order (ascending), ties broken by scope id
 * @param templateId referenced template id
 * @param expr original routing_rules string; empty for the wildcard scope
 * @param rule parsed expression tree, or {@code null} for the wildcard scope
 * @param expiresAt naive UTC expiry, or {@code null} for "never expires"
 * @param data free-form scope data object, or {@code null}
 * @since 2026-12-18
 */
public record RoutingScopeDef(
        String scopeId,
        int index,
        String templateId,
        String expr,
        BoolNode rule,
        LocalDateTime expiresAt,
        Map<String, Object> data) {

    /**
     * Canonical constructor.
     *
     * @param scopeId scope id
     * @param index match order
     * @param templateId referenced template id
     * @param expr original expression string
     * @param rule parsed rule or null
     * @param expiresAt expiry or null
     * @param data scope data or null
     */
    public RoutingScopeDef {
        Objects.requireNonNull(scopeId, "scopeId");
        Objects.requireNonNull(templateId, "templateId");
        Objects.requireNonNull(expr, "expr");
    }

    /**
     * Convenience constructor without expiry and data (Python defaults {@code expires_at=None},
     * {@code data=None}).
     *
     * @param scopeId scope id
     * @param index match order
     * @param templateId referenced template id
     * @param expr original expression string
     * @param rule parsed rule or null
     */
    public RoutingScopeDef(String scopeId, int index, String templateId, String expr, BoolNode rule) {
        this(scopeId, index, templateId, expr, rule, null, null);
    }

    /**
     * Active only while not expired ({@code expires_at=None} means never expires), evaluated at the current
     * UTC time.
     *
     * @return true when the scope is active now
     */
    public boolean isActive() {
        return isActive(null);
    }

    /**
     * Active only while not expired ({@code expires_at=None} means never expires).
     *
     * @param now naive UTC reference time; {@code null} means the current UTC time
     * @return true when {@code expiresAt} is null or after {@code now}
     */
    public boolean isActive(LocalDateTime now) {
        if (expiresAt == null) {
            return true;
        }
        LocalDateTime current = now != null ? now : LocalDateTime.now(Clock.systemUTC());
        return expiresAt.isAfter(current);
    }

    /**
     * Empty expression = wildcard; otherwise evaluates the expression tree. A null id is treated as ""
     * (defensive).
     *
     * @param userId user id, may be null
     * @param groupId group id, may be null
     * @param botId bot id, may be null
     * @return true when the scope matches
     */
    public boolean matches(String userId, String groupId, String botId) {
        if (rule == null) {
            return true;
        }
        Map<String, String> attrs = new HashMap<>(4);
        attrs.put("user_id", userId == null ? "" : userId);
        attrs.put("group_id", groupId == null ? "" : groupId);
        attrs.put("bot_id", botId == null ? "" : botId);
        return rule.matches(attrs);
    }

    /**
     * Wire format view (shared by /visualization and snapshot serialisation).
     *
     * @return ordered map with {@code scope_id}, {@code index}, {@code template_id}, {@code routing_rules},
     *         {@code expires_at} (Python {@code isoformat()} or null) and {@code data}
     */
    public Map<String, Object> toPayload() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope_id", scopeId);
        out.put("index", index);
        out.put("template_id", templateId);
        out.put("routing_rules", expr);
        out.put("expires_at", expiresAt != null ? Routing.isoformat(expiresAt) : null);
        out.put("data", data);
        return out;
    }
}
