/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.FamilyHandler;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Drives the skill and MCP paths through Spring MVC the way the gateway calls them.
 *
 * @since 2026-12-23
 */
class E2AExtensionHttpControllerTest {

    private static final String PREFIX = "/api/v1";

    private final FamilyHandler handler = new FamilyHandler();

    @ParameterizedTest
    @CsvSource({"/skills/demo, skills.get", "/skills/demo/files, skills.files.list",
        "/skills/demo/files/content, skills.files.get", "/skills/demo/versions, skills.versions.list"})
    void get_skillPath_mergesTheNameAndTheQuery(String path, String method) throws Exception {
        call(get(PREFIX + path).param("session_id", "s1").param("path", "true").param("name", "forged"));

        E2ARequestContext seen = handler.last().request();
        assertThat(seen.method()).isEqualTo(method);
        assertThat(seen.sessionId()).isEqualTo("s1");
        assertThat(seen.params()).containsOnly(Map.entry("session_id", "s1"), Map.entry("path", "true"),
                Map.entry("name", "demo"));
    }

    @Test
    void get_skillWithEncodedName_decodesIt() throws Exception {
        call(get(URI.create(PREFIX + "/skills/%E6%8A%A5%E5%91%8A%20v1.2")));

        assertThat(handler.last().request().params()).containsEntry("name", "\u62a5\u544a v1.2");
    }

    @ParameterizedTest
    @CsvSource({"True, true", "true, true", "FALSE, false", "1, true", "0, false"})
    void listSkills_booleanQuery_isParsedWithoutRegardToCase(String text, boolean isExpected) throws Exception {
        call(get(PREFIX + "/skills").param("with_installed", text).param("refresh_marketplaces", text));

        E2ARequestContext seen = handler.last().request();
        assertThat(seen.method()).isEqualTo("skills.list");
        assertThat(seen.params()).containsOnly(Map.entry("with_installed", isExpected),
                Map.entry("refresh_marketplaces", isExpected));
    }

    @Test
    void listSkills_unreadableBoolean_isLeftToTheHandler() throws Exception {
        call(get(PREFIX + "/skills").param("with_installed", "maybe"));

        assertThat(handler.last().request().params()).containsOnly(Map.entry("with_installed", "maybe"));
    }

    @Test
    void uninstall_deleteWithJsonBody_mergesTheNameIntoIt() throws Exception {
        call(json(delete(PREFIX + "/skills/demo"), "{\"session_id\":\"s1\",\"origin\":\"local\"}"));

        E2ARequestContext seen = handler.last().request();
        assertThat(seen.method()).isEqualTo("skills.uninstall");
        assertThat(seen.params()).containsOnly(Map.entry("name", "demo"), Map.entry("origin", "local"),
                Map.entry("session_id", "s1"));
    }

    @Test
    void uninstall_withoutBody_isAccepted() throws Exception {
        call(delete(PREFIX + "/skills/demo"));

        assertThat(handler.last().request().params()).containsOnly(Map.entry("name", "demo"));
    }

    @ParameterizedTest
    @CsvSource({"/skills/demo/actions/toggle, skills.toggle", "/skills/actions/import-upload, skills.import_upload",
        "/skills/import-local, skills.import_local", "/mcp/actions/list, mcp.list", "/mcp/actions/show, mcp.show",
        "/mcp/actions/register-custom, mcp.register_custom", "/mcp/actions/connect, mcp.connect",
        "/mcp/actions/cancel-connect, mcp.cancel_connect", "/mcp/actions/disconnect, mcp.disconnect",
        "/mcp/actions/delete-custom, mcp.delete_custom", "/mcp/actions/uninstall, mcp.uninstall",
        "/mcp/actions/save-credentials, mcp.save_credentials"})
    void post_path_reachesItsMethodWithTheBody(String path, String method) throws Exception {
        Map<String, Object> answer = call(json(post(PREFIX + path), "{\"enabled\":false}"));

        assertThat(answer).containsEntry("ok", true);
        assertThat(handler.last().request().method()).isEqualTo(method);
        assertThat(handler.last().request().params()).containsEntry("enabled", false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"installed", "marketplace", "evolution", "sources", "updates"})
    void get_fixedPathOfAnotherMethod_isNotReadAsASkillName(String segment) throws Exception {
        MockHttpServletResponse response = perform(handler, null, get(PREFIX + "/skills/" + segment));

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).contains("\"code\":\"METHOD_NOT_FOUND\"");
        assertThat(handler.calls).isEmpty();
    }

    @Test
    void post_unknownMcpAction_answersMethodNotFound() throws Exception {
        Map<String, Object> answer = call(json(post(PREFIX + "/mcp/actions/wait-auth"), "{}"));

        assertThat(error(answer)).containsEntry("code", E2AConstants.CODE_METHOD_NOT_FOUND);
        assertThat(handler.calls).isEmpty();
    }

    @Test
    void call_identityHeaders_reachTheHandler() throws Exception {
        Map<String, Object> answer = call(json(post(PREFIX + "/mcp/actions/list"), "{}").header("X-User-Id", "alice")
                .header("X-Request-Id", "req-1").header("X-Group-Id", "g1").header("X-Bot-Id", "b1")
                .header("X-Channel-Id", "wecom"));

        E2ARequestContext seen = handler.last().request();
        assertThat(answer).containsEntry("request_id", "req-1");
        assertThat(seen.userId()).isEqualTo("alice");
        assertThat(seen.channel()).isEqualTo("wecom");
        assertThat(seen.tenantIdentity()).isEqualTo(new E2ARequestContext.TenantIdentity("g1", "b1", "alice"));
    }

    @Test
    void call_withoutIdentityHeaders_isAnonymousWithAnEmptyIdentity() throws Exception {
        call(get(PREFIX + "/skills"));

        E2ARequestContext seen = handler.last().request();
        assertThat(seen.userId()).isEqualTo(E2ARequestContext.ANONYMOUS_USER);
        assertThat(seen.requestId()).isNotBlank();
        assertThat(seen.tenantIdentity()).isEqualTo(new E2ARequestContext.TenantIdentity(null, null, null));
    }

    @Test
    void call_unreadableBody_answersWithoutQuotingIt() throws Exception {
        MockHttpServletResponse response = perform(handler, null,
                json(post(PREFIX + "/mcp/actions/save-credentials"), "{\"token\": secretvalue}"));

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains(E2AConstants.CODE_INVALID_JSON)
                .doesNotContain("secretvalue");
    }

    @Test
    void slowCall_answeredOnAnotherThread_isWaitedFor() throws Exception {
        CountDownLatch dispatched = new CountDownLatch(1);
        FamilyHandler slow = new FamilyHandler(request -> {
            await(dispatched);
            return HandlerResult.ok(Map.of("connected", true));
        });
        // The call can only finish after execute() has returned to the dispatcher.
        Executor executor = task -> {
            new Thread(task, "slow-call").start();
            dispatched.countDown();
        };

        Map<String, Object> answer = E2AJson.readMap(perform(slow, executor,
                json(post(PREFIX + "/mcp/actions/connect"), "{}")).getContentAsString());

        assertThat(answer).containsEntry("ok", true).containsEntry("data", Map.of("connected", true));
        assertThat(slow.last().thread()).isEqualTo("slow-call");
    }

    @Test
    void slowCall_notAnsweredInTime_answersAFailureWithStatus200() throws Exception {
        // An executor that never runs the task stands for a call that outlasts the wait.
        E2ADispatcher dispatcher = new E2ADispatcher(handler, null, task -> { });
        MockMvc mvc = standaloneSetup(new E2AExtensionHttpController(dispatcher, Duration.ofMillis(20))).build();

        MockHttpServletResponse response = mvc.perform(json(post(PREFIX + "/mcp/actions/connect"), "{}")
                .header("X-Request-Id", "req-slow")).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(200);
        Map<String, Object> answer = E2AJson.readMap(response.getContentAsString());
        assertThat(answer).containsEntry("ok", false).containsEntry("request_id", "req-slow");
        assertThat(error(answer)).containsEntry("code", E2AConstants.CODE_REQUEST_TIMEOUT);
    }

    @Test
    void slowCall_executorFull_answersServerBusyWithStatus200() throws Exception {
        MockHttpServletResponse response = perform(handler, task -> {
            throw new RejectedExecutionException("full");
        }, json(post(PREFIX + "/skills/import-local"), "{}"));

        // 429 or 503 would make the gateway send the import to another pod.
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(error(E2AJson.readMap(response.getContentAsString()))).containsEntry("code",
                E2AConstants.CODE_SERVER_BUSY);
    }

    private Map<String, Object> call(MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = perform(handler, null, request);
        assertThat(response.getStatus()).isEqualTo(200);
        return E2AJson.readMap(response.getContentAsString());
    }

    private static MockHttpServletResponse perform(FamilyHandler handler, Executor slowExecutor,
            MockHttpServletRequestBuilder request) throws Exception {
        MockMvc mvc = standaloneSetup(new E2AExtensionHttpController(new E2ADispatcher(handler, null, slowExecutor)))
                .setControllerAdvice(new E2AHttpUnknownPathAdvice()).build();
        return mvc.perform(request).andReturn().getResponse();
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return request.contentType("application/json").content(body);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(Map<String, Object> answer) {
        assertThat(answer).containsEntry("ok", false);
        return (Map<String, Object>) answer.get("error");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
