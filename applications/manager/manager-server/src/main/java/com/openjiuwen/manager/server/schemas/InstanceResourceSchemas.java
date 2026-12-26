/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.infrastructure.ResourceId;

import java.util.ArrayList;
import java.util.List;

/**
 * Port of manager_server/schemas/instance_resource_schemas.py (module-level type aliases).
 *
 * <p>Request bodies of the instance resource module ({@code instance_agent_resource} /
 * {@code instance_service_resource}) live in their own records; this class holds the Python {@code Annotated}
 * aliases as helpers used by their compact constructors:
 * <ul>
 *   <li>{@code MatchExprField} → {@link #validateMatchExprs(List)} ({@code validate_match_expr} on each item);</li>
 *   <li>{@code AgentMatchExprField} → {@link #validateAgentMatchExprs(List)}
 *       ({@code validate_agent_resource_match_expr}: only {@code user_id} / {@code group_id}, no {@code bot_id});</li>
 *   <li>{@code OptionalResourceId} → {@link #normalizeResourceId(String)}: optional, blank means "server
 *       generates"; non-blank must match {@code [A-Za-z0-9_-]{1,100}} (same as the frontend);</li>
 *   <li>Pydantic {@code datetime} parsing → {@link CommonSchemas.LenientDateTimeDeserializer} (shared with the
 *       other request models of this package).</li>
 * </ul>
 * Validation failures throw {@link IllegalArgumentException} with the Python {@code ValueError} message.
 *
 * @since 2026-12-18
 */
public final class InstanceResourceSchemas {
    private InstanceResourceSchemas() {
    }

    /**
     * Applies {@code validate_match_expr} to every item ({@code list[MatchExprField]}).
     *
     * @param exprs raw items, may be null (then the {@code @NotNull} constraint reports it)
     * @return normalized items, or null when the input is null
     */
    public static List<Object> validateMatchExprs(List<Object> exprs) {
        if (exprs == null) {
            return exprs;
        }
        List<Object> out = new ArrayList<>(exprs.size());
        for (Object expr : exprs) {
            out.add(MatchExpr.validateMatchExpr(expr));
        }
        return out;
    }

    /**
     * Applies {@code validate_agent_resource_match_expr} to every item ({@code list[AgentMatchExprField]}).
     *
     * @param exprs raw items, may be null (then the {@code @NotNull} constraint reports it)
     * @return normalized items, or null when the input is null
     */
    public static List<Object> validateAgentMatchExprs(List<Object> exprs) {
        if (exprs == null) {
            return exprs;
        }
        List<Object> out = new ArrayList<>(exprs.size());
        for (Object expr : exprs) {
            out.add(MatchExpr.validateAgentResourceMatchExpr(expr));
        }
        return out;
    }

    /**
     * {@code OptionalResourceId}: delegates to {@code normalize_optional_resource_id}.
     *
     * @param value raw value
     * @return normalized id, or null when blank (the server generates one)
     */
    public static String normalizeResourceId(String value) {
        return ResourceId.normalizeOptionalResourceId(value);
    }
}
