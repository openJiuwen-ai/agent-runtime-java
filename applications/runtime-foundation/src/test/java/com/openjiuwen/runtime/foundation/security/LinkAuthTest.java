/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

/**
 * Port of foundation/tests/unit_tests/test_link_auth.py: asymmetric Ed25519 tokens and in-process
 * TOFU fingerprint pinning. The database-backed binding is tested in the management layer.
 *
 * @since 2026-12-18
 */
class LinkAuthTest {
    private static LinkAuth auth(String mode) {
        Map<String, String> env = new HashMap<>();
        if (mode != null) {
            env.put("CLAW_LINK_AUTH_MODE", mode);
        }
        return new LinkAuth(env::get, Clock.systemUTC());
    }

    /** Most cases run in enforce mode; individual cases override it. */
    private final LinkAuth enforce = auth("enforce");

    // ---------- pure cryptography: signature verification ----------

    @Test
    void verifySignature_roundtrip_returnsClaims() throws LinkAuthError {
        // Given
        String[] pair = LinkAuth.generateKeypair();
        String tok = enforce.signToken("gw-1", "gateway", pair[0], pair[1]);
        // When
        Claims claims = enforce.verifySignature(tok);
        // Then
        assertThat(claims.iss()).isEqualTo("gw-1");
        assertThat(claims.typ()).isEqualTo("gateway");
        assertThat(claims.pub()).isEqualTo(pair[1]);
    }

    @Test
    void verifySignature_badSignature_rejected() {
        // Given
        String[] pair = LinkAuth.generateKeypair();
        String tok = enforce.signToken("gw-1", "gateway", pair[0], pair[1]);
        String payload = tok.substring(0, tok.indexOf('.'));
        // When / Then
        assertThatThrownBy(() -> enforce.verifySignature(payload + ".AAAA")).isInstanceOf(LinkAuthError.class);
    }

    @Test
    void verifySignature_tamperedPayload_rejected() {
        // Given
        String[] pair = LinkAuth.generateKeypair();
        String tok = enforce.signToken("gw-1", "gateway", pair[0], pair[1]);
        int dot = tok.indexOf('.');
        // When / Then
        assertThatThrownBy(() -> enforce.verifySignature(tok.substring(0, dot) + "x." + tok.substring(dot + 1)))
                .isInstanceOf(LinkAuthError.class);
    }

    @Test
    void verifySignature_forgedPub_rejected() {
        // Given an attacker swapping the embedded pub while signing with the victim key
        String[] victim = LinkAuth.generateKeypair();
        String[] attacker = LinkAuth.generateKeypair();
        String tok = enforce.signToken("gw-1", "gateway", victim[0], attacker[1]);
        // When / Then the embedded pub does not match the signature
        assertThatThrownBy(() -> enforce.verifySignature(tok)).isInstanceOf(LinkAuthError.class);
    }

    @Test
    void verifySignature_malformedToken_rejected() {
        assertThatThrownBy(() -> enforce.verifySignature("no-dot-here")).isInstanceOf(LinkAuthError.class);
    }

    @Test
    void verifySignature_expiredToken_rejected() {
        // Given
        String[] pair = LinkAuth.generateKeypair();
        String tok = enforce.signToken("gw-1", "gateway", pair[0], pair[1]);
        long future = System.currentTimeMillis() / 1000L + 10_000L;
        // When / Then
        assertThatThrownBy(() -> enforce.verifySignature(tok, 300, null, future)).isInstanceOf(LinkAuthError.class);
    }

    @Test
    void verifySignature_expectTypeMismatch_rejected() {
        // Given
        String[] pair = LinkAuth.generateKeypair();
        String tok = enforce.signToken("as-1", "agent_server", pair[0], pair[1]);
        // When / Then
        assertThatThrownBy(() -> enforce.verifySignature(tok, null, "gateway", null))
                .isInstanceOf(LinkAuthError.class);
    }

    // ---------- nonce replay ----------

    @Test
    void verifyToken_nonceReplay_rejectedSecondTime() {
        // Given
        NonceCache cache = new NonceCache(300, enforce);
        String[] pair = LinkAuth.generateKeypair();
        String tok = enforce.signToken("gw-1", "gateway", pair[0], pair[1]);
        // When the same token is replayed
        VerifyResult r1 = enforce.verifyToken(tok, "gateway", null, cache);
        VerifyResult r2 = enforce.verifyToken(tok, "gateway", null, cache);
        // Then
        assertThat(r1.ok()).isTrue();
        assertThat(r2.ok()).isFalse();
        assertThat(r2.reason()).isEqualTo("nonce replay");
    }

    // ---------- TOFU pinning ----------

    @Test
    void verifyAndPin_sameKey_passes() {
        // Given
        InMemoryPinStore store = new InMemoryPinStore();
        String[] pair = LinkAuth.generateKeypair();
        for (int i = 0; i < 3; i++) {
            String tok = enforce.buildToken("gw-1", "gateway", pair[0], pair[1]).orElseThrow();
            // When
            VerifyResult res = enforce.verifyAndPin(store, tok, "gateway", null);
            // Then
            assertThat(res.allowed()).isTrue();
            assertThat(res.ok()).isTrue();
        }
    }

    @Test
    void verifyAndPin_changedKey_rejected() {
        // Given a first TOFU record
        InMemoryPinStore store = new InMemoryPinStore();
        String[] pair = LinkAuth.generateKeypair();
        String tok = enforce.buildToken("gw-1", "gateway", pair[0], pair[1]).orElseThrow();
        assertThat(enforce.verifyAndPin(store, tok, "gateway", null).ok()).isTrue();
        // When an impersonator uses the same iss with a different key
        String[] impostor = LinkAuth.generateKeypair();
        String itok = enforce.buildToken("gw-1", "gateway", impostor[0], impostor[1]).orElseThrow();
        VerifyResult res = enforce.verifyAndPin(store, itok, "gateway", null);
        // Then
        assertThat(res.allowed()).isFalse();
        assertThat(res.reason()).isEqualTo("fingerprint mismatch");
    }

    @Test
    void fingerprint_samePublicKey_stable() {
        String pub = LinkAuth.generateKeypair()[1];
        assertThat(LinkAuth.fingerprint(pub)).isEqualTo(LinkAuth.fingerprint(pub)).hasSize(64);
    }

    // ---------- switch: off ----------

    @Test
    void buildTokenHeader_modeOff_noHeader() {
        String[] pair = LinkAuth.generateKeypair();
        assertThat(auth("off").buildTokenHeader("gw-1", "gateway", pair[0], pair[1])).isEmpty();
    }

    @Test
    void verifyAndPin_modeOff_allows() {
        VerifyResult res = auth("off").verifyAndPin(new InMemoryPinStore(), null, "gateway", null);
        assertThat(res.allowed()).isTrue();
        assertThat(res.mode()).isEqualTo(AuthMode.OFF);
    }

    @Test
    void getAuthMode_unset_defaultsOff() {
        assertThat(auth(null).getAuthMode()).isEqualTo(AuthMode.OFF);
    }

    // ---------- switch: enforce / observe ----------

    @Test
    void verifyAndPin_enforceRoundtrip_allowed() {
        // Given
        String[] pair = LinkAuth.generateKeypair();
        Map<String, String> headers = enforce.buildTokenHeader("gw-1", "gateway", pair[0], pair[1]);
        assertThat(headers).isNotEmpty();
        // When
        VerifyResult res = enforce.verifyAndPin(new InMemoryPinStore(), headers.values().iterator().next(),
                "gateway", null);
        // Then
        assertThat(res.allowed()).isTrue();
        assertThat(res.ok()).isTrue();
    }

    @Test
    void verifyAndPin_enforceMissingToken_rejected() {
        VerifyResult res = enforce.verifyAndPin(new InMemoryPinStore(), null, "gateway", null);
        assertThat(res.allowed()).isFalse();
        assertThat(res.ok()).isFalse();
    }

    @Test
    void verifyAndPin_observe_allowsButReportsFailure() {
        VerifyResult res = auth("observe").verifyAndPin(new InMemoryPinStore(), null, "gateway", null);
        assertThat(res.allowed()).isTrue();
        assertThat(res.ok()).isFalse();
    }

    @Test
    void envelope_sealOpen_roundtrip() throws Exception {
        // Given an X25519 recipient
        byte[][] recipient = Primitives.x25519Generate();
        EnvelopeCryptoProvider provider = new EnvelopeCryptoProvider();
        // When
        SealedMessage sealed = provider.seal(recipient[1], "secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        // Then
        assertThat(new String(provider.open(recipient[0], sealed), java.nio.charset.StandardCharsets.UTF_8))
                .isEqualTo("secret");
        assertThat(sealed.dekAlgorithm()).isEqualTo(Models.DEK_ALGORITHM);
    }

    @Test
    void signer_signVerify_roundtrip() {
        // Given
        byte[][] pair = Primitives.ed25519Generate();
        KeyPair keypair = new KeyPair("sign", "Ed25519", pair[0], pair[1], Primitives.fingerprint(pair[1]));
        byte[] data = "payload".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        // When
        byte[] signature = Signing.makeSigner(keypair).sign(data);
        // Then
        assertThat(Signing.makeVerifier(pair[1]).verify(data, signature)).isTrue();
        assertThat(Signing.makeVerifier(pair[1]).verify("other".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                signature)).isFalse();
    }
}
