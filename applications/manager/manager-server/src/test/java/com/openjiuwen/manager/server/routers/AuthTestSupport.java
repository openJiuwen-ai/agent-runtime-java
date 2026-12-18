/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.openjiuwen.manager.server.core.authz.Service;
import com.openjiuwen.manager.server.models.TableInit;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared fixtures of the router security tests (port of the fixtures of
 * manager_server/tests/unit_tests/test_management_authentication.py): RS256 keys and tokens, and a SQLite
 * management database with every table and the authz seeds.
 *
 * @since 2026-12-18
 */
final class AuthTestSupport {
    /** Default {@code IDENTITY_JWT_ISSUER}. */
    static final String ISSUER = "openjiuwen-identity";

    /** Default {@code IDENTITY_JWT_AUDIENCE}. */
    static final String AUDIENCE = "openjiuwen";

    private AuthTestSupport() {
    }

    /**
     * Generates an RSA 2048 key pair.
     *
     * @return key pair
     */
    static KeyPair rsaKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * SubjectPublicKeyInfo PEM of a public key (what the identity service publishes).
     *
     * @param key key pair
     * @return PEM bytes
     */
    static byte[] publicPem(KeyPair key) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
            .encodeToString(key.getPublic().getEncoded());
        return ("-----BEGIN PUBLIC KEY-----\n" + body + "\n-----END PUBLIC KEY-----\n")
            .getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Default access-token claims of the Python fixture ({@code token(key, subject)}).
     *
     * @param subject {@code sub}
     * @return mutable claims
     */
    static Map<String, Object> claims(String subject) {
        long now = System.currentTimeMillis() / 1000;
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", subject);
        claims.put("iss", ISSUER);
        claims.put("aud", AUDIENCE);
        claims.put("exp", now + 600);
        claims.put("iat", now);
        claims.put("typ", "access");
        claims.put("surface", "manager");
        claims.put("groups", List.of());
        claims.put("is_admin", false);
        return claims;
    }

    /**
     * Signs claims with RS256.
     *
     * @param key signing key
     * @param claims claims (any JSON values, including invalid ones)
     * @return compact JWS
     */
    static String sign(KeyPair key, Map<String, Object> claims) {
        try {
            JWSObject jws = new JWSObject(new JWSHeader(JWSAlgorithm.RS256), new Payload(claims));
            jws.sign(new RSASSASigner(key.getPrivate()));
            return jws.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * Creates the management database (Python {@code init_all_tables}) in a SQLite file.
     *
     * @param dir temporary directory
     * @return connected handler
     */
    static DbHandler database(Path dir) {
        SQLiteHandler handler = new SQLiteHandler(dir.resolve("security.db").toString());
        handler.initDatabase();
        handler.connect();
        new TableInit(new Service()).initAllTables(handler);
        return handler;
    }
}
