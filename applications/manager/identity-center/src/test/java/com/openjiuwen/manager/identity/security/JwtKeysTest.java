/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Tests for {@link JwtKeys} (port of identity_center/security/jwt_keys.py).
 *
 * @since 2026-12-18
 */
class JwtKeysTest {
    private static final String TABLE = IdentityModels.AUTH_JWT_SIGNING_KEY_TABLE_DEF.tableName();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-02T03:04:05.123456789Z"), ZoneOffset.UTC);

    @TempDir
    Path dir;

    @Test
    void getOrCreateJwtSigningKey_emptyTable_persistsSingletonRowLikePython() throws Exception {
        // Given
        DbHandler handler = SecurityTestSupport.openDb(dir);
        JwtKeys keys = new JwtKeys(CLOCK);

        // When
        JwtSigningKey key = keys.getOrCreateJwtSigningKey(handler);

        // Then: one row keyed "default" with RS256 PKCS#8/SPKI PEM text, v1, sha256(public PEM) fingerprint
        Map<String, Object> row = handler.get(TABLE, Map.of("key_id", "default")).orElseThrow();
        assertThat(row.get("sign_alg")).isEqualTo("RS256");
        assertThat(row.get("key_version")).isEqualTo("v1");
        assertThat(row.get("private_key")).isEqualTo(new String(key.privatePem(), StandardCharsets.UTF_8));
        assertThat(row.get("public_key")).isEqualTo(new String(key.publicPem(), StandardCharsets.UTF_8));
        String expectedFp = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.publicPem()));
        assertThat(key.fingerprint()).isEqualTo(expectedFp).isEqualTo(row.get("fingerprint"));
        assertThat(key.keyVersion()).isEqualTo("v1");
        assertThat(new String(key.privatePem(), StandardCharsets.US_ASCII))
                .startsWith("-----BEGIN PRIVATE KEY-----\n").endsWith("\n-----END PRIVATE KEY-----\n");
        assertThat(new String(key.publicPem(), StandardCharsets.US_ASCII))
                .startsWith("-----BEGIN PUBLIC KEY-----\n").endsWith("\n-----END PUBLIC KEY-----\n");
        RSAPublicKey pub = (RSAPublicKey) KeyFactory.getInstance("RSA")
                .generatePublic(new X509EncodedKeySpec(JwtKeys.pemToDer(key.publicPem())));
        assertThat(pub.getModulus().bitLength()).isEqualTo(2048);
        assertThat(pub.getPublicExponent().intValue()).isEqualTo(65537);
        assertThat(handler.countRecords(TABLE, Map.of())).isEqualTo(1);
    }

    @Test
    void getOrCreateJwtSigningKey_calledTwice_returnsSameKey() {
        // Given
        DbHandler handler = SecurityTestSupport.openDb(dir);
        JwtKeys keys = new JwtKeys(CLOCK);
        JwtSigningKey first = keys.getOrCreateJwtSigningKey(handler);

        // When
        JwtSigningKey second = new JwtKeys(CLOCK).getOrCreateJwtSigningKey(handler);

        // Then: every replica reads the same row
        assertThat(second).isEqualTo(first);
        assertThat(handler.countRecords(TABLE, Map.of())).isEqualTo(1);
    }

    @Test
    void loadSigningKey_pythonBootstrappedRow_usesPythonPemVerbatim() {
        // Given: the row a Python replica wrote
        DbHandler handler = SecurityTestSupport.openDb(dir);
        SecurityTestSupport.insertGoldenKey(handler);
        JwtKeys keys = new JwtKeys(CLOCK);

        // When
        JwtSigningKey key = keys.loadSigningKey(handler);

        // Then
        String privatePem = SecurityTestSupport.golden().get("private_pem").asText();
        String publicPem = SecurityTestSupport.golden().get("public_pem").asText();
        assertThat(key.fingerprint()).isEqualTo(SecurityTestSupport.golden().get("fingerprint").asText());
        assertThat(keys.privatePem()).isEqualTo(privatePem.getBytes(StandardCharsets.UTF_8));
        assertThat(keys.publicPem()).isEqualTo(publicPem.getBytes(StandardCharsets.UTF_8));
        assertThat(keys.publicKey().getModulus()).isEqualTo(
                ((java.security.interfaces.RSAPrivateCrtKey) keys.privateKey()).getModulus());
    }

    @Test
    void toPem_pythonKeyDer_reencodesByteIdenticalToCryptography() throws Exception {
        // Given: DER of the Python-generated key, re-encoded by the JCA as Java would when generating
        String privatePem = SecurityTestSupport.golden().get("private_pem").asText();
        String publicPem = SecurityTestSupport.golden().get("public_pem").asText();
        KeyFactory factory = KeyFactory.getInstance("RSA");
        byte[] privDer = factory.generatePrivate(new PKCS8EncodedKeySpec(
                JwtKeys.pemToDer(privatePem.getBytes(StandardCharsets.US_ASCII)))).getEncoded();
        byte[] pubDer = factory.generatePublic(new X509EncodedKeySpec(
                JwtKeys.pemToDer(publicPem.getBytes(StandardCharsets.US_ASCII)))).getEncoded();

        // When
        String javaPrivate = new String(JwtKeys.toPem("PRIVATE KEY", privDer), StandardCharsets.US_ASCII);
        String javaPublic = new String(JwtKeys.toPem("PUBLIC KEY", pubDer), StandardCharsets.US_ASCII);

        // Then: PKCS#8 / SPKI DER and 64-column PEM framing match cryptography's output
        assertThat(javaPrivate).isEqualTo(privatePem);
        assertThat(javaPublic).isEqualTo(publicPem);
    }

    @Test
    void privatePem_notLoaded_raisesRuntimeError() {
        // Given
        JwtKeys keys = new JwtKeys(CLOCK);

        // When / Then
        assertThatThrownBy(keys::privatePem).isInstanceOf(IllegalStateException.class)
                .hasMessage("JWT signing key not loaded; call load_signing_key(handler) at startup");
        assertThatThrownBy(keys::publicPem).isInstanceOf(IllegalStateException.class)
                .hasMessage("JWT signing key not loaded; call load_signing_key(handler) at startup");
    }

    @Test
    void getOrCreateJwtSigningKey_concurrentInsertLost_returnsWinnerRow() {
        // Given: the first read misses, the insert fails (another replica won), the re-read finds its row
        DbHandler handler = mock(DbHandler.class);
        Map<String, Object> winner = Map.of("key_id", "default", "private_key", "PRIV", "public_key", "PUB",
                "fingerprint", "fp");
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.empty(), Optional.of(winner));
        when(handler.create(eq(TABLE), any())).thenThrow(new IllegalStateException("UNIQUE constraint failed"));

        // When
        JwtSigningKey key = new JwtKeys(CLOCK).getOrCreateJwtSigningKey(handler);

        // Then: missing key_version falls back to "v1" like getattr(row, "key_version", _VERSION)
        assertThat(key).isEqualTo(new JwtSigningKey("v1", "PRIV".getBytes(StandardCharsets.UTF_8),
                "PUB".getBytes(StandardCharsets.UTF_8), "fp"));
    }

    @Test
    void getOrCreateJwtSigningKey_insertFailsAndNoRow_rethrows() {
        // Given
        DbHandler handler = mock(DbHandler.class);
        when(handler.get(eq(TABLE), anyMap())).thenReturn(Optional.empty());
        IllegalStateException failure = new IllegalStateException("db down");
        when(handler.create(eq(TABLE), any())).thenThrow(failure);

        // When / Then
        assertThatThrownBy(() -> new JwtKeys(CLOCK).getOrCreateJwtSigningKey(handler)).isSameAs(failure);
    }

    @Test
    void jwtSigningKey_toString_neverPrintsPrivateKey() {
        // Given
        JwtSigningKey key = new JwtSigningKey("v1", "SECRET".getBytes(StandardCharsets.UTF_8),
                "PUB".getBytes(StandardCharsets.UTF_8), "fp");

        // When / Then
        assertThat(key.toString()).doesNotContain("SECRET");
        assertThat(List.of(key)).contains(new JwtSigningKey("v1", "SECRET".getBytes(StandardCharsets.UTF_8),
                "PUB".getBytes(StandardCharsets.UTF_8), "fp"));
    }
}
