/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.wire.E2AEnvelope;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Tests that both transports produce the same request context for the same request (requirement R10).
 *
 * @since 2026-12-18
 */
class TransportEquivalenceTest {
    @Test
    void context_sameChatRequest_matchesWebSocketContext() {
        // Given
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("query", "hello");
        params.put("mode", "agent");
        E2AEnvelope envelope = new E2AEnvelope(null, "r1", "s1", "web", "u1", "chat.send", params, true, null, null,
                null, null);

        // When
        E2ARequestContext overWebSocket = E2ARequestContext.fromEnvelope(envelope);
        E2ARequestContext overHttp = E2AHttpController.context("chat.send", params, "s1", "r1", "u1", "web", true);

        // Then
        assertThat(overHttp.method()).isEqualTo(overWebSocket.method());
        assertThat(overHttp.params()).isEqualTo(overWebSocket.params());
        assertThat(overHttp.sessionId()).isEqualTo(overWebSocket.sessionId());
        assertThat(overHttp.requestId()).isEqualTo(overWebSocket.requestId());
        assertThat(overHttp.userId()).isEqualTo(overWebSocket.userId());
        assertThat(overHttp.channel()).isEqualTo(overWebSocket.channel());
        assertThat(overHttp.isStream()).isEqualTo(overWebSocket.isStream());
    }

    @Test
    void context_missingIdentity_matchesWebSocketDefaults() {
        // Given
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("session_id", "s1");
        E2AEnvelope envelope = new E2AEnvelope(null, null, "s1", null, null, "session.get_metadata", params, false,
                null, null, null, null);

        // When
        E2ARequestContext overWebSocket = E2ARequestContext.fromEnvelope(envelope);
        E2ARequestContext overHttp = E2AHttpController.context("session.get_metadata", params, "s1", null, null,
                null, false);

        // Then
        assertThat(overHttp.userId()).isEqualTo(overWebSocket.userId()).isEqualTo(E2ARequestContext.ANONYMOUS_USER);
        assertThat(overHttp.tenantIdentity()).isNull();
        assertThat(overWebSocket.tenantIdentity()).isNull();
        assertThat(overHttp.requestId()).isNotBlank();
        assertThat(overWebSocket.requestId()).isNull();
    }

    @Test
    void context_pathSessionId_overridesBody() {
        // Given
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("session_id", "from-body");

        // When
        E2ARequestContext context = E2AHttpController.context("session.rename", body, "from-path", "r1", null, null,
                false);

        // Then
        assertThat(context.sessionId()).isEqualTo("from-path");
        assertThat(context.params()).containsEntry("session_id", "from-path");
    }

    @Test
    void context_missingChannel_defaultsToWeb() {
        // Given / When
        E2ARequestContext context = E2AHttpController.context("session.list", null, null, "r1", null, null, false);

        // Then
        assertThat(context.channel()).isEqualTo("web");
        assertThat(context.params()).isEmpty();
    }
}
