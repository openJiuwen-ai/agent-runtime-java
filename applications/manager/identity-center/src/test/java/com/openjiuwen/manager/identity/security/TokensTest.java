/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.manager.identity.infrastructure.Settings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Tests for {@link Tokens} (port of identity_center/security/tokens.py). The golden cases were produced by PyJWT
 * 2.15.1 ({@code security/gen_golden.py}), so they pin issuing byte-for-byte and validation error-for-error.
 *
 * @since 2026-12-18
 */
class TokensTest {
    private static final Settings DEFAULT_SETTINGS = Settings.of(Map.of());

    @TempDir
    Path dir;

    @Test
    void issueAccessToken_pythonGoldenClaims_byteIdenticalToPyJwt() throws Exception {
        // Given: the Python key, the Python clock instant and the Python jti for each golden case
        JwtKeys keys = SecurityTestSupport.goldenKeys(dir);
        Clock clock = Clock.fixed(Instant.parse("2026-01-02T03:04:05.123456Z"), ZoneOffset.UTC);
        for (JsonNode c : SecurityTestSupport.golden().get("issued")) {
            Settings settings = Settings.of(Map.of("IDENTITY_ACCESS_TTL", c.get("ttl").asText()));
            UUID jti = c.get("jti").asText().length() == 36 ? UUID.fromString(c.get("jti").asText()) : null;
            if (jti == null) {
                continue;
            }
            Tokens tokens = new Tokens(settings, keys, clock, () -> jti);
            List<String> groups = c.get("groups").isNull() ? null : strings(c.get("groups"));
            String displayName = c.get("display_name").isNull() ? null : c.get("display_name").asText();

            // When
            Tokens.IssuedAccessToken issued = tokens.issueAccessToken(c.get("user_id").asText(), displayName,
                    c.get("is_admin").asBoolean(), groups, c.get("surface").asText());

            // Then
            assertThat(issued.accessToken()).isEqualTo(c.get("token").asText());
            assertThat(issued.expiresIn()).isEqualTo(c.get("ttl").asInt());
        }
    }

    @Test
    void encodeRs256_nonUuidJtiGoldenCase_byteIdenticalToPyJwt() throws Exception {
        // Given: the golden case whose jti is not a UUID (built directly as the payload Python signs)
        JwtKeys keys = SecurityTestSupport.goldenKeys(dir);
        Tokens tokens = new Tokens(DEFAULT_SETTINGS, keys, SecurityTestSupport.DECODE_CLOCK);
        JsonNode c = SecurityTestSupport.golden().get("issued").get(2);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", "x");
        payload.put("name", "x");
        payload.put("is_admin", false);
        payload.put("groups", List.of());
        payload.put("iss", "openjiuwen-identity");
        payload.put("aud", "openjiuwen");
        payload.put("iat", c.get("iat").asLong());
        payload.put("exp", c.get("iat").asLong());
        payload.put("jti", "j");
        payload.put("typ", "access");
        payload.put("surface", "manager");

        // When
        String token = tokens.encodeRs256(payload);

        // Then
        assertThat(token).isEqualTo(c.get("token").asText());
    }

    @Test
    void issueAccessToken_defaults_claimsMatchPythonShape() {
        // Given
        JwtKeys keys = SecurityTestSupport.goldenKeys(dir);
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L, 999_999_999), ZoneOffset.UTC);
        Tokens tokens = new Tokens(DEFAULT_SETTINGS, keys, clock);

        // When
        Tokens.IssuedAccessToken issued = tokens.issueAccessToken("alice");
        Map<String, Object> claims = tokens.decodeAccessToken(issued.accessToken());

        // Then: header is PyJWT's sorted header and the claims follow tokens.py
        String header = new String(Base64.getUrlDecoder().decode(issued.accessToken().split("\\.")[0]),
                StandardCharsets.US_ASCII);
        assertThat(header).isEqualTo("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
        assertThat(issued.expiresIn()).isEqualTo(1800);
        assertThat(new ArrayList<>(claims.keySet())).containsExactly(
                "sub", "name", "is_admin", "groups", "iss", "aud", "iat", "exp", "jti", "typ", "surface");
        assertThat(claims.get("sub")).isEqualTo("alice");
        assertThat(claims.get("name")).isEqualTo("alice");
        assertThat(claims.get("is_admin")).isEqualTo(false);
        assertThat(claims.get("groups")).isEqualTo(List.of());
        assertThat(claims.get("iss")).isEqualTo("openjiuwen-identity");
        assertThat(claims.get("aud")).isEqualTo("openjiuwen");
        assertThat(claims.get("iat")).isEqualTo(1_800_000_000L);
        assertThat(claims.get("exp")).isEqualTo(1_800_001_800L);
        assertThat(UUID.fromString((String) claims.get("jti")).version()).isEqualTo(4);
        assertThat(claims.get("typ")).isEqualTo("access");
        assertThat(claims.get("surface")).isEqualTo("manager");
    }

    @Test
    void issueAccessToken_envOverrides_useIssuerAudienceAndTtl() {
        // Given
        JwtKeys keys = SecurityTestSupport.goldenKeys(dir);
        Settings settings = Settings.of(Map.of("IDENTITY_JWT_ISSUER", "iss-x", "IDENTITY_JWT_AUDIENCE", "aud-x",
                "IDENTITY_ACCESS_TTL", "60"));
        Tokens tokens = new Tokens(settings, keys, SecurityTestSupport.DECODE_CLOCK);

        // When
        Tokens.IssuedAccessToken issued = tokens.issueAccessToken("u", "User", true, List.of("g"), "user");
        Map<String, Object> claims = tokens.decodeAccessToken(issued.accessToken());

        // Then
        assertThat(issued.expiresIn()).isEqualTo(60);
        assertThat(claims).containsEntry("iss", "iss-x").containsEntry("aud", "aud-x")
                .containsEntry("is_admin", true).containsEntry("groups", List.of("g"))
                .containsEntry("name", "User").containsEntry("surface", "user")
                .containsEntry("exp", 1_800_000_060L);
        assertThatThrownBy(() -> new Tokens(DEFAULT_SETTINGS, keys, SecurityTestSupport.DECODE_CLOCK)
                .decodeAccessToken(issued.accessToken()))
                .isInstanceOf(PyJWTError.class).hasMessage("Invalid issuer");
    }

    @Test
    void decodeAccessToken_atExpiry_expiredOneSecondEarlierValid() {
        // Given: a token issued at t with ttl 1800
        JwtKeys keys = SecurityTestSupport.goldenKeys(dir);
        long t = 1_800_000_000L;
        String token = new Tokens(DEFAULT_SETTINGS, keys, Clock.fixed(Instant.ofEpochSecond(t), ZoneOffset.UTC))
                .issueAccessToken("u").accessToken();
        Tokens almost = new Tokens(DEFAULT_SETTINGS, keys,
                Clock.fixed(Instant.ofEpochSecond(t + 1799, 999_000_000), ZoneOffset.UTC));
        Tokens atExp = new Tokens(DEFAULT_SETTINGS, keys, Clock.fixed(Instant.ofEpochSecond(t + 1800), ZoneOffset.UTC));
        Tokens beforeIat = new Tokens(DEFAULT_SETTINGS, keys,
                Clock.fixed(Instant.ofEpochSecond(t - 1, 999_000_000), ZoneOffset.UTC));

        // When / Then: exp <= now is expired (zero leeway); iat > now is immature
        assertThat(almost.decodeAccessToken(token)).containsEntry("sub", "u");
        PyJWTError expired = catchThrowableOfType(PyJWTError.class, () -> atExp.decodeAccessToken(token));
        assertThat(expired.kind()).isEqualTo("ExpiredSignatureError");
        assertThat(expired).hasMessage("Signature has expired");
        PyJWTError immature = catchThrowableOfType(PyJWTError.class, () -> beforeIat.decodeAccessToken(token));
        assertThat(immature.kind()).isEqualTo("ImmatureSignatureError");
    }

    @Test
    void decodeAccessToken_pythonGoldenCases_sameClaimsOrSameError() throws Exception {
        // Given: tokens built and decoded by PyJWT 2.15.1 with the same options as decode_access_token
        Tokens tokens = new Tokens(DEFAULT_SETTINGS, SecurityTestSupport.goldenKeys(dir),
                SecurityTestSupport.DECODE_CLOCK);
        Iterator<Map.Entry<String, JsonNode>> cases = SecurityTestSupport.golden().get("decode").fields();
        while (cases.hasNext()) {
            Map.Entry<String, JsonNode> entry = cases.next();
            String name = entry.getKey();
            JsonNode c = entry.getValue();
            String token = c.get("token").asText();
            if (c.has("claims")) {
                // When / Then: accepted with the same claims
                Map<String, Object> expected = SecurityTestSupport.JSON.convertValue(c.get("claims"), Map.class);
                assertThat(tokens.decodeAccessToken(token)).as(name).isEqualTo(normalise(expected));
                continue;
            }
            String kind = c.get("error").asText();
            assertThat(kind).as(name + " must be a PyJWTError in Python").doesNotStartWith("!");
            // When
            PyJWTError error = catchThrowableOfType(PyJWTError.class, () -> tokens.decodeAccessToken(token));
            // Then: same PyJWT class and message (JSON parser wording is library specific: prefix only)
            assertThat(error).as(name).isNotNull();
            assertThat(error.kind()).as(name).isEqualTo(kind);
            String message = c.get("message").asText();
            if (message.contains(": Expecting") || message.contains(": Extra data")) {
                assertThat(error.getMessage()).as(name).startsWith(message.substring(0, message.indexOf(": ") + 2));
            } else {
                assertThat(error.getMessage()).as(name).isEqualTo(message);
            }
        }
    }

    @Test
    void decodeAccessToken_nullToken_decodeError() {
        // Given
        Tokens tokens = new Tokens(DEFAULT_SETTINGS, SecurityTestSupport.goldenKeys(dir),
                SecurityTestSupport.DECODE_CLOCK);

        // When
        PyJWTError error = catchThrowableOfType(PyJWTError.class, () -> tokens.decodeAccessToken(null));

        // Then
        assertThat(error.kind()).isEqualTo("DecodeError");
    }

    @Test
    void decodeAccessToken_tokenSignedWithOtherKey_invalidSignature() throws Exception {
        // Given: a token from a different (freshly generated) key pair
        JwtKeys other = new JwtKeys(Clock.systemUTC());
        other.loadSigningKey(SecurityTestSupport.openDb(Files.createDirectories(dir.resolve("other"))));
        String foreign = new Tokens(DEFAULT_SETTINGS, other, SecurityTestSupport.DECODE_CLOCK)
                .issueAccessToken("u").accessToken();
        Tokens tokens = new Tokens(DEFAULT_SETTINGS, SecurityTestSupport.goldenKeys(dir),
                SecurityTestSupport.DECODE_CLOCK);

        // When
        PyJWTError error = catchThrowableOfType(PyJWTError.class, () -> tokens.decodeAccessToken(foreign));

        // Then
        assertThat(error.kind()).isEqualTo("InvalidSignatureError");
        assertThat(error).hasMessage("Signature verification failed");
    }

    @Test
    void issueAccessToken_keyNotLoaded_runtimeError() {
        // Given
        Tokens tokens = new Tokens(DEFAULT_SETTINGS, new JwtKeys(Clock.systemUTC()), SecurityTestSupport.DECODE_CLOCK);

        // When / Then: private_pem() raises RuntimeError in Python
        assertThatThrownBy(() -> tokens.issueAccessToken("u"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("JWT signing key not loaded; call load_signing_key(handler) at startup");
    }

    @Test
    void pyInt_pythonIntConversions_matchPython() {
        // Given / When / Then: int() semantics used for iat/nbf/exp
        assertThat(Tokens.pyInt(" 12 ", "k", "m")).isEqualTo(BigInteger.valueOf(12));
        assertThat(Tokens.pyInt("-1_000", "k", "m")).isEqualTo(BigInteger.valueOf(-1000));
        assertThat(Tokens.pyInt(-2.9, "k", "m")).isEqualTo(BigInteger.valueOf(-2));
        assertThat(Tokens.pyInt(true, "k", "m")).isEqualTo(BigInteger.ONE);
        assertThat(Tokens.pyInt("\u0661\u0662", "k", "m")).isEqualTo(BigInteger.valueOf(12));
        for (Object bad : new Object[] {"1__0", "_1", "1_", "", " ", "1.5", "0x10", Double.NaN, List.of(1)}) {
            assertThatThrownBy(() -> Tokens.pyInt(bad, "DecodeError", "m")).as(String.valueOf(bad))
                    .isInstanceOf(PyJWTError.class).hasMessage("m");
        }
    }

    @Test
    void pyJsonDumps_escapes_matchPythonEnsureAscii() {
        // Given
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("a", "\u00e9\"\\/\n\u007f\uD83D\uDE00");
        value.put("b", List.of(1L, true));
        value.put("c", null);

        // When
        String json = Tokens.PyJson.dumps(value);

        // Then: json.dumps(value, separators=(",", ":"))
        assertThat(json).isEqualTo("{\"a\":\"\\u00e9\\\"\\\\/\\n\\u007f\\ud83d\\ude00\",\"b\":[1,true],\"c\":null}");
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(node -> out.add(node.asText()));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Object normalise(Object value) {
        if (value instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            ((Map<String, Object>) value).forEach((k, v) -> out.put(k, normalise(v)));
            return out;
        }
        if (value instanceof List) {
            List<Object> out = new ArrayList<>();
            ((List<Object>) value).forEach(item -> out.add(normalise(item)));
            return out;
        }
        if (value instanceof Integer) {
            return ((Integer) value).longValue();
        }
        return value;
    }
}
