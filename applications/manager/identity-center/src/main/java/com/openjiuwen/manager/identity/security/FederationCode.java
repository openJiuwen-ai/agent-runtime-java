/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.security;

import com.openjiuwen.runtime.service.FederationError;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Port of identity_center/security/federation_code.py.
 *
 * <p>Seals the access token held briefly by a browser-bound one-time login code. The envelope is
 * {@code urlsafe_b64(nonce[12] || AES-256-GCM(ciphertext || tag[16]))} with the user id as associated data; the
 * AES key is HKDF-SHA256 (no salt, info {@code identity-center/federation-code/v1}) over the JWT signing private
 * key PEM, so envelopes are interchangeable between the Python and Java services that share that key.
 *
 * @since 2026-12-18
 */
@Component
public class FederationCode {
    private static final Logger LOG = LoggerFactory.getLogger(FederationCode.class);

    private static final byte[] HKDF_INFO = "identity-center/federation-code/v1".getBytes(StandardCharsets.US_ASCII);
    private static final int KEY_LENGTH = 32;
    private static final int SHA256_LENGTH = 32;
    private static final int NONCE_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final int MIN_NONCE_LENGTH = 8;
    private static final String INVALID_CODE = "federation login code is invalid";

    private final JwtKeys jwtKeys;
    private final SecureRandom random = new SecureRandom();

    /**
     * Creates the bean.
     *
     * @param jwtKeys holder of the shared JWT signing key
     */
    public FederationCode(JwtKeys jwtKeys) {
        this.jwtKeys = jwtKeys;
    }

    /**
     * Encrypts {@code token} bound to {@code userId}.
     *
     * @param token access token to seal
     * @param userId user id used as AEAD associated data
     * @return URL-safe base64 envelope (with padding)
     */
    public String sealToken(String token, String userId) {
        byte[] nonce = new byte[NONCE_LENGTH];
        random.nextBytes(nonce);
        return sealToken(token, userId, nonce);
    }

    /**
     * {@link #sealToken(String, String)} with a given nonce ({@code os.urandom(12)} in Python; tests).
     *
     * @param token access token to seal
     * @param userId user id used as AEAD associated data
     * @param nonce 12-byte AES-GCM nonce
     * @return URL-safe base64 envelope (with padding)
     */
    String sealToken(String token, String userId, byte[] nonce) {
        SecretKeySpec key = cipherKey();
        // str.encode() is strict in Python: lone surrogates raise UnicodeEncodeError (not caught by seal_token).
        byte[] plain = strictUtf8(token);
        byte[] aad = strictUtf8(userId);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad);
            byte[] encrypted = cipher.doFinal(plain);
            byte[] raw = new byte[nonce.length + encrypted.length];
            System.arraycopy(nonce, 0, raw, 0, nonce.length);
            System.arraycopy(encrypted, 0, raw, nonce.length, encrypted.length);
            return Base64.getUrlEncoder().encodeToString(raw);
        } catch (GeneralSecurityException exc) {
            LOG.error("[federation-code] sealing failed: {}", exc.getClass().getSimpleName());
            throw new IllegalStateException("AES-GCM sealing failed", exc);
        }
    }

    /**
     * Decrypts an envelope produced by {@link #sealToken(String, String)} for the same {@code userId}.
     *
     * @param envelope URL-safe base64 envelope
     * @param userId user id the envelope was bound to
     * @return the sealed access token
     * @throws FederationError when the envelope is malformed, tampered with or bound to another user
     */
    public String openToken(String envelope, String userId) {
        // Evaluation order of `_cipher().decrypt(raw[:12], raw[12:], user_id.encode())`: base64 first, then the
        // key (RuntimeError when not loaded), then the AAD encoding, then the nonce/tag checks inside decrypt.
        byte[] raw = strictUrlSafeDecode(envelope);
        SecretKeySpec key = cipherKey();
        byte[] aad;
        try {
            aad = strictUtf8(userId);
        } catch (IllegalArgumentException exc) {
            // UnicodeEncodeError is a ValueError in Python and is mapped to FederationError.
            throw new FederationError(INVALID_CODE);
        }
        byte[] nonce = Arrays.copyOfRange(raw, 0, Math.min(NONCE_LENGTH, raw.length));
        byte[] body = raw.length > NONCE_LENGTH ? Arrays.copyOfRange(raw, NONCE_LENGTH, raw.length) : new byte[0];
        if (nonce.length < MIN_NONCE_LENGTH) {
            // Python AESGCM rejects such nonces with ValueError, which is mapped to FederationError.
            throw new FederationError(INVALID_CODE);
        }
        byte[] plain;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad);
            plain = cipher.doFinal(body);
        } catch (GeneralSecurityException exc) {
            // InvalidTag in Python: the cause is dropped there too (`from None`).
            LOG.debug("[federation-code] envelope rejected: {}", exc.getClass().getSimpleName());
            throw new FederationError(INVALID_CODE);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(plain))
                    .toString();
        } catch (CharacterCodingException exc) {
            // UnicodeDecodeError is a ValueError in Python and is mapped to FederationError as well.
            LOG.debug("[federation-code] envelope payload is not UTF-8");
            throw new FederationError(INVALID_CODE);
        }
    }

    /** Mirrors Python {@code str.encode()} (UTF-8, strict): unpaired surrogates are an error. */
    private static byte[] strictUtf8(String text) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(text));
            byte[] out = new byte[encoded.remaining()];
            encoded.get(out);
            return out;
        } catch (CharacterCodingException exc) {
            throw new IllegalArgumentException("'utf-8' codec can't encode character: surrogates not allowed", exc);
        }
    }

    /**
     * Mirrors {@code base64.b64decode(envelope, altchars=b"-_", validate=True)}: {@code -}/{@code _} are mapped to
     * {@code +}/{@code /}, any other non-alphabet character or wrong padding is an error.
     */
    static byte[] strictUrlSafeDecode(String envelope) {
        if (envelope == null) {
            // TypeError in Python, which open_token does not catch.
            throw new IllegalArgumentException(
                    "argument should be a bytes-like object or ASCII string, not 'NoneType'");
        }
        String standard = envelope.replace('-', '+').replace('_', '/');
        if (standard.length() % 4 != 0) {
            throw new FederationError(INVALID_CODE);
        }
        try {
            return Base64.getDecoder().decode(standard);
        } catch (IllegalArgumentException exc) {
            LOG.debug("[federation-code] envelope is not valid base64");
            throw new FederationError(INVALID_CODE);
        }
    }

    /**
     * All replicas already share the JWT private key. Domain separation avoids another deployment secret for the
     * short-lived login-code envelope.
     */
    private SecretKeySpec cipherKey() {
        return new SecretKeySpec(hkdfSha256(jwtKeys.privatePem(), HKDF_INFO, KEY_LENGTH), "AES");
    }

    /**
     * HKDF-SHA256 (RFC 5869) with an absent salt (a zero-filled block of hash length), as Python
     * {@code cryptography}'s {@code HKDF(salt=None)}.
     *
     * @param ikm input keying material
     * @param info context info
     * @param length output length in bytes (at most 255 * 32)
     * @return derived key bytes
     */
    static byte[] hkdfSha256(byte[] ikm, byte[] info, int length) {
        try {
            Mac extract = Mac.getInstance("HmacSHA256");
            extract.init(new SecretKeySpec(new byte[SHA256_LENGTH], "HmacSHA256"));
            byte[] prk = extract.doFinal(ikm);
            Mac expand = Mac.getInstance("HmacSHA256");
            expand.init(new SecretKeySpec(prk, "HmacSHA256"));
            byte[] okm = new byte[length];
            byte[] block = new byte[0];
            int offset = 0;
            for (int counter = 1; offset < length; counter++) {
                expand.update(block);
                expand.update(info);
                expand.update((byte) counter);
                block = expand.doFinal();
                int chunk = Math.min(block.length, length - offset);
                System.arraycopy(block, 0, okm, offset, chunk);
                offset += chunk;
            }
            return okm;
        } catch (GeneralSecurityException exc) {
            LOG.error("[federation-code] HKDF failed: {}", exc.getClass().getSimpleName());
            throw new IllegalStateException("HKDF-SHA256 failed", exc);
        }
    }
}
