/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.memory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Request-scoped agent-memory 2.0 scope derived from a trusted tenant triple.
 *
 * <p>The runtime's {@code E2ARequestContext} owns the trusted headers. This value
 * only carries their normalized, policy-checked form between the server and the
 * memory adapter, keeping the common memory SPI free of E2A types.</p>
 *
 * @since 0.1.0
 */
public record TenantMemoryOptions(
        String org,
        String space,
        String user,
        String agent,
        String session
) {

    private static final int MAX_PART_LENGTH = 256;

    /** Default agent identifier used when the caller supplies no agent. */
    public static final String DEFAULT_AGENT = "main_agent";

    public TenantMemoryOptions {
        org = normalize(org, "org");
        space = normalize(space, "space");
        user = normalize(user, "user");
        agent = normalizeOptionalAgent(agent);
        session = session == null ? "" : session.strip();
    }

    /**
     * Creates an enterprise tenant scope.
     *
     * @param groupId organization identifier
     * @param botId project or space identifier
     * @param userId user identifier
     * @param agentId agent identifier
     * @param sessionId session identifier
     * @return checked tenant scope
     */
    public static TenantMemoryOptions from(
            String groupId,
            String botId,
            String userId,
            String agentId,
            String sessionId
    ) {
        TenantMemoryOptions options = new TenantMemoryOptions(groupId, botId, userId, agentId, sessionId);
        rejectReservedDefault(options.org(), "org");
        rejectReservedDefault(options.space(), "space");
        rejectReservedDefault(options.user(), "user");
        return options;
    }

    /**
     * Creates the scope of a personal installation. Agent-memory stores the default
     * personal project under the literal space {@code default}; the enterprise
     * {@link #from} path keeps rejecting that reserved word.
     *
     * @param org organization identifier
     * @param space personal project space
     * @param user user identifier
     * @param agentId agent identifier
     * @param sessionId session identifier
     * @return checked personal scope
     */
    public static TenantMemoryOptions personal(
            String org,
            String space,
            String user,
            String agentId,
            String sessionId
    ) {
        return new TenantMemoryOptions(
                normalizePersonal(org, "org"),
                normalizePersonal(space, "space"),
                normalizePersonal(user, "user"),
                normalizeOptionalAgent(agentId),
                sessionId
        );
    }

    /**
     * Converts the scope to the wire representation used by memory services.
     *
     * @return mutable wire scope map
     */
    public Map<String, Object> toWireScope() {
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("org", org);
        scope.put("space", space);
        scope.put("user", user);
        scope.put("agent", agent);
        scope.put("session", session);
        return scope;
    }

    private static String normalize(String value, String field) {
        String normalized = value == null ? "" : value.strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("tenant memory " + field + " must not be blank");
        }
        return validatePart(normalized, field);
    }

    private static void rejectReservedDefault(String normalized, String field) {
        if ("default".equalsIgnoreCase(normalized)) {
            throw new IllegalArgumentException("tenant memory " + field + " must not be default");
        }
    }

    private static String normalizePersonal(String value, String field) {
        String normalized = value == null ? "" : value.strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("tenant memory " + field + " must not be blank");
        }
        return validatePart(normalized, field);
    }

    private static String validatePart(String normalized, String field) {
        if (normalized.codePointCount(0, normalized.length()) > MAX_PART_LENGTH
                || !normalized.codePoints().allMatch(TenantMemoryOptions::isSafeChar)) {
            throw new IllegalArgumentException("tenant memory " + field + " is invalid");
        }
        return normalized;
    }

    private static String normalizeOptionalAgent(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_AGENT;
        }
        String normalized = value.strip();
        if (normalized.codePointCount(0, normalized.length()) > MAX_PART_LENGTH
                || !normalized.codePoints().allMatch(TenantMemoryOptions::isSafeChar)) {
            throw new IllegalArgumentException("tenant memory agent is invalid");
        }
        return normalized;
    }

    /**
     * Normalizes an agent identifier for a tenant scope.
     *
     * @param value raw agent identifier
     * @return normalized agent identifier
     */
    public static String normalizeAgentId(String value) {
        return normalizeOptionalAgent(value);
    }

    private static boolean isSafeChar(int codePoint) {
        // The trusted agent-memory authenticator accepts Unicode identifiers; only
        // control characters are excluded here so the Java side does not reject a
        // scope the tenant key and Python service accept
        return !Character.isISOControl(codePoint)
                && codePoint != 0x2028
                && codePoint != 0x2029;
    }
}
