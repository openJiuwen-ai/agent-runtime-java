/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import java.util.Arrays;
import java.util.Objects;

/**
 * Port of foundation/security/models.py {@code SealedMessage}: envelope encryption result
 * (ephemeral public key + wrapped data key + ciphertext).
 *
 * @param epk ephemeral X25519 public key
 * @param wrappedKey DEK wrapped by the KEK ({@code nonce|ciphertext})
 * @param ciphertext AES-256-GCM(DEK, plaintext) ({@code nonce|ciphertext})
 * @param dekAlgorithm envelope algorithm id, default {@link Models#DEK_ALGORITHM}
 * @since 2026-12-18
 */
public record SealedMessage(byte[] epk, byte[] wrappedKey, byte[] ciphertext, String dekAlgorithm) {
    /**
     * Creates a sealed message with the default algorithm id.
     *
     * @param epk ephemeral public key
     * @param wrappedKey wrapped key
     * @param ciphertext ciphertext
     */
    public SealedMessage(byte[] epk, byte[] wrappedKey, byte[] ciphertext) {
        this(epk, wrappedKey, ciphertext, Models.DEK_ALGORITHM);
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof SealedMessage)) {
            return false;
        }
        SealedMessage that = (SealedMessage) other;
        return Arrays.equals(epk, that.epk) && Arrays.equals(wrappedKey, that.wrappedKey)
                && Arrays.equals(ciphertext, that.ciphertext) && Objects.equals(dekAlgorithm, that.dekAlgorithm);
    }

    @Override
    public int hashCode() {
        return Objects.hash(Arrays.hashCode(epk), Arrays.hashCode(wrappedKey), Arrays.hashCode(ciphertext),
                dekAlgorithm);
    }

    @Override
    public String toString() {
        return "SealedMessage(epk=" + Arrays.toString(epk) + ", wrapped_key=" + Arrays.toString(wrappedKey)
                + ", ciphertext=" + Arrays.toString(ciphertext) + ", dek_algorithm=" + dekAlgorithm + ")";
    }
}
