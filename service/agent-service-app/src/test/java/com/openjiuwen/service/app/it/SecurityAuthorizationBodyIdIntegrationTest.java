/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.it.support.AgentReadinessTestSupport;
import com.openjiuwen.service.app.it.support.IngressAuthorizationTestSupport;
import com.openjiuwen.service.app.it.support.IngressAuthorizationTestSupport.RecordingFineGrainedAuthorizer;
import com.openjiuwen.service.app.lifecycle.DefaultAgentReadiness;
import com.openjiuwen.service.spec.dto.ResetConversationRequest;
import com.openjiuwen.service.spec.paths.AgentServicePaths;
import com.openjiuwen.service.spec.security.AuthorizationRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Map;

/**
 * TC-AUTHZ body-carried {@code resource.id} integration tests (issue #151):
 * reset/query authorizers must receive the body {@code conversation_id} under
 * the {@code resource.id} extension, on the servlet stack.
 *
 * @since 0.1.6
 */
@SpringBootTest(classes = TestServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@Import(IngressAuthorizationTestSupport.AllowAnnotatedIngressAuthorizerConfig.class)
@TestPropertySource(properties = {
    "openjiuwen.service.security.enabled=true",
    "openjiuwen.service.security.auth.enabled=true"
})
class SecurityAuthorizationBodyIdIntegrationTest {
    private static final String EXTENSION_RESOURCE_ID = AgentServicePaths.EXTENSION_RESOURCE_ID;

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private RecordingFineGrainedAuthorizer recordingAuthorizer;

    @Autowired
    private DefaultAgentReadiness readiness;

    @Autowired
    private ObjectProvider<AgentHandler> agentHandlerProvider;

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void ensureAgentLoaded() {
        AgentReadinessTestSupport.ensureAgentLoaded(readiness, agentHandlerProvider);
    }

    @Test
    void resetConversationV1PassesBodyConversationIdToAuthorizer() throws Exception {
        recordingAuthorizer.clear();

        ResponseEntity<String> response = postJson(AgentServicePaths.RESET_CONVERSATION_V1,
            Map.of("conversation_id", "conv-body-reset"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        List<AuthorizationRequest> requests = recordingAuthorizer.requests();
        assertThat(requests).hasSize(1);
        AuthorizationRequest request = requests.get(0);
        assertThat(request.resource()).isEqualTo("session");
        assertThat(request.action()).isEqualTo("reset");
        assertThat(request.extensions())
                .containsEntry(EXTENSION_RESOURCE_ID, "conv-body-reset");
    }

    @Test
    void resetConversationV1AlsoExposesHandlerArgumentsForAuthorizerParsing() throws Exception {
        recordingAuthorizer.clear();

        ResponseEntity<String> response = postJson(AgentServicePaths.RESET_CONVERSATION_V1,
            Map.of("conversation_id", "conv-args-reset"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        AuthorizationRequest request = recordingAuthorizer.requests().get(0);
        Map<String, Object> handlerArgs = handlerArgsOf(request);
        // The reset handler is (ResetConversationRequest, HttpServletResponse):
        // the DTO argument lands in http.args, the response object is dropped.
        assertThat(handlerArgs).hasSize(1);
        assertThat(handlerArgs.get("0")).isInstanceOf(ResetConversationRequest.class);
        ResetConversationRequest resetBody = (ResetConversationRequest) handlerArgs.get("0");
        assertThat(resetBody.getConversationId()).isEqualTo("conv-args-reset");
    }

    @Test
    void queryV1AlsoExposesRawBodyAndHeadersForAuthorizerParsing() throws Exception {
        recordingAuthorizer.clear();

        HttpHeaders httpHeaders = new HttpHeaders();
        httpHeaders.setContentType(MediaType.APPLICATION_JSON);
        httpHeaders.set("X-User-ID", "u1");
        ResponseEntity<String> response = rest.postForEntity(AgentServicePaths.QUERY_V1, new HttpEntity<>(Map.of(
            "conversation_id", "conv-args-query",
            "messages", List.of(Map.of("role", "user", "content", "hello")),
            "stream", false), httpHeaders), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        AuthorizationRequest request = recordingAuthorizer.requests().get(0);
        Map<String, Object> handlerArgs = handlerArgsOf(request);
        // The query handler is (String rawBody, HttpHeaders, HttpServletRequest,
        // HttpServletResponse): raw body and header map land in http.args,
        // servlet objects are dropped.
        assertThat(handlerArgs).containsKey("0");
        assertThat((String) handlerArgs.get("0")).contains("conv-args-query");
        assertThat(handlerArgs.get("1")).isInstanceOf(Map.class);
        assertThat((Map<Object, Object>) handlerArgs.get("1"))
                .containsEntry("X-User-ID", List.of("u1"));
    }

    @Test
    void legacyResetPathPassesBodyConversationIdToAuthorizer() throws Exception {
        recordingAuthorizer.clear();

        ResponseEntity<String> response = postJson(AgentServicePaths.RESET_CONVERSATION_LEGACY,
            Map.of("conversation_id", "conv-body-reset-legacy"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        List<AuthorizationRequest> requests = recordingAuthorizer.requests();
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).extensions())
                .containsEntry(EXTENSION_RESOURCE_ID, "conv-body-reset-legacy");
    }

    @Test
    void queryV1PassesBodyConversationIdToAuthorizer() throws Exception {
        recordingAuthorizer.clear();

        ResponseEntity<String> response = postJson(AgentServicePaths.QUERY_V1, Map.of(
            "conversation_id", "conv-body-query",
            "messages", List.of(Map.of("role", "user", "content", "hello")),
            "stream", false));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        List<AuthorizationRequest> requests = recordingAuthorizer.requests();
        assertThat(requests).hasSize(1);
        AuthorizationRequest request = requests.get(0);
        assertThat(request.resource()).isEqualTo("query");
        assertThat(request.action()).isEqualTo("execute");
        assertThat(request.extensions())
                .containsEntry(EXTENSION_RESOURCE_ID, "conv-body-query");
    }

    @Test
    void legacyQueryPathPassesBodyConversationIdToAuthorizer() throws Exception {
        recordingAuthorizer.clear();

        ResponseEntity<String> response = postJson(AgentServicePaths.QUERY_LEGACY, Map.of(
            "conversation_id", "conv-body-query-legacy",
            "messages", List.of(Map.of("role", "user", "content", "hello")),
            "stream", false));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        List<AuthorizationRequest> requests = recordingAuthorizer.requests();
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).extensions())
                .containsEntry(EXTENSION_RESOURCE_ID, "conv-body-query-legacy");
    }

    @Test
    void missingConversationIdKeepsExtensionsEmptyInsteadOfFailing() throws Exception {
        recordingAuthorizer.clear();

        // Downstream validation rejects the malformed body, but the
        // authorization decision must still be recorded (subject-level only).
        ResponseEntity<String> response = postJson(AgentServicePaths.RESET_CONVERSATION_V1,
            Map.of("unrelated", "field"));

        List<AuthorizationRequest> requests = recordingAuthorizer.requests();
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).extensions()).doesNotContainKey(EXTENSION_RESOURCE_ID);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    private ResponseEntity<String> postJson(String path, Map<String, Object> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.postForEntity(path, new HttpEntity<>(body, headers), String.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> handlerArgsOf(AuthorizationRequest request) {
        return (Map<String, Object>) request.extensions().get(AgentServicePaths.EXTENSION_HANDLER_ARGS);
    }
}
