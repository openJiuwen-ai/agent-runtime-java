/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.KeyModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/security/keys.py.
 *
 * <p>Manager-side key persistence and lifecycle:
 * <ul>
 *   <li>Signing key pair: a singleton persisted in {@code manager_identity}; the private key never leaves
 *   the Manager.</li>
 *   <li>Instance encryption public key: submitted by the Gateway during the handshake, stored in
 *   {@code instance_enc_pubkey} and deleted on unbind.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
@Component
public class Keys {
    /** Signing algorithm stored in {@code manager_identity.sign_alg}. */
    public static final String SIGN_ALG = "Ed25519";

    /** Encryption algorithm stored in {@code instance_enc_pubkey.enc_alg}. */
    public static final String ENC_ALG = "X25519";

    private static final Logger LOG = LoggerFactory.getLogger(Keys.class);
    private static final String IDENTITY_ID = "default";

    private final Clock clock;

    /** Creates the bean with the UTC system clock. */
    public Keys() {
        this(Clock.systemUTC());
    }

    /**
     * Creates the bean with an explicit clock (tests).
     *
     * @param clock clock for {@code created_at}/{@code updated_at}/{@code bound_at}
     */
    Keys(Clock clock) {
        this.clock = clock;
    }

    private static String identityTable() {
        return KeyModels.MANAGER_IDENTITY_TABLE_DEF.tableName();
    }

    private static String encPubkeyTable() {
        return KeyModels.INSTANCE_ENC_PUBKEY_TABLE_DEF.tableName();
    }

    private OffsetDateTime utcNow() {
        return Utils.utcNow(clock);
    }

    private static boolean truthy(Object value) {
        return value != null && !(value instanceof String && ((String) value).isEmpty());
    }

    private static String strOr(Object value, String fallback) {
        return truthy(value) ? String.valueOf(value) : fallback;
    }

    private static ManagerSigningKey fromRow(Map<String, Object> row) {
        byte[] priv = CryptoPrimitives.b64d(String.valueOf(row.get("private_key")));
        byte[] pub = CryptoPrimitives.b64d(String.valueOf(row.get("public_key")));
        String fingerprint = truthy(row.get("fingerprint"))
                ? String.valueOf(row.get("fingerprint")) : CryptoPrimitives.fingerprint(pub);
        return new ManagerSigningKey(strOr(row.get("key_version"), "v1"), priv, pub, fingerprint);
    }

    private static boolean hasKeyPair(Map<String, Object> row) {
        return row != null && truthy(row.get("private_key")) && truthy(row.get("public_key"));
    }

    /**
     * Loads the Manager signing key pair; generates and persists it when absent (singleton, idempotent).
     *
     * @param handler database handler
     * @return the signing key
     * @throws DataAccessException when the insert fails and no winning row from another replica exists
     */
    public ManagerSigningKey getOrCreateManagerSigningKey(DbHandler handler) {
        Map<String, Object> row = handler.get(identityTable(), Map.of("id", IDENTITY_ID)).orElse(null);
        if (hasKeyPair(row)) {
            return fromRow(row);
        }

        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();
        String fp = CryptoPrimitives.fingerprint(pair.publicRaw());
        OffsetDateTime now = utcNow();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", IDENTITY_ID);
        data.put("sign_alg", SIGN_ALG);
        data.put("private_key", CryptoPrimitives.b64e(pair.privateRaw()));
        data.put("public_key", CryptoPrimitives.b64e(pair.publicRaw()));
        data.put("key_version", "v1");
        data.put("fingerprint", fp);
        data.put("data", null);
        data.put("created_at", now);
        data.put("updated_at", now);
        try {
            handler.create(identityTable(), data);
        } catch (DataAccessException exc) {
            // Concurrent first start of several replicas: another replica already generated and wrote the
            // key (unique-key conflict on id='default'). Reload the winner's key from the DB to stay
            // idempotent (the loser no longer uses its own key).
            Map<String, Object> winner = handler.get(identityTable(), Map.of("id", IDENTITY_ID)).orElse(null);
            if (!hasKeyPair(winner)) {
                throw exc;
            }
            String winnerFp = strOr(winner.get("fingerprint"), "");
            LOG.info("[keys] signing key created by another replica, reloaded fp={}",
                    winnerFp.substring(0, Math.min(16, winnerFp.length())));
            return fromRow(winner);
        }
        LOG.info("[keys] generated manager signing key version=v1 fp={}", fp.substring(0, 16));
        return new ManagerSigningKey("v1", pair.privateRaw(), pair.publicRaw(), fp);
    }

    /**
     * Stores or updates an instance's Gateway encryption public key (called during the handshake), with
     * {@link #ENC_ALG} and a computed fingerprint.
     *
     * @param handler database handler
     * @param clusterId instance key
     * @param publicKeyB64 base64 raw X25519 public key
     */
    public void storeInstanceEncPubkey(DbHandler handler, String clusterId, String publicKeyB64) {
        storeInstanceEncPubkey(handler, clusterId, publicKeyB64, ENC_ALG, null);
    }

    /**
     * Stores or updates an instance's Gateway encryption public key (called during the handshake).
     *
     * @param handler database handler
     * @param clusterId instance key
     * @param publicKeyB64 base64 raw X25519 public key
     * @param encAlg encryption algorithm
     * @param fingerprint fingerprint, or {@code null}/empty to compute it from the key
     */
    public void storeInstanceEncPubkey(DbHandler handler, String clusterId, String publicKeyB64, String encAlg,
            String fingerprint) {
        byte[] pub = CryptoPrimitives.b64d(publicKeyB64);
        String fp = fingerprint == null || fingerprint.isEmpty() ? CryptoPrimitives.fingerprint(pub) : fingerprint;
        OffsetDateTime now = utcNow();
        Optional<Map<String, Object>> existing = handler.get(encPubkeyTable(), Map.of("cluster_id", clusterId));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enc_alg", encAlg);
        data.put("public_key", publicKeyB64);
        data.put("fingerprint", fp);
        data.put("status", "bound");
        data.put("updated_at", now);
        if (existing.isPresent()) {
            handler.update(encPubkeyTable(), Map.of("cluster_id", clusterId), data);
        } else {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("cluster_id", clusterId);
            row.put("bound_at", now);
            row.put("data", null);
            row.put("created_at", now);
            row.putAll(data);
            handler.create(encPubkeyTable(), row);
        }
        LOG.info("[keys] stored gateway enc pubkey cluster_id={} fp={}", clusterId,
                fp.substring(0, Math.min(16, fp.length())));
    }

    /**
     * Reads an instance's Gateway encryption public key.
     *
     * @param handler database handler
     * @param clusterId instance key
     * @return the key, empty when absent, without a public key, or not in status {@code bound}
     */
    public Optional<GatewayEncPublicKey> loadInstanceEncPubkey(DbHandler handler, String clusterId) {
        Map<String, Object> row = handler.get(encPubkeyTable(), Map.of("cluster_id", clusterId)).orElse(null);
        if (row == null || !truthy(row.get("public_key")) || !"bound".equals(String.valueOf(row.get("status")))) {
            return Optional.empty();
        }
        byte[] pub = CryptoPrimitives.b64d(String.valueOf(row.get("public_key")));
        String fingerprint = truthy(row.get("fingerprint"))
                ? String.valueOf(row.get("fingerprint")) : CryptoPrimitives.fingerprint(pub);
        return Optional.of(new GatewayEncPublicKey(clusterId, pub, fingerprint));
    }

    /**
     * Removes an instance's encryption public key when it is unbound or deleted.
     *
     * @param handler database handler
     * @param clusterId instance key
     */
    public void deleteInstanceEncPubkey(DbHandler handler, String clusterId) {
        handler.delete(encPubkeyTable(), Map.of("cluster_id", clusterId));
    }
}
