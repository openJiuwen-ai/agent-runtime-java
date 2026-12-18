/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import org.bouncycastle.crypto.agreement.X25519Agreement;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.generators.HKDFBytesGenerator;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.params.HKDFParameters;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Port of manager_server/security/crypto_primitives.py.
 *
 * <p>Asymmetric cryptography primitives for secure configuration push:
 * <ul>
 *   <li>Signing: Ed25519 (the Manager holds the private key and signs, the Gateway verifies with the
 *   public key).</li>
 *   <li>Encryption: envelope encryption - AES-256-GCM encrypts the data, and the data key (DEK) is
 *   wrapped with X25519 (ECDH) + HKDF.</li>
 * </ul>
 * Keys are always exchanged as 32-byte raw encodings (base64 text) between handshake and storage,
 * byte-compatible with the Python {@code cryptography} package.
 *
 * @since 2026-12-18
 */
public final class CryptoPrimitives {
    private static final byte[] HKDF_INFO = "jiuwenclaw-config-dek-v1".getBytes(StandardCharsets.US_ASCII);
    private static final int NONCE_BYTES = 12;
    private static final int MIN_NONCE_BYTES = 8;
    private static final int TAG_BITS = 128;
    private static final int KEY_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private CryptoPrimitives() {
    }

    /**
     * A raw key pair: {@code (private raw32, public raw32)}.
     *
     * @param privateRaw 32-byte raw private key
     * @param publicRaw 32-byte raw public key
     */
    public record RawKeyPair(byte[] privateRaw, byte[] publicRaw) {
    }

    /**
     * A wrapped data key: {@code (ephemeral public key epk_raw, wrapped = nonce | ct)}.
     *
     * @param epk raw ephemeral X25519 public key
     * @param wrapped {@code nonce(12) | ciphertext | tag(16)}
     */
    public record WrappedKey(byte[] epk, byte[] wrapped) {
    }

    /**
     * Standard base64 encoding.
     *
     * @param raw bytes
     * @return ASCII base64 text
     */
    public static String b64e(byte[] raw) {
        return Base64.getEncoder().encodeToString(raw);
    }

    /**
     * Base64 decoding with the exact semantics of Python {@code base64.b64decode(text)} (non-strict
     * {@code binascii.a2b_base64}): characters outside the alphabet are discarded, decoding stops at the
     * first complete pad sequence, and a truncated final quantum is an error.
     *
     * @param text base64 text
     * @return decoded bytes
     * @throws IllegalArgumentException for non-ASCII text (Python ValueError) or malformed input (Python
     *     {@code binascii.Error})
     */
    public static byte[] b64d(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7f) {
                throw new IllegalArgumentException("string argument should contain only ASCII characters");
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(text.length() / 4 * 3 + 3);
        int quadPos = 0;
        int leftchar = 0;
        int pads = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '=') {
                if (quadPos >= 2 && quadPos + ++pads >= 4) {
                    // A pad sequence means no more input is parsed.
                    return out.toByteArray();
                }
                continue;
            }
            int value = b64Value(c);
            if (value < 0) {
                continue;
            }
            pads = 0;
            switch (quadPos) {
                case 0:
                    quadPos = 1;
                    leftchar = value;
                    break;
                case 1:
                    quadPos = 2;
                    out.write((leftchar << 2) | (value >> 4));
                    leftchar = value & 0x0f;
                    break;
                case 2:
                    quadPos = 3;
                    out.write((leftchar << 4) | (value >> 2));
                    leftchar = value & 0x03;
                    break;
                default:
                    quadPos = 0;
                    out.write((leftchar << 6) | value);
                    leftchar = 0;
                    break;
            }
        }
        if (quadPos == 1) {
            throw new IllegalArgumentException("Invalid base64-encoded string: number of data characters ("
                    + (out.size() / 3 * 4 + 1) + ") cannot be 1 more than a multiple of 4");
        }
        if (quadPos != 0) {
            throw new IllegalArgumentException("Incorrect padding");
        }
        return out.toByteArray();
    }

    private static int b64Value(char c) {
        if (c >= 'A' && c <= 'Z') {
            return c - 'A';
        }
        if (c >= 'a' && c <= 'z') {
            return c - 'a' + 26;
        }
        if (c >= '0' && c <= '9') {
            return c - '0' + 52;
        }
        if (c == '+') {
            return 62;
        }
        if (c == '/') {
            return 63;
        }
        return -1;
    }

    /**
     * SHA-256 fingerprint (hex) of a public key, used for pairing confirmation and rotation comparison.
     *
     * @param publicRaw raw public key
     * @return lower-case hex digest
     */
    public static String fingerprint(byte[] publicRaw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(publicRaw));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 is not available", exc);
        }
    }

    // ---------- Ed25519 signing ----------

    /**
     * Generates an Ed25519 key pair.
     *
     * @return (private raw32, public raw32)
     */
    public static RawKeyPair ed25519Generate() {
        Ed25519PrivateKeyParameters key = new Ed25519PrivateKeyParameters(RANDOM);
        return new RawKeyPair(key.getEncoded(), key.generatePublicKey().getEncoded());
    }

    /**
     * Ed25519 signature.
     *
     * @param privateRaw 32-byte raw private key
     * @param data data to sign
     * @return 64-byte signature
     * @throws IllegalArgumentException when the private key is not a 32-byte raw key (Python ValueError)
     */
    public static byte[] ed25519Sign(byte[] privateRaw, byte[] data) {
        if (privateRaw == null || privateRaw.length != Ed25519PrivateKeyParameters.KEY_SIZE) {
            throw new IllegalArgumentException("An Ed25519 private key is 32 bytes long");
        }
        Ed25519Signer signer = new Ed25519Signer();
        signer.init(true, new Ed25519PrivateKeyParameters(privateRaw, 0));
        signer.update(data, 0, data.length);
        return signer.generateSignature();
    }

    /**
     * Ed25519 verification.
     *
     * @param publicRaw 32-byte raw public key
     * @param data signed data
     * @param signature signature
     * @return {@code true} when valid; a mismatching signature or a malformed key/signature returns
     *     {@code false} (fail-closed)
     */
    public static boolean ed25519Verify(byte[] publicRaw, byte[] data, byte[] signature) {
        if (publicRaw == null || publicRaw.length != Ed25519PublicKeyParameters.KEY_SIZE || signature == null) {
            return false;
        }
        try {
            Ed25519Signer verifier = new Ed25519Signer();
            verifier.init(false, new Ed25519PublicKeyParameters(publicRaw, 0));
            verifier.update(data, 0, data.length);
            return verifier.verifySignature(signature);
        } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException exc) {
            // Invalid public key or signature format: uniformly return false (fail-closed).
            return false;
        }
    }

    // ---------- X25519 envelope (wraps the DEK) ----------

    /**
     * Generates an X25519 key pair.
     *
     * @return (private raw32, public raw32)
     */
    public static RawKeyPair x25519Generate() {
        X25519PrivateKeyParameters key = new X25519PrivateKeyParameters(RANDOM);
        return new RawKeyPair(key.getEncoded(), key.generatePublicKey().getEncoded());
    }

    private static byte[] exchange(byte[] privateRaw, byte[] publicRaw) {
        if (privateRaw == null || privateRaw.length != X25519PrivateKeyParameters.KEY_SIZE) {
            throw new IllegalArgumentException("An X25519 private key is 32 bytes long");
        }
        if (publicRaw == null || publicRaw.length != X25519PublicKeyParameters.KEY_SIZE) {
            throw new IllegalArgumentException("An X25519 public key is 32 bytes long");
        }
        X25519Agreement agreement = new X25519Agreement();
        agreement.init(new X25519PrivateKeyParameters(privateRaw, 0));
        byte[] shared = new byte[agreement.getAgreementSize()];
        try {
            agreement.calculateAgreement(new X25519PublicKeyParameters(publicRaw, 0), shared, 0);
        } catch (IllegalStateException exc) {
            // Python cryptography raises ValueError for an all-zero shared secret.
            throw new IllegalArgumentException("Error computing shared key.", exc);
        }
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
     * Wraps the DEK with the peer's X25519 public key.
     *
     * @param peerPublicRaw peer X25519 public key (raw32)
     * @param dek data key
     * @return (ephemeral public key epk_raw, wrapped = nonce | ct)
     */
    public static WrappedKey wrapDek(byte[] peerPublicRaw, byte[] dek) {
        X25519PrivateKeyParameters ephemeral = new X25519PrivateKeyParameters(RANDOM);
        byte[] epk = ephemeral.generatePublicKey().getEncoded();
        byte[] kek = deriveKek(exchange(ephemeral.getEncoded(), peerPublicRaw));
        return new WrappedKey(epk, aesGcmSeal(kek, dek));
    }

    /**
     * Restores the DEK with the own X25519 private key and the ephemeral public key.
     *
     * @param privateRaw own X25519 private key (raw32)
     * @param epkRaw ephemeral public key (raw32)
     * @param wrapped {@code nonce | ct}
     * @return the DEK
     * @throws GeneralSecurityException when authentication fails (Python {@code InvalidTag})
     */
    public static byte[] unwrapDek(byte[] privateRaw, byte[] epkRaw, byte[] wrapped) throws GeneralSecurityException {
        byte[] kek = deriveKek(exchange(privateRaw, epkRaw));
        return aesGcmOpen(kek, wrapped);
    }

    // ---------- AES-256-GCM field data encryption (with the DEK) ----------

    /**
     * Encrypts a UTF-8 string with AES-GCM and a random 12-byte nonce.
     *
     * @param dek data key
     * @param plaintext plaintext
     * @return base64 of {@code nonce | ciphertext | tag}
     */
    public static String aesGcmEncrypt(byte[] dek, String plaintext) {
        return b64e(aesGcmSeal(dek, plaintext.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Decrypts the output of {@link #aesGcmEncrypt(byte[], String)}.
     *
     * @param dek data key
     * @param ciphertextB64 base64 of {@code nonce | ciphertext | tag}
     * @return plaintext
     * @throws GeneralSecurityException when authentication fails (Python {@code InvalidTag})
     * @throws IllegalArgumentException when the plaintext is not valid UTF-8 (Python UnicodeDecodeError)
     */
    public static String aesGcmDecrypt(byte[] dek, String ciphertextB64) throws GeneralSecurityException {
        byte[] plain = aesGcmOpen(dek, b64d(ciphertextB64));
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(plain))
                    .toString();
        } catch (CharacterCodingException exc) {
            throw new IllegalArgumentException("'utf-8' codec can't decode the plaintext", exc);
        }
    }

    private static void checkAesKey(byte[] key) {
        if (key == null || (key.length != 16 && key.length != 24 && key.length != 32)) {
            throw new IllegalArgumentException("AESGCM key must be 128, 192, or 256 bits.");
        }
    }

    private static byte[] aesGcmSeal(byte[] key, byte[] plaintext) {
        checkAesKey(key);
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        byte[] sealed;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            sealed = cipher.doFinal(plaintext);
        } catch (GeneralSecurityException exc) {
            throw new IllegalStateException("AES-GCM encryption failed", exc);
        }
        byte[] out = Arrays.copyOf(nonce, NONCE_BYTES + sealed.length);
        System.arraycopy(sealed, 0, out, NONCE_BYTES, sealed.length);
        return out;
    }

    private static byte[] aesGcmOpen(byte[] key, byte[] raw) throws GeneralSecurityException {
        checkAesKey(key);
        // Python slices raw[:12] / raw[12:]: a shorter input yields a shorter nonce, which AESGCM rejects
        // below 8 bytes (ValueError) and otherwise fails authentication on the empty ciphertext (InvalidTag).
        if (raw.length < MIN_NONCE_BYTES) {
            throw new IllegalArgumentException("Nonce must be between 8 and 128 bytes");
        }
        if (raw.length < NONCE_BYTES + TAG_BITS / Byte.SIZE) {
            throw new AEADBadTagException("ciphertext is shorter than the authentication tag");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(TAG_BITS, raw, 0, NONCE_BYTES));
        return cipher.doFinal(raw, NONCE_BYTES, raw.length - NONCE_BYTES);
    }
}
