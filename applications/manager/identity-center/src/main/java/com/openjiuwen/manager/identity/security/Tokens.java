/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.security;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.manager.identity.infrastructure.Settings;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.security.SignatureException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Port of identity_center/security/tokens.py.
 *
 * <p>Issuing and validation of access JWTs (RS256). Claims: {@code sub} (user_id), {@code name},
 * {@code is_admin}, {@code groups} (list of organisation ids), {@code iss}/{@code aud}/{@code iat}/{@code exp}/
 * {@code jti}/{@code typ=access} and {@code surface}. Resource servers only need the public key to verify the
 * signature; they never call back into this service.
 *
 * <p>The compact JWS is built exactly like PyJWT 2.x {@code jwt.encode} (PyJWT, code repository,
 * https://github.com/jpadilla/pyjwt; behaviour checked against 2.15.1): header {@code {"alg":"RS256","typ":"JWT"}}
 * (sorted keys), payload serialised like Python {@code json.dumps(payload, separators=(",", ":"))} (insertion order,
 * {@code ensure_ascii=True}), unpadded base64url segments and a deterministic RSASSA-PKCS1-v1_5 SHA-256 signature.
 * A token issued here is therefore byte-identical to the one the Python service issues for the same claims and key.
 *
 * <p>Validation reproduces PyJWT {@code jwt.decode} step by step (segment and padding checks, header checks,
 * {@code b64}/{@code crit}/{@code kid}, allowed algorithms, signature, payload object, required claims,
 * {@code iat}/{@code nbf}/{@code exp} with zero leeway, issuer, audience, subject and JWT id) and raises
 * {@link PyJWTError} carrying the PyJWT exception class name and message on any failure.
 *
 * @since 2026-12-18
 */
@Component
public class Tokens {
    /** Default login surface ({@code LoginSurface = "manager"} in Python). */
    public static final String DEFAULT_SURFACE = "manager";

    private static final String ALG = "RS256";
    private static final List<String> REQUIRED_CLAIMS = List.of("exp", "iat", "sub");
    private static final String BASE64URL_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    /** PyJWT header: {@code {"typ": "JWT", "alg": "RS256"}} dumped with {@code sort_keys=True}. */
    private static final byte[] HEADER_JSON = "{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.US_ASCII);

    /** Mirrors Python {@code json.loads}: NaN/Infinity literals accepted, trailing data rejected. */
    private static final ObjectMapper PY_JSON = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final Settings settings;
    private final JwtKeys jwtKeys;
    private final Clock clock;
    private final Supplier<UUID> jtiSource;

    /**
     * Creates the bean.
     *
     * @param settings identity center settings ({@code IDENTITY_ACCESS_TTL}, {@code IDENTITY_JWT_ISSUER},
     *     {@code IDENTITY_JWT_AUDIENCE})
     * @param jwtKeys holder of the signing key pair
     * @param clockProvider optional clock bean; defaults to {@link Clock#systemUTC()}
     */
    @Autowired
    public Tokens(Settings settings, JwtKeys jwtKeys, ObjectProvider<Clock> clockProvider) {
        this(settings, jwtKeys, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    /**
     * Creates the bean with an explicit clock (tests).
     *
     * @param settings identity center settings
     * @param jwtKeys holder of the signing key pair
     * @param clock clock for {@code iat}/{@code exp} and expiry checks
     */
    public Tokens(Settings settings, JwtKeys jwtKeys, Clock clock) {
        this(settings, jwtKeys, clock, UUID::randomUUID);
    }

    /**
     * Creates the bean with an explicit clock and {@code jti} source (tests).
     *
     * @param settings identity center settings
     * @param jwtKeys holder of the signing key pair
     * @param clock clock for {@code iat}/{@code exp} and expiry checks
     * @param jtiSource source of the {@code jti} UUIDs ({@code uuid.uuid4()} in Python)
     */
    Tokens(Settings settings, JwtKeys jwtKeys, Clock clock, Supplier<UUID> jtiSource) {
        this.settings = settings;
        this.jwtKeys = jwtKeys;
        this.clock = clock;
        this.jtiSource = jtiSource;
    }

    /**
     * Issues an access token with the Python defaults ({@code display_name=None}, {@code is_admin=False},
     * {@code groups=None}, {@code surface="manager"}).
     *
     * @param userId subject user id
     * @return the token and its lifetime in seconds
     */
    public IssuedAccessToken issueAccessToken(String userId) {
        return issueAccessToken(userId, null, false, null, DEFAULT_SURFACE);
    }

    /**
     * Issues an access token; returns {@code (access_token, expires_in_seconds)}.
     *
     * @param userId subject user id
     * @param displayName display name; {@code null} or empty falls back to {@code userId}
     * @param isAdmin admin flag claim
     * @param groups organisation ids; {@code null} becomes an empty list
     * @param surface login surface ({@code manager} or {@code user}); written as given, like the Python keyword
     *     argument (use {@link #issueAccessToken(String)} or {@link #DEFAULT_SURFACE} for the default)
     * @return the token and its lifetime in seconds
     */
    public IssuedAccessToken issueAccessToken(
            String userId, String displayName, boolean isAdmin, List<String> groups, String surface) {
        // utc_now() converted by PyJWT with timegm(utctimetuple()): whole seconds, fraction dropped.
        long now = Math.floorDiv(clock.millis(), 1000L);
        int ttl = settings.accessTtlSeconds();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", userId);
        payload.put("name", displayName == null || displayName.isEmpty() ? userId : displayName);
        payload.put("is_admin", isAdmin);
        payload.put("groups", groups == null ? List.of() : new ArrayList<>(groups));
        payload.put("iss", settings.jwtIssuer());
        payload.put("aud", settings.jwtAudience());
        payload.put("iat", now);
        payload.put("exp", now + ttl);
        payload.put("jti", jtiSource.get().toString());
        payload.put("typ", "access");
        payload.put("surface", surface);
        return new IssuedAccessToken(encodeRs256(payload), ttl);
    }

    /**
     * Encodes and signs {@code payload} exactly like {@code jwt.encode(payload, key, algorithm="RS256")}.
     *
     * @param payload claims in insertion order (String, Boolean, integral Number, List, Map or null values)
     * @return compact JWS
     */
    String encodeRs256(Map<String, Object> payload) {
        if (payload.containsKey("iss") && !(payload.get("iss") instanceof String)) {
            throw new IllegalArgumentException("Issuer (iss) must be a string.");
        }
        String header = base64url(HEADER_JSON);
        String body = base64url(PyJson.dumps(payload).getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + body;
        try {
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(jwtKeys.privateKey());
            signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + base64url(signer.sign());
        } catch (GeneralSecurityException exc) {
            throw new IllegalStateException("RS256 signing failed", exc);
        }
    }

    /**
     * Verifies the signature and checks iss/aud/exp; raises a PyJWT-style error on failure.
     *
     * @param token compact JWS
     * @return the claims (raw JSON payload)
     * @throws PyJWTError when the token is invalid
     */
    public Map<String, Object> decodeAccessToken(String token) {
        if (token == null) {
            throw new PyJWTError("DecodeError", "Invalid token type. Token must be a <class 'bytes'>");
        }
        // PyJWS._load
        byte[] jwt = token.getBytes(StandardCharsets.UTF_8);
        int lastDot = lastIndexOf(jwt, (byte) '.');
        int firstDot = lastDot < 0 ? -1 : indexOf(jwt, (byte) '.', lastDot);
        if (lastDot < 0 || firstDot < 0) {
            throw new PyJWTError("DecodeError", "Not enough segments");
        }
        byte[] signingInput = slice(jwt, 0, lastDot);
        byte[] cryptoSegment = slice(jwt, lastDot + 1, jwt.length);
        byte[] headerSegment = slice(jwt, 0, firstDot);
        byte[] payloadSegment = slice(jwt, firstDot + 1, lastDot);

        byte[] headerData = decodeBase64urlSegment(headerSegment, "header");
        Object headerValue = loadJson(headerData, "Invalid header string: ");
        if (!(headerValue instanceof Map)) {
            throw new PyJWTError("DecodeError", "Invalid header string: must be a json object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> header = (Map<String, Object>) headerValue;
        boolean detached = Boolean.FALSE.equals(header.getOrDefault("b64", Boolean.TRUE));
        byte[] payloadData;
        if (detached) {
            if (payloadSegment.length > 0) {
                throw new PyJWTError("DecodeError", "Payload segment must be empty when 'b64' is false.");
            }
            payloadData = new byte[0];
        } else {
            payloadData = decodeBase64urlSegment(payloadSegment, "payload");
        }
        byte[] signature = decodeBase64urlSegment(cryptoSegment, "crypto");

        // PyJWS.decode_complete
        validateHeaders(header);
        if (detached) {
            Object crit = header.get("crit");
            if (!(crit instanceof List) || !((List<?>) crit).contains("b64")) {
                throw new PyJWTError("InvalidTokenError",
                        "The 'b64' header parameter requires 'b64' to be listed in 'crit'.");
            }
            throw new PyJWTError("DecodeError", "It is required that you pass in a value for the "
                    + "\"detached_payload\" argument to decode a message having the b64 header set to false.");
        }
        verifySignature(signingInput, header, signature);

        // PyJWT._decode_payload
        Object payloadValue = loadJson(payloadData, "Invalid payload string: ");
        if (!(payloadValue instanceof Map)) {
            throw new PyJWTError("DecodeError", "Invalid payload string: must be a json object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) payloadValue;
        validateClaims(payload);
        return payload;
    }

    /** Mirrors {@code PyJWS._validate_headers} (decoding side). */
    private static void validateHeaders(Map<String, Object> header) {
        if (header.containsKey("kid") && !(header.get("kid") instanceof String)) {
            throw new PyJWTError("InvalidTokenError", "Key ID header parameter must be a string");
        }
        if (!header.containsKey("crit")) {
            return;
        }
        Object crit = header.get("crit");
        if (!(crit instanceof List) || ((List<?>) crit).isEmpty()) {
            throw new PyJWTError("InvalidTokenError", "Invalid 'crit' header: must be a non-empty list");
        }
        for (Object ext : (List<?>) crit) {
            if (!(ext instanceof String)) {
                throw new PyJWTError("InvalidTokenError", "Invalid 'crit' header: values must be strings");
            }
            if (!"b64".equals(ext)) {
                throw new PyJWTError("InvalidTokenError", "Unsupported critical extension: " + ext);
            }
            if (!header.containsKey((String) ext)) {
                throw new PyJWTError("InvalidTokenError", "Critical extension '" + ext + "' is missing from headers");
            }
        }
    }

    /** Mirrors {@code PyJWS._verify_signature} with {@code algorithms=["RS256"]}. */
    private void verifySignature(byte[] signingInput, Map<String, Object> header, byte[] signature) {
        if (!header.containsKey("alg")) {
            throw new PyJWTError("InvalidAlgorithmError", "Algorithm not specified");
        }
        // `not alg or alg not in algorithms`: anything but the exact string "RS256" is rejected.
        if (!ALG.equals(header.get("alg"))) {
            throw new PyJWTError("InvalidAlgorithmError", "The specified alg value is not allowed");
        }
        boolean valid;
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(jwtKeys.publicKey());
            verifier.update(signingInput);
            valid = verifier.verify(signature);
        } catch (SignatureException exc) {
            // cryptography raises InvalidSignature for malformed signatures too; PyJWT turns it into False.
            valid = false;
        } catch (GeneralSecurityException exc) {
            throw new IllegalStateException("RS256 verification failed", exc);
        }
        if (!valid) {
            throw new PyJWTError("InvalidSignatureError", "Signature verification failed");
        }
    }

    /** Mirrors {@code PyJWT._validate_claims} with zero leeway and {@code require=[exp, iat, sub]}. */
    private void validateClaims(Map<String, Object> payload) {
        for (String claim : REQUIRED_CLAIMS) {
            if (payload.get(claim) == null) {
                throw new PyJWTError("MissingRequiredClaimError", "Token is missing the \"" + claim + "\" claim");
            }
        }
        Instant instant = clock.instant();
        BigDecimal now = BigDecimal.valueOf(instant.getEpochSecond()).add(BigDecimal.valueOf(instant.getNano(), 9));
        if (payload.containsKey("iat")) {
            BigInteger iat = pyInt(payload.get("iat"), "InvalidIssuedAtError",
                    "Issued At claim (iat) must be an integer.");
            if (new BigDecimal(iat).compareTo(now) > 0) {
                throw new PyJWTError("ImmatureSignatureError", "The token is not yet valid (iat)");
            }
        }
        if (payload.containsKey("nbf")) {
            BigInteger nbf = pyInt(payload.get("nbf"), "DecodeError", "Not Before claim (nbf) must be an integer.");
            if (new BigDecimal(nbf).compareTo(now) > 0) {
                throw new PyJWTError("ImmatureSignatureError", "The token is not yet valid (nbf)");
            }
        }
        if (payload.containsKey("exp")) {
            BigInteger exp = pyInt(payload.get("exp"), "DecodeError",
                    "Expiration Time claim (exp) must be an integer.");
            if (new BigDecimal(exp).compareTo(now) <= 0) {
                throw new PyJWTError("ExpiredSignatureError", "Signature has expired");
            }
        }
        validateIssuer(payload);
        validateAudience(payload);
        if (payload.containsKey("sub") && !(payload.get("sub") instanceof String)) {
            throw new PyJWTError("InvalidSubjectError", "Subject must be a string");
        }
        if (payload.containsKey("jti") && !(payload.get("jti") instanceof String)) {
            throw new PyJWTError("InvalidJTIError", "JWT ID must be a string");
        }
    }

    private void validateIssuer(Map<String, Object> payload) {
        if (!payload.containsKey("iss")) {
            throw new PyJWTError("MissingRequiredClaimError", "Token is missing the \"iss\" claim");
        }
        Object iss = payload.get("iss");
        if (!(iss instanceof String)) {
            throw new PyJWTError("InvalidIssuerError", "Payload Issuer (iss) must be a string");
        }
        if (!settings.jwtIssuer().equals(iss)) {
            throw new PyJWTError("InvalidIssuerError", "Invalid issuer");
        }
    }

    private void validateAudience(Map<String, Object> payload) {
        Object aud = payload.get("aud");
        if (!pyTruthy(aud)) {
            // Covers a missing claim and falsy values (null, "", [], {}, 0, false) like PyJWT.
            throw new PyJWTError("MissingRequiredClaimError", "Token is missing the \"aud\" claim");
        }
        List<Object> audiences = new ArrayList<>();
        if (aud instanceof String) {
            audiences.add(aud);
        } else if (aud instanceof List) {
            audiences.addAll((Collection<?>) aud);
        } else {
            throw new PyJWTError("InvalidAudienceError", "Invalid claim format in token");
        }
        for (Object item : audiences) {
            if (!(item instanceof String)) {
                throw new PyJWTError("InvalidAudienceError", "Invalid claim format in token");
            }
        }
        if (!audiences.contains(settings.jwtAudience())) {
            throw new PyJWTError("InvalidAudienceError", "Audience doesn't match");
        }
    }

    /** Python truthiness of a decoded JSON value. */
    private static boolean pyTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            return !((String) value).isEmpty();
        }
        if (value instanceof Collection) {
            return !((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof BigInteger) {
            return ((BigInteger) value).signum() != 0;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0;
        }
        return true;
    }

    /**
     * Mirrors Python {@code int(value)} on a decoded JSON value: booleans are 0/1, floats are truncated toward
     * zero (NaN and infinities are rejected), strings are parsed (surrounding whitespace, a sign and single
     * underscores between digits allowed), everything else is rejected.
     */
    static BigInteger pyInt(Object value, String kind, String message) {
        if (value instanceof Boolean) {
            return (Boolean) value ? BigInteger.ONE : BigInteger.ZERO;
        }
        if (value instanceof BigInteger) {
            return (BigInteger) value;
        }
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return BigInteger.valueOf(((Number) value).longValue());
        }
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new PyJWTError(kind, message);
            }
            return new BigDecimal(d).toBigInteger();
        }
        if (value instanceof BigDecimal) {
            return ((BigDecimal) value).toBigInteger();
        }
        if (value instanceof String) {
            BigInteger parsed = parsePyIntString((String) value);
            if (parsed == null) {
                throw new PyJWTError(kind, message);
            }
            return parsed;
        }
        throw new PyJWTError(kind, message);
    }

    /** Parses a string like Python {@code int(str)}; {@code null} when Python would raise ValueError. */
    private static BigInteger parsePyIntString(String raw) {
        int start = 0;
        int end = raw.length();
        while (start < end && isPySpace(raw.charAt(start))) {
            start++;
        }
        while (end > start && isPySpace(raw.charAt(end - 1))) {
            end--;
        }
        if (start == end) {
            return null;
        }
        boolean negative = false;
        char first = raw.charAt(start);
        if (first == '+' || first == '-') {
            negative = first == '-';
            start++;
        }
        StringBuilder digits = new StringBuilder();
        boolean lastWasDigit = false;
        for (int i = start; i < end; i++) {
            char c = raw.charAt(i);
            if (c == '_') {
                if (!lastWasDigit) {
                    return null;
                }
                lastWasDigit = false;
                continue;
            }
            int digit = Character.digit(c, 10);
            if (digit < 0 || !Character.isDigit(c)) {
                return null;
            }
            digits.append((char) ('0' + digit));
            lastWasDigit = true;
        }
        if (!lastWasDigit) {
            return null;
        }
        BigInteger result = new BigInteger(digits.toString());
        return negative ? result.negate() : result;
    }

    private static boolean isPySpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u0085';
    }

    /** Mirrors {@code json.loads(data)} raising {@code DecodeError(f"{prefix}{e}")} on failure. */
    private static Object loadJson(byte[] data, String prefix) {
        try {
            return widenInts(PY_JSON.readValue(data, Object.class));
        } catch (JsonProcessingException exc) {
            throw new PyJWTError("DecodeError", prefix + exc.getOriginalMessage(), exc);
        } catch (IOException exc) {
            throw new PyJWTError("DecodeError", prefix + exc.getMessage(), exc);
        }
    }

    /**
     * Python has a single arbitrary-precision int: integral values become {@link Long} (or {@link BigInteger} when
     * they do not fit), never {@link Integer}, so callers see one type per range.
     */
    @SuppressWarnings("unchecked")
    private static Object widenInts(Object value) {
        if (value instanceof Integer) {
            return ((Integer) value).longValue();
        }
        if (value instanceof Map) {
            ((Map<String, Object>) value).replaceAll((key, item) -> widenInts(item));
        } else if (value instanceof List) {
            ((List<Object>) value).replaceAll(Tokens::widenInts);
        }
        return value;
    }

    /** Mirrors {@code PyJWS._decode_base64url_segment}: optional {@code =} padding, canonical encoding only. */
    private static byte[] decodeBase64urlSegment(byte[] segment, String name) {
        String error = "Invalid " + name + " padding";
        int stripped = segment.length;
        int padding = 0;
        while (stripped > 0 && segment[stripped - 1] == '=') {
            stripped--;
            padding++;
            if (padding > 2) {
                throw new PyJWTError("DecodeError", error);
            }
        }
        if (padding > 0 && segment.length % 4 != 0) {
            throw new PyJWTError("DecodeError", error);
        }
        if (stripped % 4 == 1) {
            throw new PyJWTError("DecodeError", error);
        }
        for (int i = 0; i < stripped; i++) {
            if (BASE64URL_ALPHABET.indexOf(segment[i] & 0xff) < 0) {
                throw new PyJWTError("DecodeError", error);
            }
        }
        String text = new String(segment, 0, stripped, StandardCharsets.US_ASCII);
        byte[] decoded;
        try {
            decoded = Base64.getUrlDecoder().decode(text);
        } catch (IllegalArgumentException exc) {
            throw new PyJWTError("DecodeError", error, exc);
        }
        if (!base64url(decoded).equals(text)) {
            throw new PyJWTError("DecodeError", error);
        }
        return decoded;
    }

    private static String base64url(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    private static int lastIndexOf(byte[] data, byte value) {
        for (int i = data.length - 1; i >= 0; i--) {
            if (data[i] == value) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOf(byte[] data, byte value, int limit) {
        for (int i = 0; i < limit; i++) {
            if (data[i] == value) {
                return i;
            }
        }
        return -1;
    }

    private static byte[] slice(byte[] data, int from, int to) {
        byte[] out = new byte[to - from];
        System.arraycopy(data, from, out, 0, out.length);
        return out;
    }

    /**
     * Port of identity_center/security/tokens.py ({@code issue_access_token} return tuple).
     *
     * <p>Result of {@link #issueAccessToken}: Python returns the tuple {@code (access_token, expires_in_seconds)}.
     *
     * @param accessToken signed compact JWS
     * @param expiresIn lifetime in seconds
     * @since 2026-12-18
     */
    public record IssuedAccessToken(String accessToken, int expiresIn) {
    }

    /**
     * Port of the Python standard library {@code json.dumps(obj, separators=(",", ":"))} as used by PyJWT for the
     * payload: insertion order, {@code ensure_ascii=True} ({@code \\uXXXX} with lower-case hex, surrogate pairs
     * for non-BMP characters), short escapes for {@code \" \\ \b \f \n \r \t}.
     */
    static final class PyJson {
        private static final char[] HEX = "0123456789abcdef".toCharArray();

        private PyJson() {
        }

        static String dumps(Object value) {
            StringBuilder out = new StringBuilder();
            write(out, value);
            return out.toString();
        }

        private static void write(StringBuilder out, Object value) {
            if (value == null) {
                out.append("null");
            } else if (value instanceof Boolean) {
                out.append((Boolean) value ? "true" : "false");
            } else if (value instanceof String) {
                writeString(out, (String) value);
            } else if (value instanceof Long || value instanceof Integer || value instanceof Short
                    || value instanceof Byte || value instanceof BigInteger) {
                out.append(value);
            } else if (value instanceof Map) {
                out.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    writeString(out, String.valueOf(entry.getKey()));
                    out.append(':');
                    write(out, entry.getValue());
                }
                out.append('}');
            } else if (value instanceof Collection) {
                out.append('[');
                boolean first = true;
                for (Object item : (Collection<?>) value) {
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    write(out, item);
                }
                out.append(']');
            } else {
                throw new IllegalArgumentException(
                        "Object of type " + value.getClass().getSimpleName() + " is not JSON serializable");
            }
        }

        private static void writeString(StringBuilder out, String text) {
            out.append('"');
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"':
                        out.append("\\\"");
                        break;
                    case '\\':
                        out.append("\\\\");
                        break;
                    case '\n':
                        out.append("\\n");
                        break;
                    case '\r':
                        out.append("\\r");
                        break;
                    case '\t':
                        out.append("\\t");
                        break;
                    case '\b':
                        out.append("\\b");
                        break;
                    case '\f':
                        out.append("\\f");
                        break;
                    default:
                        if (c >= ' ' && c <= '~') {
                            out.append(c);
                        } else {
                            out.append("\\u").append(HEX[(c >> 12) & 0xf]).append(HEX[(c >> 8) & 0xf])
                                    .append(HEX[(c >> 4) & 0xf]).append(HEX[c & 0xf]);
                        }
                }
            }
            out.append('"');
        }
    }
}
