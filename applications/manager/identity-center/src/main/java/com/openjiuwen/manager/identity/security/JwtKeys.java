/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.security;

import com.openjiuwen.manager.identity.infrastructure.Utils;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Port of identity_center/security/jwt_keys.py.
 *
 * <p>JWT signing key (RS256) bootstrapped into the database: generated once, stored in the identity database,
 * and every replica reads the same row. Kubernetes multi-replica deployments are consistent by construction
 * (the DB is the shared key store; no Secret synchronisation is needed). Only this service holds the private
 * key (it issues access JWTs); the public key is exposed through {@code /v1/auth/public_key} so resource servers
 * can verify signatures locally.
 *
 * <p>The persistence pattern follows claw_manager's existing {@code get_or_create_manager_signing_key}, but the
 * table, database and algorithm are all independent (table {@code auth_jwt_signing_key}, RSA PEM text); the
 * method is named {@code getOrCreateJwtSigningKey} to make the distinction clear.
 *
 * <p>The module-level process cache ({@code _PRIVATE_PEM}/{@code _PUBLIC_PEM}) lives in this singleton bean and
 * is filled by {@link #loadSigningKey(DbHandler)} at startup.
 *
 * @since 2026-12-18
 */
@Component
public class JwtKeys {
    private static final Logger LOG = LoggerFactory.getLogger(JwtKeys.class);

    private static final String TABLE = IdentityModels.AUTH_JWT_SIGNING_KEY_TABLE_DEF.tableName();
    private static final String SINGLETON_KEY_ID = "default";
    private static final String ALG = "RS256";
    private static final String VERSION = "v1";
    private static final String NOT_LOADED =
            "JWT signing key not loaded; call load_signing_key(handler) at startup";

    private final Clock clock;

    /** In-process cache, filled by {@link #loadSigningKey(DbHandler)} at startup. */
    private volatile Loaded loaded;

    /**
     * Creates the bean.
     *
     * @param clockProvider optional clock bean; defaults to {@link Clock#systemUTC()}
     */
    @Autowired
    public JwtKeys(ObjectProvider<Clock> clockProvider) {
        this(clockProvider.getIfAvailable(Clock::systemUTC));
    }

    /**
     * Creates the bean with an explicit clock (tests).
     *
     * @param clock clock used for {@code created_at}/{@code updated_at}
     */
    public JwtKeys(Clock clock) {
        this.clock = clock;
    }

    /**
     * Reads the JWT signing key; when it does not exist, generates RSA-2048 and persists it
     * (singleton row, idempotent, safe under concurrency).
     *
     * @param handler identity database handler
     * @return the signing key shared by all replicas
     */
    public JwtSigningKey getOrCreateJwtSigningKey(DbHandler handler) {
        Optional<Map<String, Object>> existing = handler.get(TABLE, Map.of("key_id", SINGLETON_KEY_ID));
        if (existing.isPresent()) {
            return rowToKey(existing.get());
        }

        byte[][] pems = generateKeypair();
        byte[] privPem = pems[0];
        byte[] pubPem = pems[1];
        String fingerprint = sha256Hex(pubPem);
        OffsetDateTime now = Utils.utcNow(clock);
        try {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key_id", SINGLETON_KEY_ID);
            row.put("sign_alg", ALG);
            row.put("private_key", new String(privPem, StandardCharsets.UTF_8));
            row.put("public_key", new String(pubPem, StandardCharsets.UTF_8));
            row.put("key_version", VERSION);
            row.put("fingerprint", fingerprint);
            row.put("created_at", now);
            row.put("updated_at", now);
            handler.create(TABLE, row);
            LOG.info("[jwt] generated & persisted RS256 signing key version={} fp={}", VERSION,
                    fingerprint.substring(0, 16));
        } catch (RuntimeException exc) {
            // Mirrors the Python `except Exception`: under concurrency another replica may have created the row
            // first -> read it back and return that row (guarantees every replica uses the same key).
            Optional<Map<String, Object>> again = handler.get(TABLE, Map.of("key_id", SINGLETON_KEY_ID));
            if (again.isPresent()) {
                return rowToKey(again.get());
            }
            throw exc;
        }
        return new JwtSigningKey(VERSION, privPem, pubPem, fingerprint);
    }

    /**
     * Called at startup: bootstraps the key into the DB and fills the process cache.
     *
     * @param handler identity database handler
     * @return the loaded signing key
     */
    public JwtSigningKey loadSigningKey(DbHandler handler) {
        JwtSigningKey key = getOrCreateJwtSigningKey(handler);
        loaded = new Loaded(key.privatePem(), key.publicPem());
        LOG.info("[jwt] loaded signing key from DB version={} fp={}", key.keyVersion(),
                prefix(key.fingerprint(), 16));
        return key;
    }

    /**
     * Returns the cached private key PEM bytes.
     *
     * @return PKCS#8 private key PEM bytes
     * @throws IllegalStateException when {@link #loadSigningKey(DbHandler)} has not run yet
     */
    public byte[] privatePem() {
        return requireLoaded().privatePem.clone();
    }

    /**
     * Returns the cached public key PEM bytes.
     *
     * @return SubjectPublicKeyInfo public key PEM bytes
     * @throws IllegalStateException when {@link #loadSigningKey(DbHandler)} has not run yet
     */
    public byte[] publicPem() {
        return requireLoaded().publicPem.clone();
    }

    /**
     * Returns the cached private key parsed for signing (Java-side convenience; same key as {@link #privatePem()}).
     *
     * @return RSA private key
     * @throws IllegalStateException when {@link #loadSigningKey(DbHandler)} has not run yet
     */
    public RSAPrivateKey privateKey() {
        return requireLoaded().privateKey();
    }

    /**
     * Returns the cached public key parsed for verification (Java-side convenience; same key as
     * {@link #publicPem()}).
     *
     * @return RSA public key
     * @throws IllegalStateException when {@link #loadSigningKey(DbHandler)} has not run yet
     */
    public RSAPublicKey publicKey() {
        return requireLoaded().publicKey();
    }

    private Loaded requireLoaded() {
        Loaded current = loaded;
        if (current == null) {
            throw new IllegalStateException(NOT_LOADED);
        }
        return current;
    }

    /**
     * Generates an RSA-2048 key pair (public exponent 65537) and returns {@code [PKCS#8 private PEM, SPKI public
     * PEM]}, PEM-encoded exactly like Python {@code cryptography} (64-column base64, trailing newline).
     */
    private static byte[][] generateKeypair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(new RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4));
            java.security.KeyPair pair = generator.generateKeyPair();
            byte[] privPem = toPem("PRIVATE KEY", pair.getPrivate().getEncoded());
            byte[] pubPem = toPem("PUBLIC KEY", pair.getPublic().getEncoded());
            return new byte[][] {privPem, pubPem};
        } catch (GeneralSecurityException exc) {
            throw new IllegalStateException("RSA key generation failed", exc);
        }
    }

    private static JwtSigningKey rowToKey(Map<String, Object> row) {
        return new JwtSigningKey(
                attr(row, "key_version", VERSION),
                attr(row, "private_key", "").getBytes(StandardCharsets.UTF_8),
                attr(row, "public_key", "").getBytes(StandardCharsets.UTF_8),
                attr(row, "fingerprint", ""));
    }

    /** Mirrors {@code str(getattr(row, name, default))}: missing -> default, present null -> "None". */
    private static String attr(Map<String, Object> row, String name, String defaultValue) {
        if (!row.containsKey(name)) {
            return defaultValue;
        }
        Object value = row.get(name);
        return value == null ? "None" : value.toString();
    }

    private static String prefix(String value, int length) {
        return value.length() <= length ? value : value.substring(0, length);
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 not available", exc);
        }
    }

    static byte[] toPem(String label, byte[] der) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        String pem = "-----BEGIN " + label + "-----\n" + body + "\n-----END " + label + "-----\n";
        return pem.getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Decodes the base64 body of a PEM block (header/footer lines and whitespace removed).
     *
     * @param pem PEM bytes
     * @return DER bytes
     */
    static byte[] pemToDer(byte[] pem) {
        String text = new String(pem, StandardCharsets.US_ASCII);
        StringBuilder body = new StringBuilder();
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("-----")) {
                body.append(trimmed);
            }
        }
        return Base64.getDecoder().decode(body.toString());
    }

    /** Immutable snapshot of the process cache (PEM bytes plus lazily parsed JCA keys). */
    private static final class Loaded {
        private final byte[] privatePem;
        private final byte[] publicPem;
        private volatile RSAPrivateKey privateKey;
        private volatile RSAPublicKey publicKey;

        Loaded(byte[] privatePem, byte[] publicPem) {
            this.privatePem = privatePem.clone();
            this.publicPem = publicPem.clone();
        }

        RSAPrivateKey privateKey() {
            RSAPrivateKey key = privateKey;
            if (key == null) {
                try {
                    key = (RSAPrivateKey) KeyFactory.getInstance("RSA")
                            .generatePrivate(new PKCS8EncodedKeySpec(pemToDer(privatePem)));
                } catch (GeneralSecurityException | IllegalArgumentException | ClassCastException exc) {
                    throw new IllegalStateException("JWT signing private key is not a PKCS#8 RSA PEM", exc);
                }
                privateKey = key;
            }
            return key;
        }

        RSAPublicKey publicKey() {
            RSAPublicKey key = publicKey;
            if (key == null) {
                try {
                    key = (RSAPublicKey) KeyFactory.getInstance("RSA")
                            .generatePublic(new X509EncodedKeySpec(pemToDer(publicPem)));
                } catch (GeneralSecurityException | IllegalArgumentException | ClassCastException exc) {
                    throw new IllegalStateException("JWT public key is not a SubjectPublicKeyInfo RSA PEM", exc);
                }
                publicKey = key;
            }
            return key;
        }
    }
}
