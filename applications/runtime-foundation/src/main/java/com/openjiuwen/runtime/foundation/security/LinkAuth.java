/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Port of the module-level functions of foundation/security/link_auth.py.
 *
 * <p>Control-link handshake authentication with asymmetric (Ed25519) tokens, shared by both
 * WebSocket control links: Claw Manager to Gateway and Gateway to AgentServer.
 *
 * <ul>
 *   <li><b>Identity key pair</b>: each side holds an Ed25519 key pair; the private key never leaves
 *   the node and is only used for signing. The public key is presented with the token during the
 *   handshake. There is no pre-shared secret.</li>
 *   <li><b>Link token (CLT)</b>: one-time proof of identity presented during the handshake. The
 *   payload carries the issuer identity, type, issue time, nonce and <b>issuer public key</b>, signed
 *   by the issuer private key. The verifier checks it with the embedded public key, proving that the
 *   presenter holds the matching private key.</li>
 *   <li><b>Trust pinning</b>: the verifier records the public-key fingerprint of each identity and
 *   compares it on every later handshake; a mismatch is rejected. Pin storage goes through
 *   {@link IPinStore}: {@link InMemoryPinStore} (TOFU) for process-level nodes, a database-backed
 *   store in the management layer for persistent nodes.</li>
 * </ul>
 *
 * <p>Switch {@code CLAW_LINK_AUTH_MODE}: {@code off} (default, no authentication at all),
 * {@code observe} (verify and log but never reject), {@code enforce} (reject on failure).
 *
 * <p>Functions that read the environment or the clock are instance methods of this Spring bean;
 * pure helpers are static.
 *
 * @since 2026-12-18
 */
@Component
public class LinkAuth {
    /** HTTP header carrying the token during the handshake (custom, avoids clashing with Authorization). */
    public static final String LINK_TOKEN_HEADER = "X-Claw-Link-Token";

    /** Allowed forward clock skew in seconds (nodes without NTP may issue slightly in the future). */
    static final int CLOCK_SKEW = 60;

    /** Default token lifetime in seconds; override with {@code CLAW_LINK_TOKEN_TTL}. */
    private static final int DEFAULT_TTL = 300;

    private static final Logger LOG = LoggerFactory.getLogger(LinkAuth.class);
    private static final int NONCE_BYTES = 12;

    private final Function<String, String> env;
    private final Clock clock;

    /**
     * Creates the bean on the real process environment and the UTC system clock.
     */
    public LinkAuth() {
        this(System::getenv, Clock.systemUTC());
    }

    /**
     * Creates the bean with explicit environment and clock (tests).
     *
     * @param env environment lookup returning {@code null} for unset variables
     * @param clock clock for {@code time.time()}
     */
    public LinkAuth(Function<String, String> env, Clock clock) {
        this.env = env;
        this.clock = clock;
    }

    /**
     * Reads {@code CLAW_LINK_AUTH_MODE}; defaults to {@code off} (unknown values are off, fail-safe).
     *
     * @return mode
     */
    public AuthMode getAuthMode() {
        String raw = PyCompat.env(env, "CLAW_LINK_AUTH_MODE").toLowerCase(Locale.ROOT);
        if (AuthMode.ENFORCE.value().equals(raw)) {
            return AuthMode.ENFORCE;
        }
        if (AuthMode.OBSERVE.value().equals(raw)) {
            return AuthMode.OBSERVE;
        }
        return AuthMode.OFF;
    }

    /**
     * Token lifetime from {@code CLAW_LINK_TOKEN_TTL} (positive integer) or 300 seconds.
     *
     * @return TTL in seconds
     */
    public int getTtl() {
        String raw = PyCompat.env(env, "CLAW_LINK_TOKEN_TTL");
        if (!raw.isEmpty()) {
            Optional<BigInteger> parsed = parsePythonInt(raw);
            if (parsed.isPresent()) {
                if (parsed.get().signum() > 0) {
                    return parsed.get().min(BigInteger.valueOf(Integer.MAX_VALUE)).intValue();
                }
            } else {
                LOG.warn("[link_auth] invalid CLAW_LINK_TOKEN_TTL='{}', using default", raw);
            }
        }
        return DEFAULT_TTL;
    }

    /**
     * Current time in seconds ({@code time.time()}).
     *
     * @return seconds since the epoch
     */
    double nowSeconds() {
        return clock.millis() / 1000.0;
    }

    private long nowInt() {
        return Math.floorDiv(clock.millis(), 1000L);
    }

    /**
     * Generates an Ed25519 key pair as base64 of the 32-byte raw keys.
     *
     * @return {@code [private_b64, public_b64]}
     */
    public static String[] generateKeypair() {
        byte[][] pair = Primitives.ed25519Generate();
        return new String[] {Primitives.b64e(pair[0]), Primitives.b64e(pair[1])};
    }

    /**
     * Public-key fingerprint: SHA-256 hex of the raw public key, used for recording and comparing.
     *
     * @param publicB64 base64 public key
     * @return fingerprint
     */
    public static String fingerprint(String publicB64) {
        return Primitives.fingerprint(Primitives.b64d(publicB64));
    }

    private static String b64urlEncode(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    private static byte[] b64urlDecode(String text) {
        StringBuilder filtered = new StringBuilder(text.length() + 3);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c > 0x7f) {
                throw new IllegalArgumentException("string argument should contain only ASCII characters");
            }
            if (c == '-') {
                filtered.append('+');
            } else if (c == '_') {
                filtered.append('/');
            } else if (Character.isLetterOrDigit(c) || c == '+' || c == '/') {
                filtered.append(c);
            } else {
                // Python's non-validating decoder discards characters outside the alphabet.
                continue;
            }
        }
        if (filtered.length() % 4 == 1) {
            throw new IllegalArgumentException("Incorrect padding");
        }
        return Base64.getDecoder().decode(filtered.toString());
    }

    /**
     * Random nonce ({@code secrets.token_urlsafe(12)}).
     *
     * @return URL-safe base64 of 12 random bytes
     */
    public static String newNonce() {
        return b64urlEncode(Primitives.randomBytes(NONCE_BYTES));
    }

    private static String canonical(Map<String, Object> payload) {
        return PyJson.dumps(payload, true, ",", ":");
    }

    /**
     * Signs the claims with the private key and returns {@code <payload_b64url>.<sig_b64url>}.
     *
     * @param serviceId issuer id
     * @param serviceType issuer type
     * @param privateB64 base64 private key
     * @param publicB64 base64 public key embedded in the token
     * @return token
     */
    public String signToken(String serviceId, String serviceType, String privateB64, String publicB64) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("iss", serviceId);
        payload.put("typ", serviceType);
        payload.put("iat", nowInt());
        payload.put("nonce", newNonce());
        payload.put("pub", publicB64);
        String payloadB64 = b64urlEncode(canonical(payload).getBytes(StandardCharsets.UTF_8));
        byte[] sig = Primitives.ed25519Sign(Primitives.b64d(privateB64),
                payloadB64.getBytes(StandardCharsets.US_ASCII));
        return payloadB64 + "." + b64urlEncode(sig);
    }

    /**
     * {@link #verifySignature(String, Integer, String, Long)} with default TTL, no type check and now.
     *
     * @param token token
     * @return claims
     * @throws LinkAuthError when the token is invalid
     */
    public Claims verifySignature(String token) throws LinkAuthError {
        return verifySignature(token, null, null, null);
    }

    /**
     * Verifies and parses a token.
     *
     * <p>Verifies with the public key <b>embedded in the token</b> (proving the presenter holds the
     * matching private key) and checks lifetime and type. Pinning and nonce replay protection are
     * done by {@link #verifyToken}.
     *
     * @param token token
     * @param ttl lifetime in seconds, or {@code null} for {@link #getTtl()}
     * @param expectType required service type, or {@code null}
     * @param now current Unix time, or {@code null} for the clock
     * @return claims
     * @throws LinkAuthError when the token is invalid
     */
    public Claims verifySignature(String token, Integer ttl, String expectType, Long now) throws LinkAuthError {
        if (token == null || token.isEmpty() || token.indexOf('.') < 0) {
            throw new LinkAuthError("malformed token");
        }
        int dot = token.indexOf('.');
        String payloadB64 = token.substring(0, dot);
        String sigB64 = token.substring(dot + 1);
        Map<String, Object> payload;
        String pub;
        byte[] sig;
        try {
            Object parsed = PyCompat.loads(b64urlDecode(payloadB64));
            payload = PyCompat.asMap(parsed);
            pub = pyStr(PyCompat.item(payload, "pub"));
            sig = b64urlDecode(sigB64);
        } catch (IOException | IllegalArgumentException | IllegalStateException
                | java.util.NoSuchElementException exc) {
            throw new LinkAuthError("bad token payload: " + exc.getMessage(), exc);
        }
        if (!Primitives.ed25519Verify(Primitives.b64d(pub), payloadB64.getBytes(StandardCharsets.US_ASCII), sig)) {
            throw new LinkAuthError("bad signature");
        }
        Claims claims;
        try {
            claims = new Claims(pyStr(PyCompat.item(payload, "iss")), pyStr(PyCompat.item(payload, "typ")),
                    pyInt(PyCompat.item(payload, "iat")), pyStr(PyCompat.item(payload, "nonce")), pub);
        } catch (IllegalArgumentException | java.util.NoSuchElementException exc) {
            throw new LinkAuthError("missing/invalid claims: " + exc.getMessage(), exc);
        }
        long current = now == null ? nowInt() : now;
        int lifetime = ttl == null ? getTtl() : ttl;
        if (claims.iat() > current + CLOCK_SKEW) {
            throw new LinkAuthError("token issued in the future");
        }
        if (claims.iat() < current - lifetime) {
            throw new LinkAuthError("token expired");
        }
        if (expectType != null && !claims.typ().equals(expectType)) {
            throw new LinkAuthError("unexpected service_type '" + claims.typ() + "', want '" + expectType + "'");
        }
        return claims;
    }

    private static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean) {
            return ((Boolean) value) ? "True" : "False";
        }
        return value.toString();
    }

    private static long pyInt(Object value) {
        if (value instanceof Boolean) {
            return ((Boolean) value) ? 1L : 0L;
        }
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException("cannot convert float NaN or infinity to integer");
            }
            return new BigDecimal(d).toBigInteger().longValue();
        }
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value instanceof String) {
            Optional<BigInteger> parsed = parsePythonInt((String) value);
            if (parsed.isEmpty()) {
                throw new IllegalArgumentException("invalid literal for int() with base 10: '" + value + "'");
            }
            return parsed.get().longValue();
        }
        throw new IllegalArgumentException("int() argument must be a string, a bytes-like object or a real number");
    }

    private static Optional<BigInteger> parsePythonInt(String raw) {
        String text = PyCompat.strip(raw).replace("_", "");
        if (text.isEmpty() || raw.contains("__") || PyCompat.strip(raw).startsWith("_")
                || PyCompat.strip(raw).endsWith("_")) {
            return Optional.empty();
        }
        try {
            return Optional.of(new BigInteger(text));
        } catch (NumberFormatException exc) {
            return Optional.empty();
        }
    }

    /**
     * Signs a fresh bare token (for the handshake header or the {@code connection.ack} frame).
     *
     * <ul>
     *   <li>mode=off: returns empty (no signing, zero behaviour change).</li>
     *   <li>no identity key pair: returns empty and warns (an enforcing peer will reject, fail-closed).</li>
     * </ul>
     * Every call uses a new nonce and issue time, so reconnects are not blocked by replay/lifetime checks.
     *
     * @param serviceId issuer id
     * @param serviceType issuer type
     * @param privateB64 base64 private key, may be {@code null}
     * @param publicB64 base64 public key, may be {@code null}
     * @return token, or empty
     */
    public Optional<String> buildToken(String serviceId, String serviceType, String privateB64, String publicB64) {
        if (getAuthMode() == AuthMode.OFF) {
            return Optional.empty();
        }
        if (privateB64 == null || privateB64.isEmpty() || publicB64 == null || publicB64.isEmpty()) {
            LOG.warn("[link_auth] mode!=off but no identity keypair; signing no token");
            return Optional.empty();
        }
        return Optional.of(signToken(serviceId, serviceType, privateB64, publicB64));
    }

    /**
     * Connection initiator: headers to attach to the WS handshake (empty when off or without keys).
     *
     * @param serviceId issuer id
     * @param serviceType issuer type
     * @param privateB64 base64 private key, may be {@code null}
     * @param publicB64 base64 public key, may be {@code null}
     * @return header map
     */
    public Map<String, String> buildTokenHeader(String serviceId, String serviceType, String privateB64,
            String publicB64) {
        Map<String, String> headers = new LinkedHashMap<>();
        buildToken(serviceId, serviceType, privateB64, publicB64).ifPresent(tok -> {
            if (!tok.isEmpty()) {
                headers.put(LINK_TOKEN_HEADER, tok);
            }
        });
        return headers;
    }

    /**
     * Receiver: verifies one token (handshake header value or {@code connection.ack} field).
     *
     * <p>In order: signature (embedded key), lifetime/type, nonce replay, and (when {@code pinnedFp} is
     * given) fingerprint comparison. off allows immediately; observe verifies and logs but allows;
     * enforce rejects on failure. Most integrations should use {@link #verifyAndPin} instead.
     *
     * @param token token, may be {@code null}
     * @param expectType required service type, or {@code null}
     * @param pinnedFp pinned fingerprint to compare, or {@code null}
     * @param nonceCache nonce cache, or {@code null}
     * @return verification result
     */
    public VerifyResult verifyToken(String token, String expectType, String pinnedFp, NonceCache nonceCache) {
        AuthMode mode = getAuthMode();
        if (mode == AuthMode.OFF) {
            return new VerifyResult(true, true, "auth disabled (mode=off)", mode);
        }
        boolean observe = mode == AuthMode.OBSERVE;
        if (token == null || token.isEmpty()) {
            String reason = "missing " + LINK_TOKEN_HEADER;
            LOG.warn("[link_auth] {} allowed={}: {}", mode.value(), pyBool(observe), reason);
            return new VerifyResult(observe, false, reason, mode);
        }
        Claims claims;
        try {
            claims = verifySignature(token, null, expectType, null);
        } catch (LinkAuthError exc) {
            LOG.warn("[link_auth] {} allowed={}: verify failed: {}", mode.value(), pyBool(observe), exc.getMessage());
            return new VerifyResult(observe, false, exc.getMessage(), mode);
        }
        String peerFp = fingerprint(claims.pub());
        if (nonceCache != null && !nonceCache.checkAndAdd(claims.nonce())) {
            LOG.warn("[link_auth] {} allowed={}: nonce replay iss={}", mode.value(), pyBool(observe), claims.iss());
            return new VerifyResult(observe, false, "nonce replay", mode, peerFp, claims);
        }
        if (pinnedFp != null && !pinnedFp.equals(peerFp)) {
            LOG.warn("[link_auth] {} allowed={}: fingerprint mismatch iss={} (possible impersonation)", mode.value(),
                    pyBool(observe), claims.iss());
            return new VerifyResult(observe, false, "fingerprint mismatch", mode, peerFp, claims);
        }
        return new VerifyResult(true, true, "ok", mode, peerFp, claims);
    }

    private static String pyBool(boolean value) {
        return value ? "True" : "False";
    }

    /**
     * Verifies a token and applies synchronous fingerprint pinning (preferred in-process TOFU entry).
     *
     * <p>First sighting of an identity: a verified token records its fingerprint and is allowed;
     * afterwards the recorded fingerprint is compared and a mismatch is rejected.
     *
     * @param store pin store
     * @param token token, may be {@code null}
     * @param expectType required service type, or {@code null}
     * @param nonceCache nonce cache, or {@code null}
     * @return verification result
     */
    public VerifyResult verifyAndPin(IPinStore store, String token, String expectType, NonceCache nonceCache) {
        VerifyResult res = verifyToken(token, expectType, null, nonceCache);
        if (!res.ok() || res.claims() == null || res.peerFp() == null) {
            return res;
        }
        String iss = res.claims().iss();
        Optional<String> pinned = store.pinned(iss);
        if (pinned.isPresent() && !pinned.get().equals(res.peerFp())) {
            AuthMode mode = res.mode();
            LOG.warn("[link_auth] {}: fingerprint changed for iss={} (possible impersonation), rejecting",
                    mode.value(), iss);
            return new VerifyResult(mode == AuthMode.OBSERVE, false, "fingerprint mismatch", mode, res.peerFp(),
                    res.claims());
        }
        store.remember(iss, res.peerFp());
        return res;
    }
}
