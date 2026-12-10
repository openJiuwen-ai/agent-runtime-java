/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.paths.AgentServicePaths;
import com.openjiuwen.service.spec.security.AuthorizationRequest;
import com.openjiuwen.service.spec.security.AuthorizedResource;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

/**
 * Tests for the body-carried {@code resource.id} extraction of the
 * authorization request builder (issue #151: reset/query authorizers could
 * not see the {@code conversation_id} they are expected to judge).
 *
 * @since 0.1.6
 */
class AuthorizationRequestBuilderBodyIdTest {
    private static final AuthorizedResource RESET_ANNOTATION = resetAnnotation();

    private static AuthorizedResource resetAnnotation() {
        try {
            return ResetControllerStub.class.getDeclaredMethod("reset", Object.class)
                    .getAnnotation(AuthorizedResource.class);
        } catch (NoSuchMethodException exception) {
            throw new IllegalStateException("stub method missing", exception);
        }
    }

    @Test
    void dtoBodyInjectsResourceIdExtension() {
        HttpHeaders headers = new HttpHeaders();
        headers.add("X-User-Id", "op-1");

        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, headers, "/v1/reset",
                new ResetBody("conv-42"));

        assertThat(request.extensions())
                .containsEntry(AgentServicePaths.EXTENSION_RESOURCE_ID, "conv-42");
        assertThat(request.userId()).isEqualTo("op-1");
    }

    @Test
    void rawJsonBodyInjectsSnakeCaseResourceIdExtension() {
        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/v1/reset", "{\"conversation_id\":\"conv-raw\",\"unrelated\":1}");

        assertThat(request.extensions())
                .containsEntry(AgentServicePaths.EXTENSION_RESOURCE_ID, "conv-raw");
    }

    @Test
    void rawJsonBodyWithCamelCaseKeyAlsoInjects() {
        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/v1/reset", "{\"conversationId\":\"conv-camel\"}");

        assertThat(request.extensions())
                .containsEntry(AgentServicePaths.EXTENSION_RESOURCE_ID, "conv-camel");
    }

    @Test
    void blankPropertyKeepsPathExtensionsOnly() {
        AuthorizationRequest request = AuthorizationRequestBuilder.build(blankPropertyAnnotation(),
                new HttpHeaders(), "/v1/reset", new ResetBody("conv-42"));

        assertThat(request.extensions()).isEmpty();
    }

    @Test
    void missingPropertyOnDtoKeepsEmptyExtensions() {
        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/v1/reset", new ResetBody(null));

        assertThat(request.extensions()).isEmpty();
    }

    @Test
    void nonStringGetterReturnTypeKeepsEmptyExtensions() {
        AuthorizationRequest request = AuthorizationRequestBuilder.build(intPropertyAnnotation(),
                new HttpHeaders(), "/v1/reset", new CountBody());

        assertThat(request.extensions()).isEmpty();
    }

    @Test
    void malformedJsonBodyKeepsEmptyExtensions() {
        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/v1/reset", "not-a-json{");

        assertThat(request.extensions()).isEmpty();
    }

    @Test
    void nullBodyArgumentKeepsEmptyExtensions() {
        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/v1/reset", null);

        assertThat(request.extensions()).isEmpty();
    }

    @Test
    void pathExtractedIdWinsOverBodyValue() {
        AuthorizationRequest request = AuthorizationRequestBuilder.build(RESET_ANNOTATION, new HttpHeaders(),
                "/api/sessions/session-path-9/pause", new ResetBody("conv-body-9"));

        assertThat(request.extensions())
                .containsEntry(AgentServicePaths.EXTENSION_RESOURCE_ID, "session-path-9");
    }

    private static AuthorizedResource blankPropertyAnnotation() {
        try {
            return BlankPropertyStub.class.getDeclaredMethod("reset", Object.class)
                    .getAnnotation(AuthorizedResource.class);
        } catch (NoSuchMethodException exception) {
            throw new IllegalStateException("stub method missing", exception);
        }
    }

    private static AuthorizedResource intPropertyAnnotation() {
        try {
            return IntPropertyStub.class.getDeclaredMethod("reset", Object.class)
                    .getAnnotation(AuthorizedResource.class);
        } catch (NoSuchMethodException exception) {
            throw new IllegalStateException("stub method missing", exception);
        }
    }

    /** Mirrors the reset endpoint signature carrying a body DTO. */
    private static final class ResetControllerStub {
        @AuthorizedResource(resource = "session", action = "reset", resourceIdProperty = "conversationId")
        void reset(Object body) {
            // Annotation carrier only.
        }
    }

    private static final class BlankPropertyStub {
        @AuthorizedResource(resource = "session", action = "reset")
        void reset(Object body) {
            // Annotation carrier only.
        }
    }

    private static final class IntPropertyStub {
        @AuthorizedResource(resource = "session", action = "reset", resourceIdProperty = "count")
        void reset(Object body) {
            // Annotation carrier only.
        }
    }

    /** Body DTO mirroring {@code ResetConversationRequest}. */
    private static final class ResetBody {
        private final String conversationId;

        ResetBody(String conversationId) {
            this.conversationId = conversationId;
        }

        public String getConversationId() {
            return conversationId;
        }
    }

    /** Body DTO whose declared property getter does not return String. */
    private static final class CountBody {
        public int getCount() {
            return 7;
        }
    }
}
