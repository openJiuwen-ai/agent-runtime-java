/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.query;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.dto.QueryRequest;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.util.List;
import java.util.Map;

/**
 * Tests for the required-field validation of the query ingress (issue #157:
 * a JSON object body without {@code message} or {@code messages} must fail
 * as 400 instead of reaching agent execution as 500).
 *
 * @since 0.1.6
 */
class QueryIngressSupportValidationTest {
    @Test
    void missingMessageAndMessagesReturnsBadRequest() {
        QueryRequest request = new QueryRequest();
        request.setConversationId("c-1");

        QueryIngressSupport.ValidationResult result =
                QueryIngressSupport.validateAndBuild(request, new HttpHeaders());

        assertThat(result.isValid()).isFalse();
        assertThat(result.errorStatus()).isEqualTo(400);
        assertThat(result.errorBody())
                .containsEntry("type", "error")
                .containsEntry("error", "message or messages is required");
    }

    @Test
    void emptyMessagesReturnsBadRequest() {
        QueryRequest request = new QueryRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of());

        QueryIngressSupport.ValidationResult result =
                QueryIngressSupport.validateAndBuild(request, new HttpHeaders());

        assertThat(result.isValid()).isFalse();
        assertThat(result.errorStatus()).isEqualTo(400);
        assertThat(result.errorBody())
                .containsEntry("error", "message or messages is required");
    }

    @Test
    void messageShorthandAlonePassesValidation() {
        QueryRequest request = new QueryRequest();
        request.setConversationId("c-1");
        request.setMessage("hi");

        QueryIngressSupport.ValidationResult result =
                QueryIngressSupport.validateAndBuild(request, new HttpHeaders());

        assertThat(result.isValid()).isTrue();
        assertThat(result.serveRequest().getMessages()).hasSize(1);
    }

    @Test
    void messagesPresentPassesValidation() {
        QueryRequest request = new QueryRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "hi")));

        QueryIngressSupport.ValidationResult result =
                QueryIngressSupport.validateAndBuild(request, new HttpHeaders());

        assertThat(result.isValid()).isTrue();
    }
}
