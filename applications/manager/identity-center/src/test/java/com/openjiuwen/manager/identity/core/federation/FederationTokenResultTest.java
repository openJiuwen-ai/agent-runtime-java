/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.runtime.service.ExternalIdentity;
import com.openjiuwen.runtime.service.FederationAuthenticationResult;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Behaviour of identity_center/core/federation/contracts.py ({@code FederationTokenResult}).
 */
class FederationTokenResultTest {

    private static final ExternalIdentity IDENTITY =
            new ExternalIdentity("keycloak", "https://sso.example.test", "subject", "Alice");

    @Test
    void constructor_pythonDefaults_leaveExpiryAndSessionUnset() {
        // Given / When
        FederationTokenResult result = new FederationTokenResult("req", IDENTITY, Map.of("access_token", "a"));

        // Then
        assertThat(result.accessExpiresAt()).isNull();
        assertThat(result.accessExpiresAtValue()).isEmpty();
        assertThat(result.externalSid()).isNull();
        assertThat(result.toAuthenticationResult()).isEqualTo(new FederationAuthenticationResult("req", IDENTITY));
    }

    @Test
    void toString_tokenBundle_isNeverPrinted() {
        // Given
        FederationTokenResult result = new FederationTokenResult(
                "req", IDENTITY, Map.of("access_token", "secret-access-token"), 1_700_000_000L, "sid-1");

        // When
        String text = result.toString();

        // Then: field(repr=False) keeps the tokens out of logs.
        assertThat(text).doesNotContain("secret-access-token").doesNotContain("tokenBundle")
                .contains("1700000000").contains("sid-1");
        assertThat(result.tokenBundle()).containsEntry("access_token", "secret-access-token");
    }
}
