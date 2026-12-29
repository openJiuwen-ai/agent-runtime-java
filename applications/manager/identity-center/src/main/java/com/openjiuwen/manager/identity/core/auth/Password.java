/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.auth;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Port of identity_center/core/auth/password.py.
 *
 * <p>Local password hashing (PBKDF2-HMAC-SHA256, JDK only, no external dependency). Storage format:
 * {@code pbkdf2_sha256$<iterations>$<salt_hex>$<hash_hex>}. The derivation is implemented byte-for-byte on
 * {@code HmacSHA256} over the UTF-8 encoding of the password, so hashes created by the Python service verify here
 * and vice versa (including empty passwords, which the JCE {@code PBKDF2WithHmacSHA256} factory rejects).
 *
 * @since 2026-12-18
 */
public final class Password {
    /** Algorithm tag stored as the first field of the hash. */
    static final String ALGO = "pbkdf2_sha256";

    /** Iteration count used for new hashes. */
    static final int ITERATIONS = 200_000;

    private static final int SALT_BYTES = 16;
    private static final int SHA256_LEN = 32;
    private static final String HMAC = "HmacSHA256";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Python {@code int(str)} literal: optional sign, decimal digits with single underscores between them. */
    private static final Pattern PY_INT = Pattern.compile("[+-]?\\p{Nd}+(?:_\\p{Nd}+)*");

    /** Largest iteration count {@code hashlib.pbkdf2_hmac} accepts (C {@code INT_MAX}). */
    private static final BigInteger MAX_ITERATIONS = BigInteger.valueOf(Integer.MAX_VALUE);

    private Password() {
    }

    /**
     * Hashes a password with a fresh random 16-byte salt.
     *
     * @param password clear-text password
     * @return {@code pbkdf2_sha256$200000$<salt_hex>$<hash_hex>}
     */
    public static String hashPassword(String password) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        byte[] dk = pbkdf2Sha256(password.getBytes(StandardCharsets.UTF_8), salt, ITERATIONS);
        HexFormat hex = HexFormat.of();
        return ALGO + "$" + ITERATIONS + "$" + hex.formatHex(salt) + "$" + hex.formatHex(dk);
    }

    /**
     * Verifies a password against a stored hash in constant time.
     *
     * @param password clear-text password
     * @param stored stored hash, may be {@code null}
     * @return {@code true} when the password matches; {@code false} on mismatch or malformed hash
     * @throws IllegalArgumentException when the stored iteration count is not positive (Python's
     *         {@code hashlib.pbkdf2_hmac} raises {@code ValueError} outside the guarded block)
     * @throws ArithmeticException when the stored iteration count exceeds {@code INT_MAX} (Python raises
     *         {@code OverflowError} there)
     */
    public static boolean verifyPassword(String password, String stored) {
        if (stored == null || stored.isEmpty()) {
            return false;
        }
        String[] parts = stored.split("\\$", 4);
        if (parts.length != 4) {
            return false;
        }
        if (!ALGO.equals(parts[0])) {
            return false;
        }
        Optional<BigInteger> iterations = parsePyInt(parts[1]);
        Optional<byte[]> salt = fromHex(parts[2]);
        Optional<byte[]> expected = fromHex(parts[3]);
        if (iterations.isEmpty() || salt.isEmpty() || expected.isEmpty()) {
            return false;
        }
        if (iterations.get().signum() < 1) {
            throw new IllegalArgumentException("iteration value must be greater than 0.");
        }
        if (iterations.get().compareTo(MAX_ITERATIONS) > 0) {
            throw new ArithmeticException("iteration value is too great.");
        }
        byte[] dk = pbkdf2Sha256(password.getBytes(StandardCharsets.UTF_8), salt.get(), iterations.get().intValue());
        return MessageDigest.isEqual(dk, expected.get());
    }

    /** Mirrors Python {@code int(text)}: empty on {@code ValueError}; arbitrary precision like Python ints. */
    private static Optional<BigInteger> parsePyInt(String text) {
        String trimmed = text.strip();
        if (!PY_INT.matcher(trimmed).matches()) {
            return Optional.empty();
        }
        // BigInteger accepts any Unicode decimal digit (Character.digit), as Python's int() does.
        return Optional.of(new BigInteger(trimmed.replace("_", "")));
    }

    /** Mirrors Python {@code bytes.fromhex}: ASCII whitespace is allowed between byte pairs only. */
    private static Optional<byte[]> fromHex(String text) {
        byte[] out = new byte[text.length() / 2];
        int n = 0;
        int i = 0;
        int len = text.length();
        while (i < len) {
            char c = text.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == 0x0B) {
                i++;
                continue;
            }
            if (i + 1 >= len) {
                return Optional.empty();
            }
            int hi = Character.digit(c, 16);
            int lo = Character.digit(text.charAt(i + 1), 16);
            if (hi < 0 || lo < 0 || c > 0x7F || text.charAt(i + 1) > 0x7F) {
                return Optional.empty();
            }
            out[n++] = (byte) ((hi << 4) | lo);
            i += 2;
        }
        byte[] result = new byte[n];
        System.arraycopy(out, 0, result, 0, n);
        return Optional.of(result);
    }

    /** RFC 8018 PBKDF2 with HMAC-SHA256 and a 32-byte derived key (Python's default {@code dklen}). */
    static byte[] pbkdf2Sha256(byte[] password, byte[] salt, int iterations) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            // HMAC keys of any length (including empty) are valid; SecretKeySpec rejects empty arrays, so an
            // empty password is fed through a dedicated key spec that HmacSHA256 hashes/pads like Python does.
            mac.init(password.length == 0 ? new EmptyKey() : new SecretKeySpec(password, HMAC));
            mac.update(salt);
            mac.update(new byte[] {0, 0, 0, 1});
            byte[] u = mac.doFinal();
            byte[] t = u.clone();
            for (int i = 1; i < iterations; i++) {
                u = mac.doFinal(u);
                for (int j = 0; j < SHA256_LEN; j++) {
                    t[j] ^= u[j];
                }
            }
            return t;
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    /** Zero-length HMAC key (equivalent to Python's HMAC with {@code b""} as key). */
    private static final class EmptyKey implements javax.crypto.SecretKey {
        private static final long serialVersionUID = 1L;

        @Override
        public String getAlgorithm() {
            return HMAC;
        }

        @Override
        public String getFormat() {
            return "RAW";
        }

        @Override
        public byte[] getEncoded() {
            return new byte[0];
        }
    }
}
