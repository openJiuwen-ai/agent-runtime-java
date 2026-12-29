/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Tests of {@link RuntimeIdentity} (manager_server/core/instance/runtime_identity.py has no dedicated Python test;
 * these pin the documented {@code /healthz} contract against a loopback stub).
 *
 * @since 2026-12-18
 */
class RuntimeIdentityTest {
    @Test
    void fetchRuntimeIdentityFromHealth_namespaceInBody_returned() {
        // Given
        try (HealthStubServer server = new HealthStubServer(200, "{\"ok\":true,\"namespace\":\" tenant \"}")) {
            // When
            Map<String, Object> identity = new RuntimeIdentity().fetchRuntimeIdentityFromHealth(server.baseUrl());

            // Then
            assertThat(identity).isEqualTo(Map.of("namespace", "tenant"));
            assertThat(server.paths).containsExactly("/healthz");
        }
    }

    @Test
    void fetchRuntimeIdentityFromHealth_nonJsonBody_defaultNamespace() {
        // Given
        try (HealthStubServer server = new HealthStubServer(200, "ok")) {
            // When / Then
            assertThat(new RuntimeIdentity().fetchRuntimeIdentityFromHealth(server.baseUrl()))
                    .isEqualTo(Map.of("namespace", "default"));
        }
    }

    @Test
    void fetchRuntimeIdentityFromHealth_errorStatus_rejected() {
        // Given
        try (HealthStubServer server = new HealthStubServer(500, "boom")) {
            // When / Then
            assertThatThrownBy(() -> new RuntimeIdentity().fetchRuntimeIdentityFromHealth(server.baseUrl()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("runtime health check rejected status=500 url=" + server.baseUrl()
                            + "/healthz detail='boom'");
        }
    }

    @Test
    void fetchRuntimeIdentityFromHealth_blankHost_rejected() {
        // Given / When / Then
        assertThatThrownBy(() -> new RuntimeIdentity().fetchRuntimeIdentityFromHealth(" / "))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("runtime_host is empty");
    }
}
