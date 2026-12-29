/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.runtime.service.FederationError;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;

/**
 * Tests for {@link FederationCode} (port of identity_center/security/federation_code.py). Golden envelopes were
 * sealed by pyca/cryptography ({@code security/gen_golden.py}) with the Python key.
 *
 * @since 2026-12-18
 */
class FederationCodeTest {
    private static final String INVALID = "federation login code is invalid";

    @TempDir
    Path dir;

    @Test
    void hkdfSha256_pythonPrivatePem_sameKeyAsCryptographyHkdf() {
        // Given
        byte[] pem = SecurityTestSupport.golden().get("private_pem").asText().getBytes(StandardCharsets.UTF_8);

        // When
        byte[] key = FederationCode.hkdfSha256(pem,
                "identity-center/federation-code/v1".getBytes(StandardCharsets.US_ASCII), 32);

        // Then
        assertThat(HexFormat.of().formatHex(key)).isEqualTo(SecurityTestSupport.golden().get("hkdf_key_hex").asText());
    }

    @Test
    void openToken_pythonSealedEnvelopes_returnsToken() {
        // Given
        FederationCode code = new FederationCode(SecurityTestSupport.goldenKeys(dir));
        for (JsonNode c : SecurityTestSupport.golden().get("envelopes")) {
            // When
            String token = code.openToken(c.get("envelope").asText(), c.get("user_id").asText());

            // Then
            assertThat(token).isEqualTo(c.get("token").asText());
        }
    }

    @Test
    void sealToken_pythonNonce_byteIdenticalEnvelope() {
        // Given
        FederationCode code = new FederationCode(SecurityTestSupport.goldenKeys(dir));
        for (JsonNode c : SecurityTestSupport.golden().get("envelopes")) {
            byte[] nonce = HexFormat.of().parseHex(c.get("nonce_hex").asText());

            // When
            String envelope = code.sealToken(c.get("token").asText(), c.get("user_id").asText(), nonce);

            // Then
            assertThat(envelope).isEqualTo(c.get("envelope").asText());
        }
    }

    @Test
    void sealToken_accessToken_isNotPlainJwtAndRoundTrips() {
        // Given: from test_customer_access_token_is_sealed_until_browser_exchange
        FederationCode code = new FederationCode(SecurityTestSupport.goldenKeys(dir));
        String raw = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJzdWJqZWN0LTEifQ.sig";

        // When
        String sealed = code.sealToken(raw, "user-1");
        String again = code.sealToken(raw, "user-1");

        // Then: random nonce per envelope, padded URL-safe base64, opens only for the bound user
        assertThat(sealed).doesNotStartWith("eyJ").isNotEqualTo(again);
        assertThat(Base64.getUrlDecoder().decode(sealed)).hasSize(12 + raw.length() + 16);
        assertThat(code.openToken(sealed, "user-1")).isEqualTo(raw);
        assertThatThrownBy(() -> code.openToken(sealed, "user-2"))
                .isInstanceOf(FederationError.class).hasMessage(INVALID);
    }

    @Test
    void openToken_tamperedOrMalformed_federationError() {
        // Given
        FederationCode code = new FederationCode(SecurityTestSupport.goldenKeys(dir));
        String sealed = code.sealToken("token", "user-1");
        byte[] raw = Base64.getUrlDecoder().decode(sealed);
        raw[raw.length - 1] ^= 1;
        String tampered = Base64.getUrlEncoder().encodeToString(raw);

        // When / Then
        for (String bad : new String[] {tampered, "", "QQ==", "AAAAAAAAAAA=", "AAAAAAAAAAAAAAAA", "not base64!",
            sealed.substring(0, sealed.length() - 1), sealed + "\n", "\u00e9\u00e9\u00e9\u00e9"}) {
            assertThatThrownBy(() -> code.openToken(bad, "user-1")).as(bad)
                    .isInstanceOf(FederationError.class).hasMessage(INVALID);
        }
        assertThatThrownBy(() -> code.openToken(sealed, "\uD800"))
                .isInstanceOf(FederationError.class).hasMessage(INVALID);
    }

    @Test
    void strictUrlSafeDecode_pythonB64decodeTable_sameAcceptance() {
        // Given: base64.b64decode(s, altchars=b"-_", validate=True) results from Python
        Iterator<Map.Entry<String, JsonNode>> cases = SecurityTestSupport.golden().get("b64decode").fields();
        while (cases.hasNext()) {
            Map.Entry<String, JsonNode> entry = cases.next();
            String input = entry.getKey();
            if (entry.getValue().isNull()) {
                // When / Then: Python raised binascii.Error / ValueError
                assertThatThrownBy(() -> FederationCode.strictUrlSafeDecode(input)).as(input)
                        .isInstanceOf(FederationError.class);
            } else {
                assertThat(HexFormat.of().formatHex(FederationCode.strictUrlSafeDecode(input))).as(input)
                        .isEqualTo(entry.getValue().asText());
            }
        }
    }

    @Test
    void sealToken_keyNotLoaded_runtimeError() {
        // Given
        FederationCode code = new FederationCode(new JwtKeys(Clock.systemUTC()));

        // When / Then
        assertThatThrownBy(() -> code.sealToken("t", "u")).isInstanceOf(IllegalStateException.class)
                .hasMessage("JWT signing key not loaded; call load_signing_key(handler) at startup");
        assertThatThrownBy(() -> code.openToken("", "u")).isInstanceOf(IllegalStateException.class);
    }
}
