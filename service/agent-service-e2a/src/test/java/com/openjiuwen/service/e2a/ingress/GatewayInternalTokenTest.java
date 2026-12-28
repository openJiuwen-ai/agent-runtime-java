/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.ingress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.e2a.bridge.FamilyHandler;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tests that only a connection of the gateway can deliver an OAuth callback.
 *
 * @since 2026-12-28
 */
class GatewayInternalTokenTest {
    private final GatewayInternalToken token = new GatewayInternalToken(Map.of(GatewayInternalToken.VARIABLE,
            " secret-1 ")::get);

    @Test
    void accepts_configured_onlyTheOneEqualValue() {
        assertThat(token.accepts(List.of("secret-1"))).isTrue();
        assertThat(token.accepts(List.of("secret-2"))).isFalse();
        assertThat(token.accepts(List.of(""))).isFalse();
        assertThat(token.accepts(List.of("secret-1", "secret-1"))).isFalse();
        assertThat(token.accepts(List.of())).isFalse();
        assertThat(token.accepts(null)).isFalse();
    }

    @Test
    void accepts_notConfigured_everyConnection() {
        assertThat(new GatewayInternalToken(name -> null).accepts(null)).isTrue();
        assertThat(new GatewayInternalToken(name -> " ").accepts(List.of("x"))).isTrue();
    }

    @Test
    void callback_connectionWithoutToken_isRefusedWhateverTheChannelSays() throws Exception {
        String frame = answerTo("command.mcp", token, new HttpHeaders());

        assertThat(frame).contains("\"code\":\"PERMISSION\"").contains("\"status\":\"failed\"")
                .contains("connection-level token").doesNotContain("secret-1");
    }

    @Test
    void callback_connectionWithToken_reachesTheHandler() throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.add("x-jiuwen-gateway-internal", "secret-1");

        assertThat(answerTo("command.mcp", token, headers)).contains("\"completed\":true");
    }

    @Test
    void otherMethodsAndUnconfiguredServer_needNoToken() throws Exception {
        assertThat(answerTo("mcp.list", token, new HttpHeaders())).contains("\"completed\":true");
        assertThat(answerTo("command.mcp", new GatewayInternalToken(name -> null), null))
                .contains("\"completed\":true");
    }

    private static String answerTo(String method, GatewayInternalToken token, HttpHeaders headers) throws Exception {
        List<String> frames = new ArrayList<>();
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("c1");
        when(session.isOpen()).thenReturn(true);
        when(session.getHandshakeHeaders()).thenReturn(headers);
        doAnswer(call -> frames.add(call.getArgument(0, TextMessage.class).getPayload())).when(session)
                .sendMessage(any());
        E2ADispatcher dispatcher = new E2ADispatcher(
                new FamilyHandler(request -> HandlerResult.ok(Map.of("completed", true))), null);

        new E2AWireHandler(dispatcher, null, token).handleMessage(session, new TextMessage("{\"request_id\":\"r1\","
                + "\"method\":\"" + method + "\",\"channel\":\"gateway\",\"params\":{\"action\":\"oauth_callback\"}}"));

        assertThat(frames).hasSize(1);
        return frames.get(0);
    }
}
