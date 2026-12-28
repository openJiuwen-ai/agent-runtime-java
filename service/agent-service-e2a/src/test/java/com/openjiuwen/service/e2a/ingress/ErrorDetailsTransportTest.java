/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.ingress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import com.openjiuwen.service.e2a.bridge.FamilyHandler;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.http.E2AExtensionHttpController;
import com.openjiuwen.service.e2a.wire.E2AJson;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Follows the details of a failure through both transports up to the payload the WebUI reads.
 *
 * <p>The two {@code gatewayPayload...} methods repeat what the gateway does with an answer: over WebSocket the
 * object {@code body.details} becomes the payload; over HTTP the payload starts with the text and the code of
 * {@code error} and takes over the keys of {@code error.details} that are still missing
 * ({@code http_unary_to_agent_response} in {@code southbound/data/http_sse.py}). In both cases the web channel then
 * copies {@code payload.error} and {@code payload.code} to the response frame.
 *
 * @since 2026-12-23
 */
class ErrorDetailsTransportTest {
    private static final Map<String, Object> EXPECTED = Map.of("code", "SKILL_FILE_TOO_LARGE", "error", "too large",
            "detail_key", "skills.fileTooLarge", "detail_params", Map.of("limit", 32));

    private final E2ADispatcher dispatcher = new E2ADispatcher(new FamilyHandler(request -> HandlerResult.fail(
            "SKILL_FILE_TOO_LARGE", "too large", Map.of("detail_key", "skills.fileTooLarge", "detail_params",
                    Map.of("limit", 32)))), null);

    @Test
    void webSocketFailure_detailsArriveAtTheTopOfThePayload() throws Exception {
        List<String> frames = new ArrayList<>();
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("c1");
        when(session.isOpen()).thenReturn(true);
        doAnswer(call -> frames.add(((TextMessage) call.getArgument(0)).getPayload())).when(session)
                .sendMessage(any());

        new E2AWireHandler(dispatcher, null).handleMessage(session, new TextMessage(
                "{\"request_id\":\"r1\",\"method\":\"skills.import_upload\",\"channel\":\"web\",\"params\":{}}"));

        assertThat(frames).hasSize(1);
        assertThat(gatewayPayloadOfFrame(E2AJson.readMap(frames.get(0)))).isEqualTo(EXPECTED);
    }

    @Test
    void httpFailure_detailsArriveAtTheTopOfThePayload() throws Exception {
        String body = standaloneSetup(new E2AExtensionHttpController(dispatcher)).build()
                .perform(post("/api/v1/skills/actions/import-upload").contentType("application/json").content("{}"))
                .andReturn().getResponse().getContentAsString();

        assertThat(gatewayPayloadOfHttpBody(E2AJson.readMap(body))).isEqualTo(EXPECTED);
    }

    private static Map<String, Object> gatewayPayloadOfFrame(Map<String, Object> frame) {
        assertThat(frame).containsEntry("response_kind", "e2a.error").containsEntry("status", "failed");
        return child(child(frame, "body"), "details");
    }

    private static Map<String, Object> gatewayPayloadOfHttpBody(Map<String, Object> body) {
        assertThat(body).containsEntry("ok", false);
        Map<String, Object> error = child(body, "error");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", error.get("message"));
        payload.put("code", error.get("code"));
        child(error, "details").forEach(payload::putIfAbsent);
        return payload;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> child(Map<String, Object> parent, String key) {
        assertThat(parent.get(key)).isInstanceOf(Map.class);
        return (Map<String, Object>) parent.get(key);
    }
}
