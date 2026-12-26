/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.security;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.manager.identity.models.TableInit;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Test fixture for the security package: a temporary SQLite identity database and the Python reference values in
 * {@code security/golden.json} (produced by {@code security/gen_golden.py} with PyJWT 2.15.1 and pyca/cryptography).
 *
 * @since 2026-12-18
 */
final class SecurityTestSupport {
    /** Mapper that reads JSON numbers like the decoder under test (NaN allowed). */
    static final ObjectMapper JSON = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS)
            .build();

    /** Fixed clock between every "valid" iat (1.7e9) and exp (4e9) of the golden decode cases. */
    static final Clock DECODE_CLOCK = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);

    private static JsonNode golden;

    private SecurityTestSupport() {
    }

    /**
     * Python reference values.
     *
     * @return parsed golden.json
     */
    static synchronized JsonNode golden() {
        if (golden == null) {
            try (InputStream in = SecurityTestSupport.class.getResourceAsStream("/security/golden.json")) {
                golden = JSON.readTree(in);
            } catch (IOException exc) {
                throw new UncheckedIOException(exc);
            }
        }
        return golden;
    }

    /**
     * Opens a connected SQLite handler on {@code dir/identity.db} with all identity tables created.
     *
     * @param dir temporary directory
     * @return connected handler
     */
    static DbHandler openDb(Path dir) {
        SQLiteHandler handler = new SQLiteHandler(dir.resolve("identity.db").toString());
        handler.initDatabase();
        handler.connect();
        new TableInit().initAllTables(handler);
        return handler;
    }

    /**
     * Writes the Python-generated signing key row, as a Python replica would have bootstrapped it.
     *
     * @param handler DB handler
     */
    static void insertGoldenKey(DbHandler handler) {
        OffsetDateTime now = OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("key_id", "default");
        row.put("sign_alg", "RS256");
        row.put("private_key", golden().get("private_pem").asText());
        row.put("public_key", golden().get("public_pem").asText());
        row.put("key_version", "v1");
        row.put("fingerprint", golden().get("fingerprint").asText());
        row.put("created_at", now);
        row.put("updated_at", now);
        handler.create(IdentityModels.AUTH_JWT_SIGNING_KEY_TABLE_DEF.tableName(), row);
    }

    /**
     * JwtKeys loaded with the Python-generated key from a fresh database.
     *
     * @param dir temporary directory
     * @return loaded key holder
     */
    static JwtKeys goldenKeys(Path dir) {
        DbHandler handler = openDb(dir);
        insertGoldenKey(handler);
        JwtKeys keys = new JwtKeys(Clock.systemUTC());
        keys.loadSigningKey(handler);
        return keys;
    }
}
