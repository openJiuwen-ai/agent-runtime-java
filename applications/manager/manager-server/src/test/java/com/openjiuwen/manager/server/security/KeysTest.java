/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.manager.server.models.KeyModels;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

/**
 * Tests for {@link Keys} against a SQLite temp file.
 *
 * <p>Covers manager_server/security/keys.py: singleton signing key creation and reload, and the instance
 * encryption public key lifecycle (store, update, load, delete). The Python suite exercises these only through
 * integration flows, so these tests pin the module behaviour directly.
 */
class KeysTest {
    @TempDir
    Path tmp;

    private SQLiteHandler handler;
    private Keys keys;

    @BeforeEach
    void setUp() {
        handler = new SQLiteHandler(tmp.resolve("keys.db").toString());
        handler.connect();
        handler.initTable(KeyModels.MANAGER_IDENTITY_TABLE_DEF);
        handler.initTable(KeyModels.INSTANCE_ENC_PUBKEY_TABLE_DEF);
        keys = new Keys(Clock.fixed(Instant.parse("2026-06-01T10:00:00Z"), ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    @Test
    void getOrCreateManagerSigningKey_emptyTable_generatesAndPersistsSingleton() {
        // Given an empty manager_identity table
        // When loading the signing key twice
        ManagerSigningKey created = keys.getOrCreateManagerSigningKey(handler);
        ManagerSigningKey reloaded = keys.getOrCreateManagerSigningKey(handler);

        // Then one row id='default' holds the base64 raw key pair and both calls return the same key
        assertThat(created.keyVersion()).isEqualTo("v1");
        assertThat(created.privateRaw()).hasSize(32);
        assertThat(created.publicRaw()).hasSize(32);
        assertThat(created.fingerprint()).isEqualTo(CryptoPrimitives.fingerprint(created.publicRaw()));
        assertThat(reloaded).isEqualTo(created);
        Map<String, Object> row = handler.get("manager_identity", Map.of("id", "default")).orElseThrow();
        assertThat(row.get("sign_alg")).isEqualTo("Ed25519");
        assertThat(row.get("private_key")).isEqualTo(CryptoPrimitives.b64e(created.privateRaw()));
        assertThat(row.get("public_key")).isEqualTo(CryptoPrimitives.b64e(created.publicRaw()));
        assertThat(row.get("key_version")).isEqualTo("v1");
        assertThat(handler.listRecords("manager_identity", Map.of())).hasSize(1);
        byte[] sig = CryptoPrimitives.ed25519Sign(reloaded.privateRaw(), "x".getBytes(StandardCharsets.UTF_8));
        assertThat(CryptoPrimitives.ed25519Verify(created.publicRaw(), "x".getBytes(StandardCharsets.UTF_8), sig))
                .isTrue();
    }

    @Test
    void getOrCreateManagerSigningKey_existingRowWithoutVersion_defaultsToV1() {
        // Given a row written by another replica with an empty key_version
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();
        handler.create("manager_identity", Map.of(
                "id", "default",
                "sign_alg", "Ed25519",
                "private_key", CryptoPrimitives.b64e(pair.privateRaw()),
                "public_key", CryptoPrimitives.b64e(pair.publicRaw()),
                "key_version", "",
                "fingerprint", "fp-from-db",
                "created_at", Instant.parse("2026-01-01T00:00:00Z").atOffset(ZoneOffset.UTC),
                "updated_at", Instant.parse("2026-01-01T00:00:00Z").atOffset(ZoneOffset.UTC)));

        // When loading
        ManagerSigningKey key = keys.getOrCreateManagerSigningKey(handler);

        // Then the stored keys are used, key_version falls back to v1 and the stored fingerprint is kept
        assertThat(key.privateRaw()).isEqualTo(pair.privateRaw());
        assertThat(key.publicRaw()).isEqualTo(pair.publicRaw());
        assertThat(key.keyVersion()).isEqualTo("v1");
        assertThat(key.fingerprint()).isEqualTo("fp-from-db");
    }

    @Test
    void storeInstanceEncPubkey_newThenUpdated_upsertsBoundRow() {
        // Given a gateway public key
        CryptoPrimitives.RawKeyPair first = CryptoPrimitives.x25519Generate();
        CryptoPrimitives.RawKeyPair second = CryptoPrimitives.x25519Generate();

        // When storing it and then storing a rotated key for the same instance
        keys.storeInstanceEncPubkey(handler, "gw-1", CryptoPrimitives.b64e(first.publicRaw()));
        keys.storeInstanceEncPubkey(handler, "gw-1", CryptoPrimitives.b64e(second.publicRaw()), "X25519", "fp-x");

        // Then one bound row holds the latest key with its fingerprint
        assertThat(handler.listRecords("instance_enc_pubkey", Map.of())).hasSize(1);
        Map<String, Object> row = handler.get("instance_enc_pubkey", Map.of("cluster_id", "gw-1")).orElseThrow();
        assertThat(row.get("enc_alg")).isEqualTo("X25519");
        assertThat(row.get("status")).isEqualTo("bound");
        assertThat(row.get("public_key")).isEqualTo(CryptoPrimitives.b64e(second.publicRaw()));
        Optional<GatewayEncPublicKey> loaded = keys.loadInstanceEncPubkey(handler, "gw-1");
        assertThat(loaded).isPresent();
        assertThat(loaded.get().publicRaw()).isEqualTo(second.publicRaw());
        assertThat(loaded.get().fingerprint()).isEqualTo("fp-x");
        assertThat(loaded.get().clusterId()).isEqualTo("gw-1");
    }

    @Test
    void storeInstanceEncPubkey_defaultFingerprint_isSha256OfRawKey() {
        // Given a gateway public key
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.x25519Generate();

        // When storing without a fingerprint
        keys.storeInstanceEncPubkey(handler, "gw-2", CryptoPrimitives.b64e(pair.publicRaw()));

        // Then the fingerprint is computed from the raw key
        assertThat(keys.loadInstanceEncPubkey(handler, "gw-2").orElseThrow().fingerprint())
                .isEqualTo(CryptoPrimitives.fingerprint(pair.publicRaw()));
    }

    @Test
    void loadInstanceEncPubkey_missingOrNotBound_returnsEmpty() {
        // Given a stored key whose status is no longer bound
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.x25519Generate();
        keys.storeInstanceEncPubkey(handler, "gw-3", CryptoPrimitives.b64e(pair.publicRaw()));
        handler.update("instance_enc_pubkey", Map.of("cluster_id", "gw-3"), Map.of("status", "revoked"));

        // When / Then unbound and unknown instances have no key
        assertThat(keys.loadInstanceEncPubkey(handler, "gw-3")).isEmpty();
        assertThat(keys.loadInstanceEncPubkey(handler, "unknown")).isEmpty();
    }

    @Test
    void deleteInstanceEncPubkey_existingRow_removesIt() {
        // Given a stored key
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.x25519Generate();
        keys.storeInstanceEncPubkey(handler, "gw-4", CryptoPrimitives.b64e(pair.publicRaw()));

        // When deleting it
        keys.deleteInstanceEncPubkey(handler, "gw-4");

        // Then it is gone
        assertThat(keys.loadInstanceEncPubkey(handler, "gw-4")).isEmpty();
        assertThat(handler.get("instance_enc_pubkey", Map.of("cluster_id", "gw-4"))).isEmpty();
    }
}
