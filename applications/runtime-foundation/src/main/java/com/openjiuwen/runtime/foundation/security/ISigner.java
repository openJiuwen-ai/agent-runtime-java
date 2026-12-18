/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

/**
 * Port of foundation/security/interfaces.py {@code ISigner}: signs arbitrary bytes with the local
 * private key. Implementations are pluggable; callers depend on the interface only.
 *
 * @since 2026-12-18
 */
public interface ISigner {
    /**
     * Algorithm name.
     *
     * @return algorithm, e.g. {@code Ed25519}
     */
    String algorithm();

    /**
     * Signs data.
     *
     * @param data data
     * @return signature
     */
    byte[] sign(byte[] data);
}
