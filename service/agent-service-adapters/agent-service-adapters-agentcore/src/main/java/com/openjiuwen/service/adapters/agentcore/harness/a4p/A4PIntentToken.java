/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Intent token issuance and verification, ported from Python {@code a4p.intent.token}.
 *
 * @since 2026-12-30
 */
public final class A4PIntentToken {
    /** Token type. */
    public static final String TYPE = "a4p/v1/intent-token";

    /** Token signature algorithm. */
    public static final String SIGN_ALG = "EdDSA";

    /** Base key id prefix. */
    public static final String KEY_ID = "server#intent-token-v1";

    private static final SecureRandom RANDOM = new SecureRandom();

    private A4PIntentToken() {
    }

    /**
     * Issues a token from a verified or pending mandate.
     *
     * @param mandate signed mandate
     * @param userId token user id
     * @param clock clock
     * @return issued token
     */
    public static Map<String, Object> issue(Map<String, Object> mandate, String userId, Clock clock) {
        Map<String, Object> normalized = A4PIntentMandate.normalize(mandate);
        String mandateId = A4PJson.text(normalized.get("mandateId")).strip();
        if (mandateId.isEmpty()) {
            throw new A4PException("MANDATE_INVALID", "mandateId missing");
        }
        Map<String, Object> validTime = A4PJson.stringMap(normalized.get("validTime"));
        String expireAt = A4PJson.text(validTime.get("end")).strip();
        if (expireAt.isEmpty()) {
            throw new A4PException("MANDATE_INVALID", "mandate validTime.end missing");
        }
        byte[] tokenIdBytes = new byte[16];
        RANDOM.nextBytes(tokenIdBytes);
        byte[] nonceBytes = new byte[16];
        RANDOM.nextBytes(nonceBytes);
        Map<String, Object> subject = new LinkedHashMap<>();
        Map<String, Object> subjectRaw = A4PJson.stringMap(normalized.get("subject"));
        String subjectType = A4PJson.text(subjectRaw.get("type")).strip();
        subject.put("type", subjectType.isEmpty() ? "agent" : subjectType);
        subject.put("id", A4PJson.text(subjectRaw.get("id")).strip());
        if (subjectRaw.get("agentKey") instanceof Map<?, ?> agentKey) {
            subject.put("agentKey", A4PJson.copyMap(A4PJson.stringMap(agentKey)));
        }
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("id", userId == null || userId.isBlank() ? "user:unknown" : userId.strip());
        Map<String, Object> token = new LinkedHashMap<>();
        token.put("type", TYPE);
        token.put("tokenId", A4PJson.hex(tokenIdBytes));
        token.put("mandateId", mandateId);
        token.put("subject", subject);
        token.put("user", user);
        Map<String, Object> intentRaw = A4PJson.stringMap(normalized.get("intent"));
        token.put("intent", A4PScope.normalizeIntentScope(intentRaw));
        token.put("issuedAt", A4PIntentMandate.formatUtc(clock.instant()));
        token.put("expireAt", expireAt);
        token.put("nonce", A4PJson.base64Url(nonceBytes));
        token.put("signature", "");
        token.put("alg", SIGN_ALG);
        token.put("keyId", keyId(mandateId));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("scope", "server.intent_token");
        payload.put("token", corePayload(token));
        token.put("signature", A4PJson.signText(A4PJson.canonical(payload)));
        return token;
    }

    private static String keyId(String mandateId) {
        String normalized = mandateId == null ? "" : mandateId.strip();
        return normalized.isEmpty() ? KEY_ID : KEY_ID + ":" + normalized;
    }

    private static Map<String, Object> corePayload(Map<String, Object> token) {
        Map<String, Object> core = new LinkedHashMap<>();
        core.put("type", token.getOrDefault("type", ""));
        core.put("tokenId", token.getOrDefault("tokenId", ""));
        core.put("mandateId", token.getOrDefault("mandateId", ""));
        core.put("subject", token.getOrDefault("subject", Map.of()));
        core.put("user", token.getOrDefault("user", Map.of()));
        core.put("intent", A4PScope.normalizeIntentScope(token.get("intent")));
        core.put("issuedAt", token.getOrDefault("issuedAt", ""));
        core.put("expireAt", token.getOrDefault("expireAt", ""));
        core.put("nonce", token.getOrDefault("nonce", ""));
        return core;
    }

    /**
     * Verification result of a token.
     *
     * @param isValid whether valid
     * @param reason failure reason
     * @param code stable failure code
     * @param matchedScope matched scope and usage
     */
    public record Verification(boolean isValid, String reason, String code, Map<String, Object> matchedScope) {
        /**
         * Creates a failed result.
         *
         * @param reason reason
         * @param code code
         * @return failed result
         */
        public static Verification fail(String reason, String code) {
            return new Verification(false, reason, code, Map.of());
        }
    }

    /**
     * Verifies a token for an action and params.
     *
     * @param token token map
     * @param expected expected fields: action, params, agentId, userId, agentKeyId
     * @param usageStore usage store
     * @param clock clock
     * @return verification result
     */
    public static Verification verify(Map<String, Object> token, Map<String, Object> expected,
            A4PIntentTokenUsageStore usageStore, Clock clock) {
        Optional<Verification> formatFailure = checkTokenFormat(token);
        if (formatFailure.isPresent()) {
            return formatFailure.get();
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("scope", "server.intent_token");
        payload.put("token", corePayload(token));
        String signature = A4PJson.text(token.get("signature")).strip();
        if (!A4PJson.verifyText(A4PJson.canonical(payload), signature)) {
            return Verification.fail("Token signature invalid", "TOKEN_SIGNATURE_INVALID");
        }
        ExpireCheck expiry = checkExpiry(token, clock);
        if (expiry.failure().isPresent()) {
            return expiry.failure().get();
        }
        Optional<Verification> claimFailure = checkExpectedClaims(token, expected);
        if (claimFailure.isPresent()) {
            return claimFailure.get();
        }
        String action = A4PJson.text(expected == null ? null : expected.get("action"));
        Map<String, Object> params = expected == null ? Map.of()
                : A4PJson.stringMap(expected.get("params"));
        A4PScope.Match match = A4PScope.paramsMatchIntentScope(A4PJson.stringMap(token.get("intent")),
                action, params);
        if (!match.isValid()) {
            return Verification.fail(match.reason(), errorCode(match.reason(), "TOKEN"));
        }
        Map<String, Object> matched = new LinkedHashMap<>();
        matched.put("action", action);
        matched.put("params", A4PJson.copyMap(params));
        Optional<Verification> usageFailure = applyExecutionPolicy(token, expiry.instant(), usageStore, matched);
        if (usageFailure.isPresent()) {
            return usageFailure.get();
        }
        return new Verification(true, "", "", matched);
    }

    private static Optional<Verification> checkTokenFormat(Map<String, Object> token) {
        if (!TYPE.equals(token.get("type"))) {
            return Optional.of(Verification.fail("Invalid token type", "TOKEN_INVALID"));
        }
        String alg = A4PJson.text(token.get("alg")).strip();
        if (!SIGN_ALG.equals(alg)) {
            return Optional.of(Verification.fail(
                    "Token alg mismatch: expected '" + SIGN_ALG + "', got '" + alg + "'", "TOKEN_INVALID"));
        }
        String signature = A4PJson.text(token.get("signature")).strip();
        if (signature.isEmpty()) {
            return Optional.of(Verification.fail("Token signature missing", "TOKEN_SIGNATURE_INVALID"));
        }
        String mandateId = A4PJson.text(token.get("mandateId")).strip();
        if (mandateId.isEmpty()) {
            return Optional.of(Verification.fail("Token mandateId missing", "TOKEN_INVALID"));
        }
        String keyId = A4PJson.text(token.get("keyId")).strip();
        String expectedKeyId = keyId(mandateId);
        if (!expectedKeyId.equals(keyId)) {
            return Optional.of(Verification.fail(
                    "Token keyId mismatch: expected '" + expectedKeyId + "', got '" + keyId + "'",
                    "TOKEN_INVALID"));
        }
        return Optional.empty();
    }

    private static ExpireCheck checkExpiry(Map<String, Object> token, Clock clock) {
        String expireAt = A4PJson.text(token.get("expireAt")).strip();
        if (expireAt.isEmpty()) {
            return new ExpireCheck(Optional.of(Verification.fail("Token expireAt missing", "TOKEN_INVALID")),
                    Instant.EPOCH);
        }
        Instant expireInstant;
        try {
            expireInstant = A4PIntentMandate.parseUtc(expireAt);
        } catch (DateTimeException error) {
            return new ExpireCheck(Optional.of(
                    Verification.fail("Token expireAt format invalid", "TOKEN_INVALID")), Instant.EPOCH);
        }
        if (clock.instant().isAfter(expireInstant)) {
            return new ExpireCheck(Optional.of(Verification.fail("Token expired", "TOKEN_EXPIRED")),
                    Instant.EPOCH);
        }
        return new ExpireCheck(Optional.empty(), expireInstant);
    }

    private static Optional<Verification> checkExpectedClaims(Map<String, Object> token,
            Map<String, Object> expected) {
        Map<String, Object> subject = A4PJson.stringMap(token.get("subject"));
        String expectedAgentId = A4PJson.text(expected == null ? null : expected.get("agentId")).strip();
        if (!expectedAgentId.isEmpty()) {
            String actual = A4PJson.text(subject.get("id")).strip();
            if (!expectedAgentId.equals(actual)) {
                return Optional.of(Verification.fail("Token subject mismatch: expected '" + expectedAgentId
                        + "', got '" + actual + "'", "TOKEN_SCOPE_MISMATCH"));
            }
        }
        String expectedAgentKeyId = A4PJson.text(expected == null ? null : expected.get("agentKeyId")).strip();
        if (!expectedAgentKeyId.isEmpty()) {
            Map<String, Object> agentKey = A4PJson.stringMap(subject.get("agentKey"));
            String actual = A4PJson.text(agentKey.get("kid"));
            if (actual.isEmpty()) {
                actual = A4PJson.text(agentKey.get("keyId"));
            }
            actual = actual.strip();
            if (!expectedAgentKeyId.equals(actual)) {
                return Optional.of(Verification.fail("Token agent key mismatch: expected '"
                        + expectedAgentKeyId + "', got '" + actual + "'", "TOKEN_SCOPE_MISMATCH"));
            }
        }
        Map<String, Object> user = A4PJson.stringMap(token.get("user"));
        String expectedUserId = A4PJson.text(expected == null ? null : expected.get("userId")).strip();
        if (!expectedUserId.isEmpty()) {
            String actual = A4PJson.text(user.get("id")).strip();
            if (!expectedUserId.equals(actual)) {
                return Optional.of(Verification.fail("Token user mismatch: expected '" + expectedUserId
                        + "', got '" + actual + "'", "TOKEN_SCOPE_MISMATCH"));
            }
        }
        return Optional.empty();
    }

    private static Optional<Verification> applyExecutionPolicy(Map<String, Object> token, Instant expireInstant,
            A4PIntentTokenUsageStore usageStore, Map<String, Object> matched) {
        Map<String, Object> intent = A4PJson.stringMap(token.get("intent"));
        if (!(intent.get("executionPolicy") instanceof Map<?, ?> policy)) {
            return Optional.empty();
        }
        Object maxRaw = policy.get("maxExecutions");
        if (!(maxRaw instanceof Number maxNumber)) {
            return Optional.of(Verification.fail("Intent executionPolicy maxExecutions invalid", "TOKEN_INVALID"));
        }
        int maxExecutions = maxNumber.intValue();
        if (usageStore == null) {
            return Optional.of(Verification.fail(
                    "Intent token usage store unavailable", "TOKEN_USAGE_STORE_ERROR"));
        }
        try {
            A4PIntentTokenUsageStore.ConsumeResult consumed = usageStore.consume(
                    A4PJson.text(token.get("tokenId")).strip(), maxExecutions, expireInstant.getEpochSecond());
            if (!consumed.isConsumed()) {
                return Optional.of(Verification.fail(consumed.reason(), "TOKEN_USAGE_EXCEEDED"));
            }
            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put("executionsUsed", consumed.executionsUsed());
            usage.put("executionsLimit", maxExecutions);
            matched.put("usage", usage);
        } catch (A4PException error) {
            return Optional.of(Verification.fail(
                    "Intent token usage store unavailable", "TOKEN_USAGE_STORE_ERROR"));
        }
        return Optional.empty();
    }

    /**
     * Maps a failure reason to a stable code the way Python {@code error_code} does.
     *
     * @param reason failure reason
     * @param prefix code prefix
     * @return stable code
     */
    public static String errorCode(String reason, String prefix) {
        String lower = reason == null ? "" : reason.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("expired")) {
            return prefix + "_EXPIRED";
        }
        if (lower.contains("usage") || lower.contains("execution") || lower.contains("limit")) {
            return prefix + "_USAGE_EXCEEDED";
        }
        if (lower.contains("signature")) {
            return prefix + "_SIGNATURE_INVALID";
        }
        if (lower.contains("mismatch") || lower.contains("scope") || lower.contains("actions")
                || lower.contains("param")) {
            return prefix + "_SCOPE_MISMATCH";
        }
        return prefix + "_INVALID";
    }

    /**
     * Returns a non-secret token summary for a tool result.
     *
     * @param token issued token
     * @return summary map
     */
    public static Map<String, Object> summary(Map<String, Object> token) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("tokenId", token.get("tokenId"));
        summary.put("subject", A4PJson.copyMap(A4PJson.stringMap(token.get("subject"))));
        Map<String, Object> intentRaw = A4PJson.stringMap(token.get("intent"));
        List<Map<String, Object>> actions = cleanActions(intentRaw.get("actions"));
        Map<String, Object> intent = new LinkedHashMap<>(intentRaw);
        intent.put("actions", actions);
        summary.put("intent", intent);
        summary.put("expireAt", token.get("expireAt"));
        return summary;
    }

    private static List<Map<String, Object>> cleanActions(Object rawActions) {
        List<Map<String, Object>> actions = new ArrayList<>();
        if (!(rawActions instanceof List<?> list)) {
            return actions;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> action) {
                actions.add(withoutAllowExtra(action));
            }
        }
        return actions;
    }

    private static Map<String, Object> withoutAllowExtra(Map<?, ?> action) {
        Map<String, Object> cleaned = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : action.entrySet()) {
            if (!"allowExtraParams".equals(String.valueOf(entry.getKey()))) {
                cleaned.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return cleaned;
    }

    private record ExpireCheck(Optional<Verification> failure, Instant instant) {
    }
}
