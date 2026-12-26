/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

/**
 * Tests for {@link SignProvider} (port of manager_server/security/sign_provider.py).
 */
class SignProviderTest {
    @Test
    void getConfigSignatureProvider_beforeInitialisation_isEmpty() {
        // Given a fresh provider
        SignProvider provider = new SignProvider();

        // When / Then nothing is installed yet
        assertThat(provider.getConfigSignatureProvider()).isEmpty();
        assertThat(provider.getManagerSigningKey()).isEmpty();
    }

    @Test
    void setManagerSigningKey_key_installsEd25519SignerWithKeyVersion() {
        // Given a signing key
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();
        ManagerSigningKey key = new ManagerSigningKey("v3", pair.privateRaw(), pair.publicRaw(),
                CryptoPrimitives.fingerprint(pair.publicRaw()));
        SignProvider provider = new SignProvider();

        // When installing it
        provider.setManagerSigningKey(key);

        // Then the signer uses Ed25519, the key version and the private key
        SignatureProvider signer = provider.getConfigSignatureProvider().orElseThrow();
        assertThat(signer.alg()).isEqualTo("Ed25519");
        assertThat(signer.keyVersion()).isEqualTo("v3");
        byte[] data = "payload".getBytes(StandardCharsets.UTF_8);
        assertThat(CryptoPrimitives.ed25519Verify(pair.publicRaw(), data, signer.sign(data))).isTrue();
        assertThat(provider.getManagerSigningKey()).contains(key);
    }

    @Test
    void setManagerSigningKey_null_clearsSignerAndKey() {
        // Given an initialised provider
        CryptoPrimitives.RawKeyPair pair = CryptoPrimitives.ed25519Generate();
        SignProvider provider = new SignProvider();
        provider.setManagerSigningKey(new ManagerSigningKey("v1", pair.privateRaw(), pair.publicRaw(), "fp"));

        // When clearing it
        provider.setManagerSigningKey(null);

        // Then both are empty again
        assertThat(provider.getConfigSignatureProvider()).isEmpty();
        assertThat(provider.getManagerSigningKey()).isEmpty();
    }
}
