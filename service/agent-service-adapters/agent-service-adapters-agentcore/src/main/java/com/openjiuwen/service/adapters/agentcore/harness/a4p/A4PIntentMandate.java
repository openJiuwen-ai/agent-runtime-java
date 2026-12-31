/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Intent mandate creation and verification, ported from Python {@code a4p.intent.mandate}.
 *
 * @since 2026-12-30
 */
public final class A4PIntentMandate {
    /** Mandate type. */
    public static final String TYPE = "a4p/v1/intent-mandate";

    /** Server signature algorithm. */
    public static final String SERVER_SIGN_ALGORITHM = "EdDSA";

    /** Server signature key id. */
    public static final String SERVER_KEY_ID = "server#intent-mandate-k1";

    /** Default validity of an intent mandate in seconds. */
    public static final int DEFAULT_VALIDITY_SECONDS = 3600;

    private static final DateTimeFormatter UTC_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(java.time.ZoneOffset.UTC);
    private static final DateTimeFormatter BEIJING_DISPLAY = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 北京时间")
            .withZone(ZoneId.of("Asia/Shanghai"));
    private static final SecureRandom RANDOM = new SecureRandom();

    private A4PIntentMandate() {
    }

    /**
     * Inputs used to create an intent mandate.
     *
     * @param server server id
     * @param agentId agent id
     * @param actions raw actions
     * @param executionPolicy optional execution policy
     * @param validitySeconds token validity seconds
     * @param agentPublicKey optional agent public key
     * @param isUserSignatureRequired whether a user signature is required
     * @param userSignatureMethod signature method when required
     * @param methodPolicy method policy when required
     */
    public record CreateSpec(String server, String agentId, Object actions, Object executionPolicy,
            int validitySeconds, Map<String, Object> agentPublicKey, boolean isUserSignatureRequired,
            String userSignatureMethod, Map<String, Object> methodPolicy) {
    }

    /**
     * Creates and signs an intent mandate.
     *
     * @param spec creation inputs
     * @param clock clock
     * @return signed mandate
     */
    public static Map<String, Object> create(CreateSpec spec, Clock clock) {
        String signatureMethod = spec.userSignatureMethod() == null ? "" : spec.userSignatureMethod().strip();
        if (spec.isUserSignatureRequired() && signatureMethod.isEmpty()) {
            throw new A4PException("MANDATE_INVALID", "userSignatureMethod missing");
        }
        List<Map<String, Object>> normalizedActions = A4PScope.normalizeActionSpecs(spec.actions());
        Map<String, Object> normalizedPolicy = A4PScope.normalizeExecutionPolicy(spec.executionPolicy());
        Instant now = clock.instant();
        String start = UTC_FORMAT.format(now);
        String end = UTC_FORMAT.format(now.plusSeconds(spec.validitySeconds()));
        Map<String, Object> mandate = buildMandate(
                new MandateParams(spec, normalizedActions, normalizedPolicy, start, end, signatureMethod));
        return signServerMandate(mandate);
    }

    private record MandateParams(CreateSpec spec, List<Map<String, Object>> normalizedActions,
            Map<String, Object> normalizedPolicy, String start, String end, String signatureMethod) {
    }

    private static Map<String, Object> buildMandate(MandateParams params) {
        CreateSpec spec = params.spec();
        Map<String, Object> subject = new LinkedHashMap<>();
        subject.put("type", "agent");
        subject.put("id", "agent:" + spec.agentId());
        if (spec.agentPublicKey() != null) {
            subject.put("agentKey", A4PJson.copyMap(spec.agentPublicKey()));
        }
        Map<String, Object> intent = new LinkedHashMap<>();
        intent.put("actions", params.normalizedActions());
        if (!params.normalizedPolicy().isEmpty()) {
            intent.put("executionPolicy", params.normalizedPolicy());
        }
        Map<String, Object> userAuthorization = new LinkedHashMap<>();
        if (spec.isUserSignatureRequired()) {
            userAuthorization.put("required", true);
            userAuthorization.put("signatureMethod", params.signatureMethod());
            userAuthorization.put("methodPolicy", spec.methodPolicy() == null
                    ? Map.of() : A4PJson.copyMap(spec.methodPolicy()));
        } else {
            userAuthorization.put("required", false);
        }
        Map<String, Object> mandate = new LinkedHashMap<>();
        mandate.put("type", TYPE);
        mandate.put("mandateId", "mdt_" + A4PJson.base64Url(randomBytes(32)));
        mandate.put("server", spec.server());
        mandate.put("subject", subject);
        mandate.put("intent", intent);
        Map<String, Object> validTime = new LinkedHashMap<>();
        validTime.put("start", params.start());
        validTime.put("end", params.end());
        mandate.put("validTime", validTime);
        mandate.put("userAuthorization", userAuthorization);
        mandate.put("displayText", displayText(spec.agentId(), params.normalizedActions(), params.start(),
                params.end(), params.normalizedPolicy()));
        Map<String, Object> signatures = new LinkedHashMap<>();
        signatures.put("server", new LinkedHashMap<String, Object>());
        signatures.put("user", new LinkedHashMap<String, Object>());
        mandate.put("signatures", signatures);
        return mandate;
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    /**
     * Normalizes an intent mandate.
     *
     * @param mandate raw mandate
     * @return normalized mandate
     */
    public static Map<String, Object> normalize(Map<String, Object> mandate) {
        Map<String, Object> normalized = A4PJson.copyMap(mandate);
        normalized.put("type", TYPE);
        normalized.put("intent", A4PScope.normalizeIntentScope(normalized.get("intent")));
        Map<String, Object> signatures = A4PJson.stringMap(normalized.get("signatures"));
        Map<String, Object> normalizedSignatures = new LinkedHashMap<>();
        normalizedSignatures.put("server", A4PJson.stringMap(signatures.get("server")));
        normalizedSignatures.put("user", A4PJson.stringMap(signatures.get("user")));
        normalized.put("signatures", normalizedSignatures);
        Map<String, Object> userAuthorization = normalized.get("userAuthorization") instanceof Map<?, ?> map
                ? A4PJson.stringMap(map) : new LinkedHashMap<>();
        normalized.put("userAuthorization", userAuthorization);
        return normalized;
    }

    /**
     * Returns the signed core payload of a mandate.
     *
     * @param mandate mandate
     * @return core payload
     */
    public static Map<String, Object> corePayload(Map<String, Object> mandate) {
        Map<String, Object> normalized = normalize(mandate);
        Map<String, Object> core = new LinkedHashMap<>();
        core.put("type", normalized.getOrDefault("type", TYPE));
        core.put("mandateId", normalized.getOrDefault("mandateId", ""));
        core.put("server", normalized.getOrDefault("server", ""));
        core.put("subject", normalized.getOrDefault("subject", Map.of()));
        core.put("intent", normalized.getOrDefault("intent", Map.of()));
        core.put("validTime", normalized.getOrDefault("validTime", Map.of()));
        core.put("userAuthorization", normalized.getOrDefault("userAuthorization", Map.of()));
        core.put("displayText", normalized.getOrDefault("displayText", ""));
        return core;
    }

    /**
     * Signs the server signature of a mandate.
     *
     * @param mandate mandate
     * @return signed mandate
     */
    public static Map<String, Object> signServerMandate(Map<String, Object> mandate) {
        Map<String, Object> signed = normalize(mandate);
        Map<String, Object> signature = new LinkedHashMap<>();
        signature.put("alg", SERVER_SIGN_ALGORITHM);
        signature.put("keyId", SERVER_KEY_ID);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("scope", "server");
        payload.put("mandate", corePayload(signed));
        signature.put("signature", A4PJson.signText(A4PJson.canonical(payload)));
        Map<String, Object> signatures = A4PJson.stringMap(signed.get("signatures"));
        signatures.put("server", signature);
        signed.put("signatures", signatures);
        return signed;
    }

    /**
     * Approves a mandate with the unsigned user signature placeholder.
     *
     * @param mandate mandate
     * @return approved mandate
     */
    public static Map<String, Object> approveUserMandate(Map<String, Object> mandate) {
        Map<String, Object> approved = A4PJson.copyMap(mandate);
        Map<String, Object> signatures = A4PJson.stringMap(approved.get("signatures"));
        signatures.put("user", new LinkedHashMap<String, Object>());
        approved.put("signatures", signatures);
        return approved;
    }

    /**
     * Verification result of a mandate.
     *
     * @param isValid whether valid
     * @param reason failure reason
     */
    public record Verification(boolean isValid, String reason) {
        /**
         * Success result.
         *
         * @return valid result
         */
        public static Verification ok() {
            return new Verification(true, "");
        }

        /**
         * Failure result.
         *
         * @param reason failure reason
         * @return invalid result
         */
        public static Verification fail(String reason) {
            return new Verification(false, reason == null ? "" : reason);
        }
    }

    /**
     * Verifies an intent mandate.
     *
     * @param mandate mandate
     * @param expectedServer expected server id, may be null
     * @param expectedUserId expected user id, may be null
     * @param isUserSignatureRequired whether to require a user signature
     * @param clock clock
     * @return verification result
     */
    public static Verification verify(Map<String, Object> mandate, String expectedServer, String expectedUserId,
            boolean isUserSignatureRequired, Clock clock) {
        if (mandate == null || !TYPE.equals(mandate.get("type"))) {
            return Verification.fail("Invalid mandate type");
        }
        Map<String, Object> normalized;
        try {
            normalized = normalize(mandate);
        } catch (A4PException error) {
            return Verification.fail(error.getMessage());
        }
        Optional<Verification> signatureFailure = checkServerSignature(normalized);
        if (signatureFailure.isPresent()) {
            return signatureFailure.get();
        }
        Optional<Verification> authorizationFailure = checkUserAuthorization(normalized, isUserSignatureRequired);
        if (authorizationFailure.isPresent()) {
            return authorizationFailure.get();
        }
        Optional<Verification> timeFailure = checkValidTime(normalized, clock);
        if (timeFailure.isPresent()) {
            return timeFailure.get();
        }
        return checkExpectedServer(normalized, expectedServer);
    }

    private static Optional<Verification> checkServerSignature(Map<String, Object> normalized) {
        Map<String, Object> signatures = A4PJson.stringMap(normalized.get("signatures"));
        Map<String, Object> serverSignature = A4PJson.stringMap(signatures.get("server"));
        String alg = A4PJson.text(serverSignature.get("alg")).strip();
        if (!SERVER_SIGN_ALGORITHM.equals(alg)) {
            return Optional.of(Verification.fail("Server signature alg mismatch: expected '"
                    + SERVER_SIGN_ALGORITHM + "', got '" + alg + "'"));
        }
        String signature = A4PJson.text(serverSignature.get("signature")).strip();
        if (signature.isEmpty()) {
            return Optional.of(Verification.fail("Server signature missing"));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("scope", "server");
        payload.put("mandate", corePayload(normalized));
        if (!A4PJson.verifyText(A4PJson.canonical(payload), signature)) {
            return Optional.of(Verification.fail("Server signature invalid"));
        }
        return Optional.empty();
    }

    private static Optional<Verification> checkUserAuthorization(Map<String, Object> normalized,
            boolean isUserSignatureRequired) {
        Map<String, Object> userAuthorization = A4PJson.stringMap(normalized.get("userAuthorization"));
        Object required = userAuthorization.get("required");
        if (!(required instanceof Boolean)) {
            return Optional.of(Verification.fail("userAuthorization.required missing"));
        }
        if (Boolean.TRUE.equals(required) && isUserSignatureRequired) {
            return Optional.of(Verification.fail("User signature verification is not supported"));
        }
        return Optional.empty();
    }

    private static Optional<Verification> checkValidTime(Map<String, Object> normalized, Clock clock) {
        Map<String, Object> validTime = A4PJson.stringMap(normalized.get("validTime"));
        String start = A4PJson.text(validTime.get("start"));
        String end = A4PJson.text(validTime.get("end"));
        if (start.isEmpty() || end.isEmpty()) {
            return Optional.of(Verification.fail("Mandate has no validTime"));
        }
        Instant now = clock.instant();
        try {
            Instant startInstant = Instant.from(UTC_FORMAT.parse(start));
            Instant endInstant = Instant.from(UTC_FORMAT.parse(end));
            if (now.isBefore(startInstant)) {
                return Optional.of(Verification.fail("Mandate not yet valid"));
            }
            if (now.isAfter(endInstant)) {
                return Optional.of(Verification.fail("Mandate has expired"));
            }
        } catch (DateTimeParseException error) {
            return Optional.of(Verification.fail("Mandate validTime format invalid"));
        }
        return Optional.empty();
    }

    private static Verification checkExpectedServer(Map<String, Object> normalized, String expectedServer) {
        if (expectedServer == null) {
            return Verification.ok();
        }
        String server = A4PJson.text(normalized.get("server")).strip();
        String wanted = expectedServer.strip();
        if (!server.equals(wanted)) {
            return Verification.fail("Mandate server mismatch: expected '" + wanted + "', got '" + server + "'");
        }
        return Verification.ok();
    }

    /**
     * Checks whether a signed mandate matches the pending one, ignoring the user signature.
     *
     * @param signed signed mandate
     * @param pending pending mandate
     * @return whether they match
     */
    public static boolean matchesPending(Map<String, Object> signed, Map<String, Object> pending) {
        try {
            Map<String, Object> left = normalize(signed);
            Map<String, Object> right = normalize(pending);
            A4PJson.stringMap(left.get("signatures")).put("user", new LinkedHashMap<String, Object>());
            A4PJson.stringMap(right.get("signatures")).put("user", new LinkedHashMap<String, Object>());
            return A4PJson.jsonEquals(left, right);
        } catch (A4PException error) {
            return false;
        }
    }

    private static String displayText(String agentId, List<Map<String, Object>> actions, String start, String end,
            Map<String, Object> policy) {
        String startLocal = BEIJING_DISPLAY.format(Instant.from(UTC_FORMAT.parse(start)));
        String endLocal = BEIJING_DISPLAY.format(Instant.from(UTC_FORMAT.parse(end)));
        List<String> calls = new ArrayList<>();
        for (Map<String, Object> action : actions) {
            calls.add(action.get("name") + "(" + formatParams(action.get("params")) + ")");
        }
        String policyText = policy.isEmpty() ? "" : "，最多 " + policy.get("maxExecutions") + " 次";
        return "授权 agent:" + agentId + " 在 " + startLocal + " 至 " + endLocal + " 期间调用 "
                + String.join("；", calls) + policyText;
    }

    private static String formatParams(Object params) {
        if ("*".equals(params)) {
            return "任意参数";
        }
        if (!(params instanceof Map<?, ?> map) || map.isEmpty()) {
            return "无参数";
        }
        TreeMap<String, Object> sorted = new TreeMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            sorted.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Object> entry : sorted.entrySet()) {
            String value = "*".equals(entry.getValue()) ? "任意" : pythonRepr(entry.getValue());
            parts.add(entry.getKey() + "=" + value);
        }
        return String.join(", ", parts);
    }

    private static String pythonRepr(Object value) {
        if (value instanceof String text) {
            return "'" + text.replace("\\", "\\\\").replace("'", "\\'") + "'";
        }
        if (value instanceof Boolean isFlag) {
            return isFlag ? "true" : "false";
        }
        if (value == null) {
            return "null";
        }
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                sorted.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            List<String> parts = new ArrayList<>();
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                parts.add(pythonRepr(entry.getKey()) + ": " + pythonRepr(entry.getValue()));
            }
            return "{" + String.join(", ", parts) + "}";
        }
        if (value instanceof Iterable<?> iterable) {
            List<String> parts = new ArrayList<>();
            for (Object item : iterable) {
                parts.add(pythonRepr(item));
            }
            return "[" + String.join(", ", parts) + "]";
        }
        return String.valueOf(value);
    }

    /**
     * Formats a timestamp in the UTC A4P format.
     *
     * @param instant instant
     * @return format text
     */
    public static String formatUtc(Instant instant) {
        return UTC_FORMAT.format(instant);
    }

    /**
     * Parses an A4P UTC timestamp.
     *
     * @param text timestamp text
     * @return instant
     */
    public static Instant parseUtc(String text) {
        return Instant.from(UTC_FORMAT.parse(text));
    }

    /**
     * Formats a timestamp for display, used by tests.
     *
     * @param instant instant
     * @return display text
     */
    public static String formatBeijing(Instant instant) {
        return BEIJING_DISPLAY.format(ZonedDateTime.ofInstant(instant, ZoneId.of("Asia/Shanghai")));
    }
}
