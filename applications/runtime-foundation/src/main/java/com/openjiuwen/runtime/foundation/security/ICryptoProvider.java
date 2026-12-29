/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.security.GeneralSecurityException;

/**
 * Port of foundation/security/interfaces.py {@code ICryptoProvider}: symmetric AEAD plus
 * public-key envelope (hybrid) encryption.
 *
 * <ul>
 *   <li>{@code generateDataKey} / {@code aead*}: symmetric AES-256-GCM for bulk data.</li>
 *   <li>{@code seal} / {@code open}: envelope encryption - a random DEK encrypts the data and is wrapped
 *   with the peer public key; the recipient unwraps the DEK with its private key and decrypts. The
 *   asymmetric part only distributes the key; data stays symmetrically encrypted.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
public interface ICryptoProvider {
    /**
     * Generates a random data key.
     *
     * @return 32-byte DEK
     */
    byte[] generateDataKey();

    /**
     * AEAD encryption.
     *
     * @param key key
     * @param plaintext plaintext
     * @param associatedData AAD, or {@code null}
     * @return nonce|ciphertext|tag
     * @throws GeneralSecurityException on cipher failure
     */
    byte[] aeadEncrypt(byte[] key, byte[] plaintext, byte[] associatedData) throws GeneralSecurityException;

    /**
     * AEAD encryption without associated data.
     *
     * @param key key
     * @param plaintext plaintext
     * @return nonce|ciphertext|tag
     * @throws GeneralSecurityException on cipher failure
     */
    default byte[] aeadEncrypt(byte[] key, byte[] plaintext) throws GeneralSecurityException {
        return aeadEncrypt(key, plaintext, null);
    }

    /**
     * AEAD decryption.
     *
     * @param key key
     * @param ciphertext nonce|ciphertext|tag
     * @param associatedData AAD, or {@code null}
     * @return plaintext
     * @throws GeneralSecurityException when authentication fails
     */
    byte[] aeadDecrypt(byte[] key, byte[] ciphertext, byte[] associatedData) throws GeneralSecurityException;

    /**
     * AEAD decryption without associated data.
     *
     * @param key key
     * @param ciphertext nonce|ciphertext|tag
     * @return plaintext
     * @throws GeneralSecurityException when authentication fails
     */
    default byte[] aeadDecrypt(byte[] key, byte[] ciphertext) throws GeneralSecurityException {
        return aeadDecrypt(key, ciphertext, null);
    }

    /**
     * Envelope-encrypts for a recipient public key.
     *
     * @param recipientPublic recipient X25519 public key
     * @param plaintext plaintext
     * @return sealed message
     * @throws GeneralSecurityException on cipher failure
     */
    SealedMessage seal(byte[] recipientPublic, byte[] plaintext) throws GeneralSecurityException;

    /**
     * Opens an envelope with the recipient private key.
     *
     * @param recipientPrivate recipient X25519 private key
     * @param sealed sealed message
     * @return plaintext
     * @throws GeneralSecurityException when authentication fails
     */
    byte[] open(byte[] recipientPrivate, SealedMessage sealed) throws GeneralSecurityException;
}
