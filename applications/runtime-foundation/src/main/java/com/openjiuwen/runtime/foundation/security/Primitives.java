/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import org.bouncycastle.crypto.agreement.X25519Agreement;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.generators.HKDFBytesGenerator;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.params.HKDFParameters;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Port of foundation/security/_primitives.py (internal asymmetric cryptography primitives).
 *
 * <ul>
 *   <li>Ed25519: sign/verify.</li>
 *   <li>X25519 + HKDF-SHA256: key agreement and KEK derivation for envelope encryption.</li>
 *   <li>AES-256-GCM: data encryption ({@code nonce(12) | ciphertext | tag(16)}).</li>
 * </ul>
 * Keys are 32-byte raw encodings, byte-compatible with Python {@code cryptography}.
 *
 * @since 2026-12-18
 */
final class Primitives {
    private static final byte[] HKDF_INFO = "openjiuwen-runtime-security-dek-v1".getBytes(StandardCharsets.US_ASCII);
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private Primitives() {
    }

    /**
     * Standard base64 encoding.
     *
     * @param raw bytes
     * @return ASCII base64
     */
    static String b64e(byte[] raw) {
        return Base64.getEncoder().encodeToString(raw);
    }

    /**
     * Lenient base64 decoding (Python {@code base64.b64decode} without validation discards
     * characters outside the alphabet).
     *
     * @param text base64 text
     * @return bytes
     * @throws IllegalArgumentException for malformed input
     */
    static byte[] b64d(String text) {
        return Base64.getMimeDecoder().decode(text);
    }

    /**
     * SHA-256 hex fingerprint of a raw public key, used to confirm pairing and compare rotations.
     *
     * @param publicRaw raw public key
     * @return lower-case hex
     */
    static String fingerprint(byte[] publicRaw) {
        return LinkProfileModule.sha256Hex(publicRaw);
    }

    /**
     * Generates an Ed25519 key pair.
     *
     * @return {@code [private_raw, public_raw]}
     */
    static byte[][] ed25519Generate() {
        Ed25519PrivateKeyParameters key = new Ed25519PrivateKeyParameters(RANDOM);
        return new byte[][] {key.getEncoded(), key.generatePublicKey().getEncoded()};
    }

    /**
     * Ed25519 signature.
     *
     * @param privateRaw 32-byte private key
     * @param data data
     * @return 64-byte signature
     */
    static byte[] ed25519Sign(byte[] privateRaw, byte[] data) {
        org.bouncycastle.crypto.signers.Ed25519Signer signer = new org.bouncycastle.crypto.signers.Ed25519Signer();
        signer.init(true, new Ed25519PrivateKeyParameters(privateRaw, 0));
        signer.update(data, 0, data.length);
        return signer.generateSignature();
    }

    /**
     * Ed25519 verification; any failure (bad key, bad signature) returns {@code false}.
     *
     * @param publicRaw 32-byte public key
     * @param data data
     * @param signature signature
     * @return whether the signature is valid
     */
    static boolean ed25519Verify(byte[] publicRaw, byte[] data, byte[] signature) {
        try {
            org.bouncycastle.crypto.signers.Ed25519Signer verifier =
                    new org.bouncycastle.crypto.signers.Ed25519Signer();
            verifier.init(false, new Ed25519PublicKeyParameters(publicRaw, 0));
            verifier.update(data, 0, data.length);
            return verifier.verifySignature(signature);
        } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException exc) {
            return false;
        }
    }

    /**
     * Generates an X25519 key pair.
     *
     * @return {@code [private_raw, public_raw]}
     */
    static byte[][] x25519Generate() {
        X25519PrivateKeyParameters key = new X25519PrivateKeyParameters(RANDOM);
        return new byte[][] {key.getEncoded(), key.generatePublicKey().getEncoded()};
    }

    private static byte[] exchange(byte[] privateRaw, byte[] publicRaw) {
        X25519Agreement agreement = new X25519Agreement();
        agreement.init(new X25519PrivateKeyParameters(privateRaw, 0));
        byte[] shared = new byte[agreement.getAgreementSize()];
        agreement.calculateAgreement(new X25519PublicKeyParameters(publicRaw, 0), shared, 0);
        return shared;
    }

    private static byte[] deriveKek(byte[] shared) {
        HKDFBytesGenerator hkdf = new HKDFBytesGenerator(new SHA256Digest());
        hkdf.init(new HKDFParameters(shared, null, HKDF_INFO));
        byte[] kek = new byte[KEY_BYTES];
        hkdf.generateBytes(kek, 0, kek.length);
        return kek;
    }

    /**
     * Wraps {@code key} for the peer's X25519 public key.
     *
     * @param peerPublicRaw peer public key
     * @param key key to wrap
     * @return {@code [epk, wrapped]} where wrapped is {@code nonce|ct}
     * @throws GeneralSecurityException on cipher failure
     */
    static byte[][] wrapKey(byte[] peerPublicRaw, byte[] key) throws GeneralSecurityException {
        X25519PrivateKeyParameters ephemeral = new X25519PrivateKeyParameters(RANDOM);
        byte[] epk = ephemeral.generatePublicKey().getEncoded();
        byte[] kek = deriveKek(exchange(ephemeral.getEncoded(), peerPublicRaw));
        return new byte[][] {epk, aeadEncrypt(kek, key, null)};
    }

    /**
     * Restores a wrapped key with the own X25519 private key and the ephemeral public key.
     *
     * @param privateRaw own private key
     * @param epkRaw ephemeral public key
     * @param wrapped {@code nonce|ct}
     * @return unwrapped key
     * @throws GeneralSecurityException on authentication failure
     */
    static byte[] unwrapKey(byte[] privateRaw, byte[] epkRaw, byte[] wrapped) throws GeneralSecurityException {
        byte[] kek = deriveKek(exchange(privateRaw, epkRaw));
        return aeadDecrypt(kek, wrapped, null);
    }

    /**
     * AES-GCM encryption with a random 12-byte nonce.
     *
     * @param key 16/24/32-byte key
     * @param plaintext plaintext
     * @param associatedData AAD, or {@code null}
     * @return {@code nonce | ciphertext | tag}
     * @throws GeneralSecurityException on cipher failure
     */
    static byte[] aeadEncrypt(byte[] key, byte[] plaintext, byte[] associatedData) throws GeneralSecurityException {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
        if (associatedData != null) {
            cipher.updateAAD(associatedData);
        }
        byte[] sealed = cipher.doFinal(plaintext);
        byte[] out = Arrays.copyOf(nonce, NONCE_BYTES + sealed.length);
        System.arraycopy(sealed, 0, out, NONCE_BYTES, sealed.length);
        return out;
    }

    /**
     * AES-GCM decryption of {@code nonce | ciphertext | tag}.
     *
     * @param key key
     * @param ciphertext sealed data
     * @param associatedData AAD, or {@code null}
     * @return plaintext
     * @throws GeneralSecurityException when authentication fails (Python {@code InvalidTag})
     */
    static byte[] aeadDecrypt(byte[] key, byte[] ciphertext, byte[] associatedData) throws GeneralSecurityException {
        byte[] nonce = Arrays.copyOfRange(ciphertext, 0, Math.min(NONCE_BYTES, ciphertext.length));
        byte[] body = ciphertext.length > NONCE_BYTES
                ? Arrays.copyOfRange(ciphertext, NONCE_BYTES, ciphertext.length) : new byte[0];
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
        if (associatedData != null) {
            cipher.updateAAD(associatedData);
        }
        return cipher.doFinal(body);
    }

    /**
     * Secure random bytes ({@code os.urandom}).
     *
     * @param length number of bytes
     * @return random bytes
     */
    static byte[] randomBytes(int length) {
        byte[] out = new byte[length];
        RANDOM.nextBytes(out);
        return out;
    }
}
