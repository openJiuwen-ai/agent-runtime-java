/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.util.Base64URL;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * Tests for {@link JwtVerify}.
 *
 * <p>Port of the token checks of manager_server/tests/unit_tests/test_management_authentication.py
 * ({@code test_required_access_claims}, {@code test_invalid_claims},
 * {@code test_signature_rotation_and_public_key_outage},
 * {@code test_forged_signature_and_wrong_algorithm_are_rejected}) at the {@code decode_token} level; the HTTP status
 * mapping (401/503) belongs to the auth guard. The Identity public key is served by a loopback JDK HTTP server.
 */
class JwtVerifyTest {
    private static final long NOW = 1_800_000_000L;
    private static final String ISSUER = "openjiuwen-identity";
    private static final String AUDIENCE = "openjiuwen";
    private static final KeyPair SIGNING_KEY = rsa();

    private HttpServer server;
    private final AtomicReference<byte[]> servedPem = new AtomicReference<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger fetches = new AtomicInteger();
    private final List<Duration> sleeps = new ArrayList<>();
    private JwtVerify verifier;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/auth/public_key", exchange -> {
            fetches.incrementAndGet();
            byte[] body = servedPem.get() == null ? new byte[0] : servedPem.get();
            exchange.sendResponseHeaders(status.get(), body.length == 0 ? -1 : body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        servedPem.set(pem(SIGNING_KEY));
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/auth/public_key";
        Map<String, String> env = Map.of("IDENTITY_PUBLIC_KEY_URL", url);
        Settings settings = new Settings(env::get);
        verifier = new JwtVerify(settings, HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build(),
                Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC), sleeps::add);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static KeyPair rsa() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException(exc);
        }
    }

    private static byte[] pem(KeyPair pair) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(pair.getPublic().getEncoded());
        return ("-----BEGIN PUBLIC KEY-----\n" + body + "\n-----END PUBLIC KEY-----\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    private static Map<String, Object> claims() {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", "regular");
        claims.put("iss", ISSUER);
        claims.put("aud", AUDIENCE);
        claims.put("exp", NOW + 600);
        claims.put("iat", NOW);
        claims.put("typ", "access");
        claims.put("surface", "manager");
        claims.put("groups", List.of());
        claims.put("is_admin", false);
        return claims;
    }

    private static String token(KeyPair key, Map<String, Object> claims) {
        try {
            JWSObject jws = new JWSObject(new JWSHeader(JWSAlgorithm.RS256), new Payload(claims));
            jws.sign(new RSASSASigner(key.getPrivate()));
            return jws.serialize();
        } catch (JOSEException exc) {
            throw new IllegalStateException(exc);
        }
    }

    private static Map<String, Object> with(String key, Object value) {
        Map<String, Object> claims = claims();
        claims.put(key, value);
        return claims;
    }

    @Test
    void decodeToken_validAccessToken_returnsClaimsAndCachesKey() {
        // Given a valid access token
        String token = token(SIGNING_KEY, claims());

        // When decoding twice
        Map<String, Object> first = verifier.decodeToken(token);
        Map<String, Object> second = verifier.decodeToken(token);

        // Then the claims are returned and the public key was fetched once
        assertThat(first.get("sub")).isEqualTo("regular");
        assertThat(first.get("surface")).isEqualTo("manager");
        assertThat(second).isEqualTo(first);
        assertThat(fetches.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"exp", "iat", "sub", "iss", "aud", "typ"})
    void decodeToken_requiredClaimMissing_isRejected(String claim) {
        // Given a token without one required claim
        Map<String, Object> claims = claims();
        claims.remove(claim);
        String token = token(SIGNING_KEY, claims);

        // When / Then decoding fails with an invalid-token error
        assertThatThrownBy(() -> verifier.decodeToken(token)).isInstanceOf(InvalidTokenError.class);
    }

    static Stream<Map<String, Object>> invalidClaims() {
        Map<String, Object> nullExp = claims();
        nullExp.put("exp", null);
        return Stream.of(
                with("exp", 1),
                with("iat", NOW + 86400),
                with("iss", "wrong"),
                with("aud", "wrong"),
                with("aud", ""),
                with("aud", List.of()),
                with("sub", ""),
                with("sub", "  "),
                with("sub", 1),
                with("typ", "refresh"),
                with("groups", "admin"),
                with("groups", List.of(1)),
                nullExp,
                with("iat", List.of()),
                with("exp", true),
                with("exp", "12345678900"),
                with("exp", (double) (NOW + 600)),
                with("nbf", NOW + 60));
    }

    @ParameterizedTest
    @MethodSource("invalidClaims")
    void decodeToken_invalidClaims_isRejected(Map<String, Object> claims) {
        // Given a correctly signed token with an invalid claim
        String token = token(SIGNING_KEY, claims);

        // When / Then decoding fails with an invalid-token error
        assertThatThrownBy(() -> verifier.decodeToken(token)).isInstanceOf(InvalidTokenError.class);
    }

    @Test
    void decodeToken_audienceList_acceptsMatchingEntry() {
        // Given an audience list containing the configured audience
        String token = token(SIGNING_KEY, with("aud", List.of("other", AUDIENCE)));

        // When / Then the token is accepted
        assertThat(verifier.decodeToken(token).get("sub")).isEqualTo("regular");
    }

    @Test
    void decodeToken_rotatedSigningKey_refetchesOnceAndSucceeds() {
        // Given a cached key and an Identity service that rotated to a new key
        verifier.decodeToken(token(SIGNING_KEY, claims()));
        KeyPair rotated = rsa();
        servedPem.set(pem(rotated));

        // When decoding a token signed with the rotated key
        Map<String, Object> claims = verifier.decodeToken(token(rotated, claims()));

        // Then the key was force-refreshed exactly once more
        assertThat(claims.get("sub")).isEqualTo("regular");
        assertThat(fetches.get()).isEqualTo(2);
    }

    @Test
    void decodeToken_publicKeyOutage_raisesUnavailableAfterFiveAttempts() {
        // Given an Identity service that keeps failing
        status.set(500);
        String token = token(SIGNING_KEY, claims());

        // When / Then the fetch is retried five times with 1, 2, 4, 8, 8 second back-off
        assertThatThrownBy(() -> verifier.decodeToken(token)).isInstanceOf(PublicKeyUnavailableError.class)
                .hasMessage("cannot fetch identity public key");
        assertThat(fetches.get()).isEqualTo(5);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4),
                Duration.ofSeconds(8), Duration.ofSeconds(8));
    }

    @Test
    void decodeToken_forgedSignatureAndWrongAlgorithms_areRejected() throws JOSEException {
        // Given tokens signed with another RSA key, with HS256 and with alg=none
        String otherKey = token(rsa(), claims());
        JWSObject hs = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(claims()));
        byte[] secret = new byte[32];
        Arrays.fill(secret, (byte) 'k');
        hs.sign(new MACSigner(secret));
        String hs256 = hs.serialize();
        String none = Base64URL.encode("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "."
                + Base64URL.encode(new Payload(claims()).toString()) + ".";

        // When / Then every one is rejected as an invalid token
        for (String invalid : List.of(otherKey, hs256, none)) {
            assertThatThrownBy(() -> verifier.decodeToken(invalid)).isInstanceOf(InvalidTokenError.class);
        }
        // and the forged RSA signature triggered exactly one forced refresh
        assertThat(fetches.get()).isEqualTo(2);
    }

    /** Signs a compact RS256 JWS with a raw protected header, as PyJWT would accept it on the wire. */
    private static String rawToken(String headerJson, Map<String, Object> claims) throws Exception {
        String input = Base64URL.encode(headerJson) + "." + Base64URL.encode(new Payload(claims).toString());
        Signature rsa = Signature.getInstance("SHA256withRSA");
        rsa.initSign(SIGNING_KEY.getPrivate());
        rsa.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + Base64URL.encode(rsa.sign());
    }

    @Test
    void decodeToken_nonStringJti_isRejectedWithoutKeyRefresh() {
        // Given a validly signed token whose jti is a number (PyJWT verify_jti)
        String token = token(SIGNING_KEY, with("jti", 123));

        // When / Then it is an invalid token and no forced refresh happens
        assertThatThrownBy(() -> verifier.decodeToken(token)).isInstanceOf(InvalidTokenError.class)
                .hasMessage("JWT ID must be a string");
        assertThat(fetches.get()).isEqualTo(1);
        assertThat(verifier.decodeToken(token(SIGNING_KEY, with("jti", "abc")))).containsEntry("jti", "abc");
    }

    @Test
    void decodeToken_critB64True_isAcceptedLikePyJwt() throws Exception {
        // Given a token that lists the supported "b64" extension as critical with b64=true
        String token = rawToken("{\"alg\":\"RS256\",\"typ\":\"JWT\",\"b64\":true,\"crit\":[\"b64\"]}", claims());

        // When / Then it decodes
        assertThat(verifier.decodeToken(token)).containsEntry("sub", "regular");
    }

    @Test
    void decodeToken_unsupportedOrInvalidCrit_isRejectedWithoutKeyRefresh() throws Exception {
        // Given tokens with an unknown critical extension, a missing b64 header and b64=false
        String unknown = rawToken("{\"alg\":\"RS256\",\"crit\":[\"exp\"],\"exp\":1}", claims());
        String missing = rawToken("{\"alg\":\"RS256\",\"crit\":[\"b64\"]}", claims());
        String detached = rawToken("{\"alg\":\"RS256\",\"b64\":false,\"crit\":[\"b64\"]}", claims());

        // When / Then each is an invalid token with the PyJWT message, and none forces a key refresh
        assertThatThrownBy(() -> verifier.decodeToken(unknown)).isInstanceOf(InvalidTokenError.class)
                .isNotInstanceOf(InvalidSignatureError.class).hasMessage("Unsupported critical extension: exp");
        assertThatThrownBy(() -> verifier.decodeToken(missing)).isInstanceOf(InvalidTokenError.class)
                .hasMessage("Critical extension 'b64' is missing from headers");
        assertThatThrownBy(() -> verifier.decodeToken(detached)).isInstanceOf(InvalidTokenError.class)
                .hasMessage("Payload segment must be empty when 'b64' is false.");
        assertThat(fetches.get()).isEqualTo(1);
    }

    @Test
    void decodeToken_garbageToken_isRejected() {
        // Given / When / Then a malformed token is an invalid token
        assertThatThrownBy(() -> verifier.decodeToken("not-a-jwt")).isInstanceOf(InvalidTokenError.class);
    }
}
