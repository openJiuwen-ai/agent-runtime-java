/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.paths.AgentServicePaths;
import com.openjiuwen.service.spec.security.AuthorizationRequest;
import com.openjiuwen.service.spec.security.AuthorizedResource;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Tests for the join point argument snapshot extension of the authorization
 * request builder (issue #151: hand the full handler material to authorizers
 * under {@code http.args}, parsing stays with the authorizer).
 *
 * @since 0.1.6
 */
class AuthorizationRequestBuilderHandlerArgsTest {
    private static final AuthorizedResource RESET_ANNOTATION = annotationOf(ResetStub.class);

    @Test
    void joinPointArgumentsAreSnapshottedPositionally() {
        HttpHeaders headers = new HttpHeaders();
        headers.add("X-User-Id", "op-1");
        List<Object> arguments = List.of("{\"conversation_id\":\"conv-1\"}", headers);

        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, headers,
                "/v1/reset", arguments);

        Map<String, Object> handlerArgs = handlerArgsOf(request);
        assertThat(handlerArgs).containsEntry("0", "{\"conversation_id\":\"conv-1\"}");
        assertThat(handlerArgs.get("1")).isInstanceOf(Map.class);
        assertThat(handlerArgs.get("1")).asInstanceOf(InstanceOfAssertFactories.map(Object.class, Object.class))
                .containsEntry("X-User-Id", List.of("op-1"));
    }

    @Test
    void servletContainerObjectsAreOmitted() {
        List<Object> arguments = Arrays.asList("raw", mockRequest(), mockResponse());

        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/v1/reset", arguments);

        Map<String, Object> handlerArgs = handlerArgsOf(request);
        assertThat(handlerArgs).containsOnlyKeys("0");
        assertThat(handlerArgs).containsEntry("0", "raw");
    }

    @Test
    void nullArgumentKeepsItsPosition() {
        List<Object> arguments = Arrays.asList(null, "raw");

        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/v1/reset", arguments);

        Map<String, Object> handlerArgs = handlerArgsOf(request);
        assertThat(handlerArgs).hasSize(2);
        assertThat(handlerArgs).containsKey("0");
        assertThat(handlerArgs).containsEntry("1", "raw");
    }

    @Test
    void bodyResourceIdAndHandlerArgsCoexist() {
        List<Object> arguments = List.of(new ResetBody("conv-9"));

        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/v1/reset", arguments);

        assertThat(request.extensions())
                .containsEntry(AgentServicePaths.EXTENSION_RESOURCE_ID, "conv-9");
        assertThat(handlerArgsOf(request)).containsKey("0");
    }

    @Test
    void pathResourceIdAndHandlerArgsCoexist() {
        List<Object> arguments = List.of("raw");

        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/api/sessions/session-3/pause", arguments);

        assertThat(request.extensions())
                .containsEntry(AgentServicePaths.EXTENSION_RESOURCE_ID, "session-3");
        assertThat(handlerArgsOf(request)).containsEntry("0", "raw");
    }

    @Test
    void emptyArgumentsKeepTheExtensionAbsent() {
        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/v1/reset", List.of());

        assertThat(request.extensions()).doesNotContainKey(AgentServicePaths.EXTENSION_HANDLER_ARGS);
    }

    @Test
    void nullArgumentsKeepTheExtensionAbsent() {
        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/v1/reset", null);

        assertThat(request.extensions()).doesNotContainKey(AgentServicePaths.EXTENSION_HANDLER_ARGS);
    }

    @Test
    void headersArgumentIsDefensivelyCopied() {
        HttpHeaders headers = new HttpHeaders();
        headers.add("X-User-Id", "op-1");
        List<Object> arguments = List.of(headers);

        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, headers,
                "/v1/reset", arguments);
        headers.add("X-User-Id", "mutated-after-build");

        Map<String, Object> handlerArgs = handlerArgsOf(request);
        assertThat(handlerArgs.get("0")).asInstanceOf(InstanceOfAssertFactories.map(Object.class, Object.class))
                .containsEntry("X-User-Id", List.of("op-1"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> handlerArgsOf(AuthorizationRequest request) {
        return (Map<String, Object>) request.extensions().get(AgentServicePaths.EXTENSION_HANDLER_ARGS);
    }

    private static jakarta.servlet.http.HttpServletRequest mockRequest() {
        return new MockHttpServletRequest("POST", "/v1/reset");
    }

    private static jakarta.servlet.http.HttpServletResponse mockResponse() {
        return new MockHttpServletResponse();
    }

    private static AuthorizedResource annotationOf(Class<?> stub) {
        try {
            return stub.getDeclaredMethod("reset", Object.class).getAnnotation(AuthorizedResource.class);
        } catch (NoSuchMethodException exception) {
            throw new IllegalStateException("stub method missing", exception);
        }
    }

    private static final class ResetStub {
        @AuthorizedResource(resource = "session", action = "reset", resourceIdProperty = "conversationId")
        void reset(Object arguments) {
            // Annotation carrier only.
        }
    }

    /** Body DTO carrying the conversation id. */
    private static final class ResetBody {
        private final String conversationId;

        ResetBody(String conversationId) {
            this.conversationId = conversationId;
        }

        public String getConversationId() {
            return conversationId;
        }
    }
}
