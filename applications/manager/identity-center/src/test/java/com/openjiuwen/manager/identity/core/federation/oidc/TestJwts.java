/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation.oidc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Test helpers that mint JWTs like {@code jwt.encode(claims, key, algorithm=..., headers={"kid": ...})} and publish
 * keys like {@code RSAAlgorithm.to_jwk}. Tokens are assembled by hand so tests can send claims of any JSON type.
 *
 * @since 2026-12-18
 */
public final class TestJwts {
    /** JSON mapper for token parts. */
    public static final ObjectMapper JSON = new ObjectMapper();

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private TestJwts() {
    }

    /**
     * Generates an RSA-2048 key pair (public exponent 65537).
     *
     * @return key pair
     */
    public static KeyPair rsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException exc) {
            throw new IllegalStateException("RSA is not available", exc);
        }
    }

    /**
     * Signs claims with RS256.
     *
     * @param key private key
     * @param kid key id header
     * @param claims payload
     * @return compact JWS
     */
    public static String rs256(PrivateKey key, String kid, Map<String, ?> claims) {
        String input = signingInput("RS256", kid, claims);
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key);
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + B64.encodeToString(signature.sign());
        } catch (GeneralSecurityException exc) {
            throw new IllegalStateException("cannot sign", exc);
        }
    }

    /**
     * Signs claims with HS256 (an algorithm confusion attempt).
     *
     * @param secret HMAC secret
     * @param kid key id header
     * @param claims payload
     * @return compact JWS
     */
    public static String hs256(String secret, String kid, Map<String, ?> claims) {
        String input = signingInput("HS256", kid, claims);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return input + "." + B64.encodeToString(mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException exc) {
            throw new IllegalStateException("cannot sign", exc);
        }
    }

    /**
     * Public JWK with {@code kid}, {@code use=sig} and {@code alg=RS256}.
     *
     * @param publicKey RSA public key
     * @param kid key id
     * @return JWK object
     */
    public static Map<String, Object> jwk(RSAPublicKey publicKey, String kid) {
        return new LinkedHashMap<>(new RSAKey.Builder(publicKey).keyID(kid).keyUse(KeyUse.SIGNATURE)
                .algorithm(JWSAlgorithm.RS256).build().toJSONObject());
    }

    /**
     * Decodes the payload without verifying ({@code options={"verify_signature": False}}).
     *
     * @param token compact JWS
     * @return claims
     */
    public static Map<String, Object> unverifiedClaims(String token) {
        String payload = token.split("\\.")[1];
        try {
            return JSON.readValue(Base64.getUrlDecoder().decode(payload), new TypeReference<>() { });
        } catch (IOException exc) {
            throw new IllegalStateException("invalid token payload", exc);
        }
    }

    /**
     * Serializes a value as JSON.
     *
     * @param value value
     * @return JSON text
     */
    public static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException exc) {
            throw new IllegalStateException("cannot serialize", exc);
        }
    }

    private static String signingInput(String alg, String kid, Map<String, ?> claims) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", alg);
        header.put("kid", kid);
        header.put("typ", "JWT");
        return B64.encodeToString(json(header).getBytes(StandardCharsets.UTF_8)) + "."
                + B64.encodeToString(json(claims).getBytes(StandardCharsets.UTF_8));
    }
}
