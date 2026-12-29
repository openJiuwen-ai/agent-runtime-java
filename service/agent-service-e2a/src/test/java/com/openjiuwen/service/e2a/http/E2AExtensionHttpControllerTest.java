/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.FamilyHandler;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AEnvelope;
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
import java.util.List;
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
        "/mcp/actions/save-credentials, mcp.save_credentials", "/mcp/actions/install, mcp.install",
        "/mcp/actions/import-local, mcp.import_local", "/mcp/actions/wait-auth, mcp.wait_auth",
        "/mcp/actions/sources-providers, mcp.sources.providers",
        "/skills/clawhub/actions/download, skills.clawhub.download",
        "/skills/skillnet/install, skills.skillnet.install",
        "/skills/teamskillshub/install, skills.teamskillshub.install",
        "/skills/online-search, skills.online_search.search", "/skills/sources/install, skills.source.install",
        "/skills/actions/update, skills.update"})
    void post_path_reachesItsMethodWithTheBody(String path, String method) throws Exception {
        Map<String, Object> answer = call(json(post(PREFIX + path), "{\"enabled\":false}"));

        assertThat(answer).containsEntry("ok", true);
        assertThat(handler.last().request().method()).isEqualTo(method);
        assertThat(handler.last().request().params()).containsEntry("enabled", false);
    }

    @Test
    void put_clawHubToken_reachesItsMethodWithTheBody() throws Exception {
        call(json(put(PREFIX + "/skills/clawhub/token"), "{\"token\":\"t1\"}"));

        assertThat(handler.last().request().method()).isEqualTo("skills.clawhub.set_token");
        assertThat(handler.last().request().params()).containsOnly(Map.entry("token", "t1"));
    }

    @ParameterizedTest
    @CsvSource({"/skills/clawhub/token, skills.clawhub.get_token", "/skills/clawhub/search, skills.clawhub.search",
        "/skills/skillnet/search, skills.skillnet.search",
        "/skills/skillnet/install-status, skills.skillnet.install_status",
        "/skills/teamskillshub/info, skills.teamskillshub.info",
        "/skills/teamskillshub/search, skills.teamskillshub.search", "/skills/sources, skills.source.providers",
        "/skills/sources/search, skills.source.search", "/skills/updates, skills.updates.check"})
    void get_marketPath_reachesItsMethodWithTheQuery(String path, String method) throws Exception {
        call(get(PREFIX + path).param("session_id", "s1").param("q", "42"));

        assertThat(handler.last().request().method()).isEqualTo(method);
        // A search for a number stays a text: only parameters that are numbers over WebSocket are converted.
        assertThat(handler.last().request().params()).containsOnly(Map.entry("session_id", "s1"),
                Map.entry("q", "42"));
    }

    @ParameterizedTest
    @CsvSource({"true, true", "True, true", "1, true", "false, false", "FALSE, false", "0, false"})
    void get_marketBooleanQuery_matchesWebSocketParams(String text, boolean isExpected) throws Exception {
        Map<String, Object> params = Map.of("q", "pdf", "cache_mode", "prefer_cache", "refresh", isExpected, "desc",
                isExpected);
        E2AEnvelope envelope = new E2AEnvelope(null, "r1", null, "web", "u1", "skills.teamskillshub.search", params,
                false, null, null, null, null);

        call(get(PREFIX + "/skills/teamskillshub/search").param("q", "pdf").param("cache_mode", "prefer_cache")
                .param("refresh", text).param("desc", text));

        assertThat(handler.last().request().params()).isEqualTo(E2ARequestContext.fromEnvelope(envelope).params());
    }

    @Test
    void get_marketBooleanQueryThatIsNoBoolean_isLeftToTheHandler() throws Exception {
        call(get(PREFIX + "/skills/teamskillshub/search").param("refresh", "maybe"));

        assertThat(handler.last().request().params()).containsOnly(Map.entry("refresh", "maybe"));
    }

    @Test
    void get_marketQuery_restoresNumbersObjectsAndLists() throws Exception {
        call(get(PREFIX + "/skills/sources/search").param("page", "2").param("page_size", "50")
                .param("threshold", "0.5").param("filter", "{\"tag\":[\"a\"]}").param("source_ids", "[\"s1\",\"s2\"]"));

        assertThat(handler.last().request().params()).containsOnly(Map.entry("page", 2), Map.entry("page_size", 50),
                Map.entry("threshold", 0.5), Map.entry("filter", Map.of("tag", List.of("a"))),
                Map.entry("source_ids", List.of("s1", "s2")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ten", "10 abc", "1,2", "True", "{\"a\":"})
    void get_marketQueryThatIsNotJson_isLeftToTheHandler(String value) throws Exception {
        call(get(PREFIX + "/skills/sources/search").param("page", value));

        assertThat(handler.last().request().params()).containsOnly(Map.entry("page", value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/skills/retrieval/status", "/skills/evolution/archives", "/sessions/s1/commands/mcp"})
    void path_ofAFunctionThatDoesNotExist_answersNotFound(String path) throws Exception {
        MockHttpServletResponse response = perform(handler, null, get(PREFIX + path));

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(handler.calls).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"installed", "marketplace", "evolution"})
    void get_fixedPathOfAnotherMethod_isNotReadAsASkillName(String segment) throws Exception {
        MockHttpServletResponse response = perform(handler, null, get(PREFIX + "/skills/" + segment));

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).contains("\"code\":\"METHOD_NOT_FOUND\"");
        assertThat(handler.calls).isEmpty();
    }

    @Test
    void post_unknownMcpAction_answersMethodNotFound() throws Exception {
        Map<String, Object> answer = call(json(post(PREFIX + "/mcp/actions/server-list"), "{}"));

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
