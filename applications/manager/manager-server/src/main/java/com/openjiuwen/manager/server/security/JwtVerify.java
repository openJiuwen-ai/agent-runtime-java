/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.SignedJWT;
import com.openjiuwen.manager.server.infrastructure.Settings;

import org.bouncycastle.asn1.pkcs.RSAPublicKey;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.DERNull;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Port of manager_server/security/jwt_verify.py.
 *
 * <p>Resource-server JWT verification: fetches the RS256 public key from the authentication service
 * (cached) and verifies access JWTs locally.
 *
 * <p>The Manager only verifies access JWTs issued by Identity and reads the identity claims
 * ({@code sub} / {@code groups} / {@code name}); product permissions are decided by Manager-local roles.
 * The public key is fetched on first use and cached; the fetch ignores environment proxies
 * ({@code trust_env=False}), consistent with the other local calls in this repository.
 *
 * <p>The claim checks reproduce {@code jwt.decode(..., algorithms=["RS256"], audience=..., issuer=...,
 * options={"require": [...]})} of PyJWT (leeway 0) followed by the extra type checks of the Python module.
 *
 * @since 2026-12-18
 */
@Component
public class JwtVerify {
    private static final Logger LOG = LoggerFactory.getLogger(JwtVerify.class);
    private static final String ALG = "RS256";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_ATTEMPTS = 5;
    private static final Set<String> SUPPORTED_CRIT = Set.of("b64");
    private static final List<String> REQUIRED = List.of("exp", "iat", "sub", "iss", "aud", "typ");

    /** Sleeps between fetch attempts; replaceable in tests. */
    @FunctionalInterface
    interface Sleeper {
        /**
         * Sleeps.
         *
         * @param duration how long
         * @throws InterruptedException when interrupted
         */
        void sleep(Duration duration) throws InterruptedException;
    }

    private final Settings settings;
    private final HttpClient client;
    private final Clock clock;
    private final Sleeper sleeper;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile byte[] publicPem;

    /**
     * Creates the bean.
     *
     * @param settings application settings ({@code IDENTITY_PUBLIC_KEY_URL}, {@code IDENTITY_JWT_ISSUER},
     *     {@code IDENTITY_JWT_AUDIENCE})
     */
    @Autowired
    public JwtVerify(Settings settings) {
        this(settings,
                HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).connectTimeout(TIMEOUT).build(),
                Clock.systemUTC(),
                duration -> Thread.sleep(duration.toMillis()));
    }

    /**
     * Creates the bean with explicit collaborators (tests).
     *
     * @param settings application settings
     * @param client HTTP client used to fetch the public key
     * @param clock clock for {@code exp}/{@code iat}/{@code nbf} checks
     * @param sleeper back-off sleeper
     */
    JwtVerify(Settings settings, HttpClient client, Clock clock, Sleeper sleeper) {
        this.settings = settings;
        this.client = client;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    private byte[] fetchPublicPem() {
        Exception lastExc = null;
        String url = settings.identityPublicKeyUrl();
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT).GET().build();
                HttpResponse<byte[]> resp = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("unexpected status " + resp.statusCode() + " for url " + url);
                }
                return resp.body();
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
                throw new PublicKeyUnavailableError("cannot fetch identity public key", exc);
            } catch (IOException | RuntimeException exc) {
                // Mirrors the Python `except Exception`: every fetch failure is retried with back-off.
                lastExc = exc;
                LOG.warn("[jwt] fetch public key failed attempt={} err={}", attempt, String.valueOf(exc.getMessage()));
                try {
                    sleeper.sleep(Duration.ofSeconds(Math.min(1L << (attempt - 1), 8L)));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new PublicKeyUnavailableError("cannot fetch identity public key", interrupted);
                }
            }
        }
        throw new PublicKeyUnavailableError("cannot fetch identity public key", lastExc);
    }

    /**
     * Returns the cached Identity public key PEM, fetching it on first use.
     *
     * @return PEM bytes
     * @throws PublicKeyUnavailableError when the key cannot be fetched
     */
    public byte[] getPublicPem() {
        return getPublicPem(false);
    }

    /**
     * Returns the Identity public key PEM.
     *
     * @param force refetch even when a key is cached
     * @return PEM bytes
     * @throws PublicKeyUnavailableError when the key cannot be fetched
     */
    public byte[] getPublicPem(boolean force) {
        byte[] cached = publicPem;
        if (cached != null && !force) {
            return cached;
        }
        lock.lock();
        try {
            if (publicPem == null || force) {
                publicPem = fetchPublicPem();
                LOG.info("[jwt] loaded identity public key url={}", settings.identityPublicKeyUrl());
            }
            return publicPem;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Verifies the signature and checks iss/aud/exp; returns the claims.
     *
     * <p>When decoding with the cached public key fails on the signature (the authentication service may
     * have rotated its key), the key is force-refreshed once and decoding is retried.
     *
     * @param token compact JWT
     * @return claims (numbers are {@code Long}/{@code Double}, arrays are {@code List})
     * @throws InvalidTokenError for any invalid token (Python {@code jwt.PyJWTError})
     * @throws PublicKeyUnavailableError when the public key cannot be fetched
     */
    public Map<String, Object> decodeToken(String token) {
        byte[] pem = getPublicPem();
        try {
            return decode(token, pem);
        } catch (InvalidSignatureError exc) {
            pem = getPublicPem(true);
            return decode(token, pem);
        }
    }

    private Map<String, Object> decode(String token, byte[] pem) {
        SignedJWT jwt;
        try {
            jwt = SignedJWT.parse(token);
        } catch (ParseException | RuntimeException exc) {
            throw new InvalidTokenError("Invalid token type. Token must be a JWS", exc);
        }
        if (!JWSAlgorithm.RS256.equals(jwt.getHeader().getAlgorithm())) {
            throw new InvalidTokenError("The specified alg value is not allowed");
        }
        validateHeaders(jwt, token);
        java.security.interfaces.RSAPublicKey key = parseRsaPublicKey(pem);
        boolean valid;
        try {
            // PyJWT supports the "b64" critical extension; defer it so Nimbus does not reject it.
            valid = jwt.verify(new RSASSAVerifier(key, SUPPORTED_CRIT));
        } catch (JOSEException | IllegalStateException exc) {
            throw new InvalidTokenError("Unable to verify the token signature", exc);
        }
        if (!valid) {
            throw new InvalidSignatureError("Signature verification failed");
        }
        Map<String, Object> claims = jwt.getPayload().toJSONObject();
        if (claims == null) {
            throw new InvalidTokenError("Invalid payload string: must be a json object");
        }
        validateRegisteredClaims(claims);
        if (claims.containsKey("jti") && !(claims.get("jti") instanceof String)) {
            // PyJWT _validate_jti (verify_jti is on by default).
            throw new InvalidTokenError("JWT ID must be a string");
        }
        // Extra checks of the Python module on top of PyJWT.
        if (!isExactInt(claims.get("exp")) || !isExactInt(claims.get("iat"))) {
            throw new InvalidTokenError("integer timestamps required");
        }
        if (!"access".equals(claims.get("typ"))) {
            throw new InvalidTokenError("access token required");
        }
        if (!(claims.get("sub") instanceof String) || pyStrip((String) claims.get("sub")).isEmpty()) {
            throw new InvalidTokenError("non-empty subject required");
        }
        Object groups = claims.containsKey("groups") ? claims.get("groups") : List.of();
        if (!(groups instanceof List) || ((List<?>) groups).stream().anyMatch(g -> !(g instanceof String))) {
            throw new InvalidTokenError("invalid groups claim");
        }
        return claims;
    }

    /**
     * PyJWT {@code PyJWS._validate_headers} and the RFC 7797 {@code b64} check of {@code decode_complete}; both
     * run before signature verification and raise {@code InvalidTokenError}/{@code DecodeError}, never
     * {@code InvalidSignatureError}, so they do not trigger a public key refresh.
     */
    private static void validateHeaders(SignedJWT jwt, String token) {
        JWSHeader header = jwt.getHeader();
        if (!header.isBase64URLEncodePayload() && !payloadSegment(token).isEmpty()) {
            // PyJWS._load: the compact payload segment of a b64=false token must be empty.
            throw new InvalidTokenError("Payload segment must be empty when 'b64' is false.");
        }
        Set<String> crit = header.getCriticalParams();
        if (crit != null) {
            if (crit.isEmpty()) {
                throw new InvalidTokenError("Invalid 'crit' header: must be a non-empty list");
            }
            for (String ext : crit) {
                if (!SUPPORTED_CRIT.contains(ext)) {
                    throw new InvalidTokenError("Unsupported critical extension: " + ext);
                }
                if (!rawHeader(header).containsKey(ext)) {
                    throw new InvalidTokenError("Critical extension '" + ext + "' is missing from headers");
                }
            }
        }
        if (!header.isBase64URLEncodePayload()) {
            if (crit == null || !crit.contains("b64")) {
                throw new InvalidTokenError("The 'b64' header parameter requires 'b64' to be listed in 'crit'.");
            }
            // decode_token never passes a detached payload.
            throw new InvalidTokenError("It is required that you pass in a value for the \"detached_payload\" "
                    + "argument to decode a message having the b64 header set to false.");
        }
    }

    /** The compact payload segment as sent (Nimbus re-reads it differently when {@code b64} is false). */
    private static String payloadSegment(String token) {
        int first = token.indexOf('.');
        int last = token.lastIndexOf('.');
        return first >= 0 && last > first ? token.substring(first + 1, last) : "";
    }

    /** The protected header exactly as sent (Nimbus drops default values such as {@code "b64": true}). */
    private static Map<String, Object> rawHeader(JWSHeader header) {
        try {
            return JSONObjectUtils.parse(header.getParsedBase64URL().decodeToString());
        } catch (ParseException exc) {
            throw new InvalidTokenError("Invalid header string: must be a json object", exc);
        }
    }

    private void validateRegisteredClaims(Map<String, Object> claims) {
        for (String claim : REQUIRED) {
            if (claims.get(claim) == null) {
                throw new InvalidTokenError("Token is missing the \"" + claim + "\" claim");
            }
        }
        double now = clock.millis() / 1000.0d;
        BigDecimal iat = pyInt(claims.get("iat"), "Issued At claim (iat) must be an integer.");
        if (iat.compareTo(BigDecimal.valueOf(now)) > 0) {
            throw new InvalidTokenError("The token is not yet valid (iat)");
        }
        if (claims.containsKey("nbf")) {
            BigDecimal nbf = pyInt(claims.get("nbf"), "Not Before claim (nbf) must be an integer.");
            if (nbf.compareTo(BigDecimal.valueOf(now)) > 0) {
                throw new InvalidTokenError("The token is not yet valid (nbf)");
            }
        }
        BigDecimal exp = pyInt(claims.get("exp"), "Expiration Time claim (exp) must be an integer.");
        if (exp.compareTo(BigDecimal.valueOf(now)) <= 0) {
            throw new InvalidTokenError("Signature has expired");
        }
        if (!settings.jwtIssuer().equals(claims.get("iss"))) {
            throw new InvalidTokenError("Invalid issuer");
        }
        Object aud = claims.get("aud");
        if (!pyTruthy(aud)) {
            // PyJWT _validate_aud: an empty "aud" counts as missing.
            throw new InvalidTokenError("Token is missing the \"aud\" claim");
        }
        List<?> audienceClaims = aud instanceof String ? List.of(aud) : null;
        if (aud instanceof List) {
            audienceClaims = (List<?>) aud;
        }
        if (audienceClaims == null || audienceClaims.stream().anyMatch(c -> !(c instanceof String))) {
            throw new InvalidTokenError("Invalid claim format in token");
        }
        if (!audienceClaims.contains(settings.jwtAudience())) {
            throw new InvalidTokenError("Audience doesn't match");
        }
    }

    /** Python {@code int(value)} for the JSON types a claim can hold. */
    private static BigDecimal pyInt(Object value, String message) {
        if (value instanceof Boolean) {
            return ((Boolean) value) ? BigDecimal.ONE : BigDecimal.ZERO;
        }
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return BigDecimal.valueOf(((Number) value).longValue());
        }
        if (value instanceof BigInteger) {
            return new BigDecimal((BigInteger) value);
        }
        if (value instanceof Double || value instanceof Float) {
            double number = ((Number) value).doubleValue();
            if (Double.isNaN(number) || Double.isInfinite(number)) {
                throw new InvalidTokenError(message);
            }
            return new BigDecimal(number).setScale(0, java.math.RoundingMode.DOWN);
        }
        if (value instanceof BigDecimal) {
            return ((BigDecimal) value).setScale(0, java.math.RoundingMode.DOWN);
        }
        if (value instanceof String) {
            try {
                return new BigDecimal(new BigInteger(pyStrip((String) value).replace("_", "")));
            } catch (NumberFormatException exc) {
                throw new InvalidTokenError(message, exc);
            }
        }
        // Python raises TypeError here, which decode_token turns into "malformed claims".
        throw new InvalidTokenError("malformed claims");
    }

    /** Python truthiness of a decoded JSON value. */
    private static boolean pyTruthy(Object value) {
        if (value == null || Boolean.FALSE.equals(value)) {
            return false;
        }
        if (value instanceof String) {
            return !((String) value).isEmpty();
        }
        if (value instanceof java.util.Collection) {
            return !((java.util.Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof BigDecimal) {
            return ((BigDecimal) value).signum() != 0;
        }
        if (value instanceof BigInteger) {
            return ((BigInteger) value).signum() != 0;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0d;
        }
        return true;
    }

    private static boolean isExactInt(Object value) {
        return value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte
                || value instanceof BigInteger;
    }

    private static String pyStrip(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isPySpace(text.charAt(start))) {
            start++;
        }
        while (end > start && isPySpace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean isPySpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || (c >= 0x1c && c <= 0x1f) || c == 0x85;
    }

    private static java.security.interfaces.RSAPublicKey parseRsaPublicKey(byte[] pem) {
        Object parsed;
        try (PEMParser parser = new PEMParser(new StringReader(new String(pem, StandardCharsets.UTF_8)))) {
            parsed = parser.readObject();
        } catch (IOException | RuntimeException exc) {
            throw new InvalidTokenError("Could not deserialize key data.", exc);
        }
        SubjectPublicKeyInfo info = toPublicKeyInfo(parsed).orElseThrow(
                () -> new InvalidTokenError("Could not deserialize key data."));
        PublicKey key;
        try {
            key = new JcaPEMKeyConverter().getPublicKey(info);
        } catch (IOException | RuntimeException exc) {
            throw new InvalidTokenError("Could not deserialize key data.", exc);
        }
        if (!(key instanceof java.security.interfaces.RSAPublicKey)) {
            throw new InvalidTokenError("Expecting a PEM-formatted key.");
        }
        return (java.security.interfaces.RSAPublicKey) key;
    }

    private static Optional<SubjectPublicKeyInfo> toPublicKeyInfo(Object parsed) {
        if (parsed instanceof SubjectPublicKeyInfo) {
            return Optional.of((SubjectPublicKeyInfo) parsed);
        }
        if (parsed instanceof RSAPublicKey) {
            try {
                return Optional.of(new SubjectPublicKeyInfo(
                        new AlgorithmIdentifier(PKCSObjectIdentifiers.rsaEncryption, DERNull.INSTANCE),
                        (RSAPublicKey) parsed));
            } catch (IOException exc) {
                throw new InvalidTokenError("Could not deserialize key data.", exc);
            }
        }
        return Optional.empty();
    }
}
