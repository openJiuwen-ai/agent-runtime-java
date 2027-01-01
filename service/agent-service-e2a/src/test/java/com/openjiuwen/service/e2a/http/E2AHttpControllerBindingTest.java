/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Drives the HTTP controller through Spring MVC, so the {@code X-*} headers are bound the way the gateway sends
 * them and the SSE frames are read the way a client reads them.
 *
 * <p>The handler is a recorder: the test asserts on the context the dispatcher handed it and on the frames
 * the controller wrote, which is the contract the gateway's {@code runtime} client depends on.
 */
class E2AHttpControllerBindingTest {
    private static final String PREFIX = "/api/v1";

    @Test
    void identityHeadersReachTheHandler() throws Exception {
        RecordingHandler recorder = new RecordingHandler();
        MockMvc mvc = mvc(recorder);

        mvc.perform(post(PREFIX + "/sessions").header("X-User-Id", "alice").header("X-Request-Id", "req-42")
                .header("X-Channel-Id", "wecom").contentType("application/json")
                .content("{\"create_token\":\"t1\"}")).andReturn();

        E2ARequestContext seen = recorder.context.get();
        assertThat(seen).isNotNull();
        assertThat(seen.userId()).isEqualTo("alice");
        assertThat(seen.requestId()).isEqualTo("req-42");
        assertThat(seen.channel()).isEqualTo("wecom");
        assertThat(seen.method()).isEqualTo("session.create");
    }

    @Test
    void enterpriseHeadersReachTheMetadataUnderThePythonNames() throws Exception {
        RecordingHandler recorder = new RecordingHandler();
        MockMvc mvc = enterpriseMvc(recorder);

        mvc.perform(post(PREFIX + "/sessions").header("X-User-Id", "alice").header("X-Group-Id", "org-1")
                .header("X-Bot-Id", "bot-1").header("X-Gateway-Id", "gw-1").header("X-Service-Id", "svc-1")
                .header("X-Agent-Id", "agent-hash").header("X-Workspace-Key", "ws-key")
                .header("X-Agent-Identity-Id", "identity-1").header("X-Agent-Template-Id", "tpl-1")
                .header("X-Jiuwenswarm-Expert-Packages", "[{\"id\":\"pkg-1\"}]")
                .contentType("application/json").content("{\"create_token\":\"t1\"}")).andReturn();

        Map<String, Object> metadata = recorder.context.get().metadata();
        assertThat(metadata.get("routing")).isEqualTo(Map.of("group_id", "org-1", "bot_id", "bot-1", "gateway_id",
                "gw-1"));
        assertThat(metadata.get("service_id")).isEqualTo("svc-1");
        assertThat(metadata.get("agent_id")).isEqualTo("agent-hash");
        assertThat(metadata.get("workspace_key")).isEqualTo("ws-key");
        assertThat(metadata.get("agent_identity")).isEqualTo(Map.of("agent_id", "identity-1", "agent_template_id",
                "tpl-1"));
        assertThat(metadata.get("expert_packages")).isEqualTo("[{\"id\":\"pkg-1\"}]");
    }

    @Test
    void aRequestWithoutEnterpriseHeadersCarriesNoEnterpriseMetadata() throws Exception {
        RecordingHandler recorder = new RecordingHandler();
        MockMvc mvc = enterpriseMvc(recorder);

        mvc.perform(post(PREFIX + "/sessions").header("X-User-Id", "alice").contentType("application/json")
                .content("{\"create_token\":\"t1\"}")).andReturn();

        Map<String, Object> metadata = recorder.context.get().metadata();
        assertThat(metadata).doesNotContainKeys("routing", "service_id", "agent_id", "workspace_key",
                "agent_identity", "targets", "cron", "expert_packages");
    }

    @Test
    void theAnswerEchoesTheRequestIdHeader() throws Exception {
        MockMvc mvc = mvc(new RecordingHandler());

        MvcResult result = mvc.perform(post(PREFIX + "/sessions").header("X-Request-Id", "req-7")
                .contentType("application/json").content("{\"create_token\":\"t1\"}")).andReturn();

        assertThat(result.getResponse().getContentAsString()).contains("\"request_id\":\"req-7\"");
    }

    @Test
    void missingIdentityHeadersFallBackToAnonymousAndAGeneratedId() throws Exception {
        RecordingHandler recorder = new RecordingHandler();
        MockMvc mvc = mvc(recorder);

        mvc.perform(get(PREFIX + "/sessions")).andReturn();

        E2ARequestContext seen = recorder.context.get();
        assertThat(seen.userId()).isEqualTo(E2ARequestContext.ANONYMOUS_USER);
        assertThat(seen.requestId()).isNotBlank();
        assertThat(seen.channel()).isEqualTo("web");
        assertThat(seen.tenantIdentity()).isNull();
    }

    @Test
    void pushStreamAnswersATextEventStream() throws Exception {
        MockMvc mvc = mvc(new RecordingHandler());

        MvcResult started = mvc.perform(get(PREFIX + "/events/stream")).andReturn();

        // The push connection never completes by design, so only the handshake is asserted here; the exact
        // shape of the first frame (one "data:" prefix, written by SseEmitter) is covered by HttpFramesTest
        // and by the HTTP probe against the packaged server.
        assertThat(started.getResponse().getContentType()).startsWith("text/event-stream");
        assertThat(started.getRequest().isAsyncStarted()).isTrue();
    }

    @Test
    void aggregatedChatWaitsForFramesDeliveredAfterDispatchReturns() throws Exception {
        // The dispatcher forwards chat frames through the sender executor; a slow executor delivers them
        // after dispatch() has returned, which is exactly the case the aggregated answer must wait for.
        Executor slow = command -> new Thread(() -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            command.run();
        }, "slow-sender").start();
        RecordingHandler handler = new RecordingHandler() {
            @Override
            public void chat(E2ARequestContext request, ResponseChannel channel) {
                context.set(request);
                channel.send(com.openjiuwen.service.e2a.wire.E2AResponse.error(request.requestId(),
                        com.openjiuwen.service.e2a.wire.E2AConstants.CODE_SESSION_NOT_FOUND, "Session not found",
                        request.channel(), 0, false));
                channel.close();
            }
        };
        E2ADispatcher dispatcher = new E2ADispatcher(handler, slow);
        E2AHttpController controller = new E2AHttpController(dispatcher, Executors.newSingleThreadScheduledExecutor());
        MockMvc mvc = standaloneSetup(controller).build();

        MvcResult result = mvc.perform(post(PREFIX + "/chat/completions").contentType("application/json")
                .header("X-Request-Id", "agg-wait")
                .content("{\"session_id\":\"missing\",\"query\":\"hi\"}")).andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).contains("\"request_id\":\"agg-wait\"").contains("SESSION_NOT_FOUND")
                .doesNotContain("no answer");
    }

    @Test
    void streamedChatReturnsEmitterBeforeDispatchFinishes() throws Exception {
        // The emitter must reach Spring MVC while the agent is still running, otherwise every stream frame is
        // buffered in the emitter until the whole multi-round execution finishes.
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RecordingHandler handler = new RecordingHandler() {
            @Override
            public void chat(E2ARequestContext request, ResponseChannel channel) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                channel.close();
            }
        };
        ExecutorService dispatchExecutor = Executors.newSingleThreadExecutor();
        try {
            E2ADispatcher dispatcher = new E2ADispatcher(handler, Runnable::run);
            E2AHttpController controller = new E2AHttpController(dispatcher,
                    Executors.newSingleThreadScheduledExecutor(), dispatchExecutor);
            MockMvc mvc = standaloneSetup(controller).build();
            AtomicReference<MvcResult> result = new AtomicReference<>();
            AtomicReference<Exception> failure = new AtomicReference<>();
            Thread caller = new Thread(() -> {
                try {
                    result.set(mvc.perform(post(PREFIX + "/chat/completions")
                            .header("Accept", "text/event-stream")
                            .header("X-Request-Id", "stream-async")
                            .contentType("application/json")
                            .content("{\"session_id\":\"s1\",\"query\":\"hi\"}")).andReturn());
                } catch (Exception error) {
                    failure.set(error);
                }
            }, "sse-caller");
            caller.start();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            caller.join(1500);
            assertThat(caller.isAlive()).as("controller must return the emitter while dispatch is still running")
                    .isFalse();
            assertThat(failure.get()).isNull();
            assertThat(result.get().getRequest().isAsyncStarted()).isTrue();
            // The dispatch body is still blocked on release, proving the servlet thread did not wait for it.
            assertThat(release.getCount()).isEqualTo(1);
        } finally {
            release.countDown();
            dispatchExecutor.shutdownNow();
        }
    }

    @Test
    void streamedHistoryRestoresSessionMessages() throws Exception {
        // The gateway restores browser sessions through /sessions/{id}/history/stream, not /history.
        RecordingHandler handler = new RecordingHandler() {
            @Override
            public void history(E2ARequestContext request, ResponseChannel channel) {
                context.set(request);
                channel.send(E2AResponse.chunk(request.requestId(),
                        Map.of("event_type", "history.message", "message", Map.of("content", "hello")),
                        request.channel(), 0));
                channel.close();
            }
        };
        MockMvc mvc = mvc(handler);

        MvcResult result = mvc.perform(get(PREFIX + "/sessions/s1/history/stream")
                .param("limit", "50")
                .header("X-Request-Id", "history-stream")
                .header("X-User-Id", "user1")).andReturn();

        assertThat(handler.context.get().method()).isEqualTo("history.get");
        assertThat(handler.context.get().isStream()).isTrue();
        assertThat(handler.context.get().params()).containsEntry("limit", 50);
        assertThat(result.getResponse().getContentAsString()).contains("history.message").contains("hello");
    }

    @Test
    void literalProjectPathsBindBeforeTheIdPatterns() throws Exception {
        // The two literal paths must not be read as {project_id}; Spring MVC prefers the literal pattern.
        RecordingHandler recorder = new RecordingHandler();
        MockMvc mvc = mvc(recorder);

        mvc.perform(get(PREFIX + "/projects/pinned-sessions")).andExpect(status().isOk());
        mvc.perform(post(PREFIX + "/projects/actions/restore").contentType("application/json")
                .content("{\"project_id\":\"p1\"}")).andExpect(status().isOk());

        assertThat(recorder.context.get().method()).isEqualTo("project.restore");
        assertThat(recorder.context.get().params()).containsEntry("project_id", "p1");
    }

    @Test
    void projectPathsCarryThePathVariableInTheParams() throws Exception {
        RecordingHandler recorder = new RecordingHandler();
        MockMvc mvc = mvc(recorder);

        mvc.perform(get(PREFIX + "/projects/p1")).andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("project.info");
        assertThat(recorder.context.get().params()).containsEntry("project_id", "p1");

        mvc.perform(get(PREFIX + "/projects/p1/sessions")).andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("project.get_sessions");
        assertThat(recorder.context.get().params()).containsEntry("project_id", "p1");

        mvc.perform(get(PREFIX + "/projects/p1/cron-sessions").param("cron_id", "job-1")
                .param("limit", "10").param("offset", "0")).andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("project.get_cron_sessions");
        assertThat(recorder.context.get().params()).containsEntry("project_id", "p1")
                .containsEntry("cron_id", "job-1").containsEntry("limit", "10").containsEntry("offset", "0");

        mvc.perform(post(PREFIX + "/projects/actions/resolve-cron-binding").contentType("application/json")
                .content("{\"work_mode\":\"work\"}")).andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("project.cron.resolve_binding");
        assertThat(recorder.context.get().params()).containsEntry("work_mode", "work");

        mvc.perform(delete(PREFIX + "/cron/job-1/sessions")).andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("cron.sessions.delete");
        assertThat(recorder.context.get().params()).containsEntry("cron_id", "job-1");

        mvc.perform(patch(PREFIX + "/projects/p1").contentType("application/json").content("{\"name\":\"n\"}"))
                .andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("project.rename");
        assertThat(recorder.context.get().params()).containsEntry("project_id", "p1").containsEntry("name", "n");

        mvc.perform(post(PREFIX + "/projects/p1/actions/pin").contentType("application/json")
                .content("{\"pinned\":true}")).andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("project.pin");
        assertThat(recorder.context.get().params()).containsEntry("project_id", "p1").containsEntry("pinned", true);

        mvc.perform(delete(PREFIX + "/projects/p1")).andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("project.remove");
        assertThat(recorder.context.get().params()).containsEntry("project_id", "p1");
    }

    @Test
    void projectListAndCreateReadTheRequestBody() throws Exception {
        RecordingHandler recorder = new RecordingHandler();
        MockMvc mvc = mvc(recorder);

        // GET /projects carries filters in the body when the gateway sends one; with no body the params are
        // empty and the handler applies its own defaults.
        mvc.perform(get(PREFIX + "/projects")).andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("project.list");
        assertThat(recorder.context.get().params()).isEmpty();

        mvc.perform(get(PREFIX + "/projects").contentType("application/json").content("{\"filter\":\"pinned\"}"))
                .andExpect(status().isOk());
        assertThat(recorder.context.get().params()).containsEntry("filter", "pinned");

        // A bodyless POST is a valid empty request, the project RPCs validate the params themselves.
        mvc.perform(post(PREFIX + "/projects")).andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("project.create");
        assertThat(recorder.context.get().params()).isEmpty();
    }

    @Test
    void configAndLocalePathsAnswerNotFound() throws Exception {
        // The five configuration RPCs have no HTTP path; the gateway answers them itself in the enterprise
        // edition, and a direct request finds no endpoint.
        MockMvc mvc = mvc(new RecordingHandler());

        for (String path : new String[]{"/config", "/locale", "/models"}) {
            mvc.perform(get(PREFIX + path)).andExpect(status().isNotFound());
        }
    }

    @Test
    void interruptIsBoundToTheGatewayContractPath() throws Exception {
        // The gateway south-bound route table maps chat.interrupt to POST /chat/{session_id}/actions/interrupt
        // (agent-gateway rest_map.py and the phase-one protocol design §5.9). An earlier revision mapped this
        // controller under /sessions/{session_id}/actions/interrupt instead, which the enterprise edition
        // answered with 404; both directions are asserted here so the two paths cannot drift apart again.
        RecordingHandler recorder = new RecordingHandler();
        MockMvc mvc = mvc(recorder);

        mvc.perform(post(PREFIX + "/chat/s-1/actions/interrupt")).andExpect(status().isOk());

        assertThat(recorder.context.get().method()).isEqualTo("chat.interrupt");
        assertThat(recorder.context.get().sessionId()).isEqualTo("s-1");

        mvc.perform(post(PREFIX + "/sessions/s-1/actions/interrupt")).andExpect(status().isNotFound());
    }

    @Test
    void workspacePathsBindTheirQueryParameters() throws Exception {
        RecordingHandler recorder = new RecordingHandler();
        MockMvc mvc = enterpriseMvc(recorder);

        mvc.perform(get(PREFIX + "/workspace/tree").param("relative_path", "agent/workspace/uploads"))
                .andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("workspace.tree");
        assertThat(recorder.context.get().params()).containsEntry("relative_path", "agent/workspace/uploads");

        mvc.perform(get(PREFIX + "/workspace/usage").param("force_refresh", "1")).andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("workspace.usage");
        assertThat(recorder.context.get().params()).containsEntry("force_refresh", "1");

        mvc.perform(get(PREFIX + "/workspace/preview").param("relative_path", "agent/workspace/uploads/a.txt")
                .param("max_bytes", "1024")).andExpect(status().isOk());
        assertThat(recorder.context.get().params()).containsEntry("relative_path", "agent/workspace/uploads/a.txt")
                .containsEntry("max_bytes", "1024");

        mvc.perform(get(PREFIX + "/workspace/download").param("relative_path", "agent/workspace/uploads/a.txt"))
                .andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("workspace.download");

        mvc.perform(delete(PREFIX + "/workspace/entries").contentType("application/json")
                .content("{\"relative_paths\":[\"agent/workspace/uploads/a.txt\"]}")).andExpect(status().isOk());
        assertThat(recorder.context.get().method()).isEqualTo("workspace.entries.delete");
        assertThat(recorder.context.get().params()).containsEntry("relative_paths",
                List.of("agent/workspace/uploads/a.txt"));
    }

    private static MockMvc mvc(RecordingHandler handler) {
        Executor executor = Executors.newSingleThreadExecutor();
        E2ADispatcher dispatcher = new E2ADispatcher(handler, r -> executor.execute(r));
        E2AHttpController controller = new E2AHttpController(dispatcher,
                Executors.newSingleThreadScheduledExecutor());
        return standaloneSetup(controller).build();
    }

    /**
     * Builds the controller behind a {@link org.springframework.web.filter.RequestContextFilter}, so the servlet
     *        request is visible to the controller the way the {@code DispatcherServlet} makes it in production and the
     *        enterprise headers are collected.
     *
     * @param handler the handler that answers the requests of the test
     * @return the MockMvc that serves the controller behind the filter
     */
    private static MockMvc enterpriseMvc(RecordingHandler handler) {
        Executor executor = Executors.newSingleThreadExecutor();
        E2ADispatcher dispatcher = new E2ADispatcher(handler, r -> executor.execute(r));
        E2AHttpController controller = new E2AHttpController(dispatcher,
                Executors.newSingleThreadScheduledExecutor());
        return standaloneSetup(controller).addFilters(new org.springframework.web.filter.RequestContextFilter())
                .build();
    }

    /**
     * Answers every unary request with its own identity, so the answer can be traced back.
     */
    private static class RecordingHandler implements E2ARequestHandler {
        final AtomicReference<E2ARequestContext> context = new AtomicReference<>();

        @Override
        public HandlerResult createSession(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult listSessions(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult getSession(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult renameSession(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult deleteSession(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public void history(E2ARequestContext request, ResponseChannel channel) {
            record(request);
            channel.close();
        }

        @Override
        public HandlerResult interrupt(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public void chat(E2ARequestContext request, ResponseChannel channel) {
            record(request);
            channel.close();
        }

        @Override
        public HandlerResult getConfig(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult getLocale(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult listModels(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult validateModel(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult replaceModels(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult listProjects(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult getProject(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult listProjectSessions(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult listProjectCronSessions(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult listPinnedSessions(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult createProject(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult renameProject(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult pinProject(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult removeProject(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult restoreProject(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult resolveCronProjectBinding(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult deleteCronSessions(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult workspaceTree(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult workspaceUsage(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult workspacePreview(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult deleteWorkspaceEntries(E2ARequestContext request) {
            return record(request);
        }

        @Override
        public HandlerResult downloadWorkspaceEntry(E2ARequestContext request) {
            return record(request);
        }

        private HandlerResult record(E2ARequestContext request) {
            context.set(request);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("user_id", request.userId());
            result.put("channel_id", request.channel());
            return HandlerResult.ok(result);
        }
    }
}
