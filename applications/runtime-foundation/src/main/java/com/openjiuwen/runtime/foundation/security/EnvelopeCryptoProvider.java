/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.security.GeneralSecurityException;

/**
 * Port of foundation/security/crypto.py {@code EnvelopeCryptoProvider}.
 *
 * <p>Default stateless provider (keys are passed per call):
 * <ul>
 *   <li>Symmetric: AES-256-GCM, {@code key} is a 32-byte DEK, ciphertext carries a 12-byte nonce and tag.</li>
 *   <li>Envelope: a random DEK encrypts the data; the DEK is wrapped for the peer X25519 public key via
 *   ECDH + HKDF and shipped with the ciphertext.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
public class EnvelopeCryptoProvider implements ICryptoProvider {
    private static final int DEK_BYTES = 32;

    @Override
    public byte[] generateDataKey() {
        return Primitives.randomBytes(DEK_BYTES);
    }

    @Override
    public byte[] aeadEncrypt(byte[] key, byte[] plaintext, byte[] associatedData) throws GeneralSecurityException {
        return Primitives.aeadEncrypt(key, plaintext, associatedData);
    }

    @Override
    public byte[] aeadDecrypt(byte[] key, byte[] ciphertext, byte[] associatedData) throws GeneralSecurityException {
        return Primitives.aeadDecrypt(key, ciphertext, associatedData);
    }

    @Override
    public SealedMessage seal(byte[] recipientPublic, byte[] plaintext) throws GeneralSecurityException {
        byte[] dek = generateDataKey();
        byte[] ciphertext = Primitives.aeadEncrypt(dek, plaintext, null);
        byte[][] wrapped = Primitives.wrapKey(recipientPublic, dek);
        return new SealedMessage(wrapped[0], wrapped[1], ciphertext, Models.DEK_ALGORITHM);
    }

    @Override
    public byte[] open(byte[] recipientPrivate, SealedMessage sealed) throws GeneralSecurityException {
        byte[] dek = Primitives.unwrapKey(recipientPrivate, sealed.epk(), sealed.wrappedKey());
        return Primitives.aeadDecrypt(dek, sealed.ciphertext(), null);
    }
}
