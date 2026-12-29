/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

/**
 * Port of foundation/security/link_auth.py {@code Claims}: issuer identity, type, issue time, nonce
 * and the issuer Ed25519 public key (base64) used for verification and fingerprint pinning.
 *
 * @param iss issuer service id
 * @param typ issuer service type
 * @param iat issue time (Unix seconds)
 * @param nonce random nonce
 * @param pub issuer public key (base64 of the 32-byte raw key)
 * @since 2026-12-18
 */
public record Claims(String iss, String typ, long iat, String nonce, String pub) {
}
