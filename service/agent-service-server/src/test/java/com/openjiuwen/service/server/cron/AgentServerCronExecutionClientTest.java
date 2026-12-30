/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.cron;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.runtime.cron.CronExecutionException;
import com.openjiuwen.runtime.cron.CronExecutionRequest;
import com.openjiuwen.runtime.cron.CronExecutionResult;
import com.openjiuwen.runtime.cron.CronExecutionSession;
import com.openjiuwen.runtime.cron.CronPushMessage;
import com.openjiuwen.runtime.cron.CronTenantIdentity;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.ingress.E2AServerPush;
import com.openjiuwen.service.e2a.wire.E2AJson;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Tests for {@link AgentServerCronExecutionClient} and
 * {@link AgentServerCronPushDispatcher} against the real dispatcher and a
 * recording handler. The job name of a request tells the handler how to answer.
 *
 * @since 2026-12-23
 */
class AgentServerCronExecutionClientTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final CronTenantIdentity OWNER = new CronTenantIdentity("", "", "");

    private RecordingHandler handler;
    private E2AServerPush serverPush;
    private List<String> pushedFrames;
    private AgentServerCronExecutionClient client;

    @BeforeEach
    void setUp() {
        handler = new RecordingHandler();
        serverPush = new E2AServerPush();
        pushedFrames = new CopyOnWriteArrayList<>();
        serverPush.register("gateway", pushedFrames::add);
        client = new AgentServerCronExecutionClient(new E2ADispatcher(handler, null), serverPush);
    }

    @AfterEach
    void tearDown() {
        handler.releaseGate();
        client.close();
    }

    @Test
    void openSession_createsTheExecutionSessionLikeThePythonScheduler() {
        CronExecutionSession session = client.openSession(request("final", false, 60));

        assertThat(session.sessionId()).isEqualTo("web-cron-1");
        assertThat(handler.methods).containsExactly("session.create");
        E2ARequestContext create = handler.requests.get(0);
        assertThat(create.params()).containsEntry("create_token", "cron:job-1:1767225600")
                .containsEntry("cron_id", "job-1").containsEntry("user_id", "")
                .containsEntry("work_mode", "work").containsEntry("mode", "agent");
        assertThat(create.userId()).isEmpty();
    }

    @Test
    void run_streamsTheChatToTheGatewayAndReturnsTheFinalText() {
        CronExecutionSession session = client.openSession(request("final", false, 60));

        CronExecutionResult result = client.run(session, request("final", false, 60));

        assertThat(result.finalText()).isEqualTo("hello");
        assertThat(result.failed()).isFalse();
        assertThat(handler.methods).containsExactly("session.create", "chat.send");
        E2ARequestContext chat = handler.requests.get(1);
        assertThat(chat.isStream()).isTrue();
        assertThat(chat.params()).containsEntry("session_id", "web-cron-1").containsEntry("content", "提醒：站起来喝水")
                .containsEntry("cron_id", "job-1").containsKey("cron");
        assertThat(pushedFrames).hasSize(2);
        Map<String, Object> delta = E2AJson.readMap(pushedFrames.get(0));
        assertThat(delta).containsEntry("session_id", "web-cron-1");
        assertThat(metadataOf(delta)).containsEntry(E2AServerPush.SERVER_PUSH_METADATA_KEY, true)
                .containsEntry("cron_session_stream", true);
        assertThat(E2AJson.readMap(pushedFrames.get(1))).containsEntry("is_final", true);
    }

    @Test
    void run_manualApprovalPause_isReportedAsAwaitingApproval() {
        CronExecutionSession session = client.openSession(request("approval", true, 60));

        CronExecutionResult result = client.run(session, request("approval", true, 60));

        assertThat(result.awaitingApproval()).isTrue();
        assertThat(result.failed()).isFalse();
        assertThat(handler.methods).doesNotContain("chat.interrupt");
    }

    @Test
    void run_unattendedApproval_cancelsTheSessionAndFails() {
        CronExecutionSession session = client.openSession(request("approval", false, 60));

        CronExecutionResult result = client.run(session, request("approval", false, 60));

        assertThat(result.failed()).isTrue();
        assertThat(result.finalText()).contains("不支持审批");
        assertThat(handler.methods).containsSubsequence("chat.send", "chat.interrupt");
    }

    @Test
    void run_errorFrame_failsWithTheMessage() {
        CronExecutionSession session = client.openSession(request("error", false, 60));

        CronExecutionResult result = client.run(session, request("error", false, 60));

        assertThat(result.failed()).isTrue();
        assertThat(result.finalText()).isEqualTo("model is not configured");
    }

    @Test
    void run_errorFrame_appendsFailureHistoryToTheSession() {
        CronExecutionSession session = client.openSession(request("error", false, 60));

        client.run(session, request("error", false, 60));

        assertThat(handler.historyCalls).hasSize(1);
        E2ARequestContext history = handler.historyCalls.get(0);
        assertThat(history.sessionId()).isEqualTo("web-cron-1");
        assertThat(history.params()).containsEntry("session_id", "web-cron-1")
                .containsEntry("request_id", "cron-job-1:1767225600")
                .containsEntry("role", "assistant")
                .containsEntry("event_type", "chat.error")
                .containsEntry("cron_failure_record", true)
                .containsEntry("content", "model is not configured")
                .containsEntry("title", "error");
    }

    @Test
    void run_success_doesNotAppendFailureHistory() {
        CronExecutionSession session = client.openSession(request("final", false, 60));

        client.run(session, request("final", false, 60));

        assertThat(handler.historyCalls).isEmpty();
    }

    @Test
    void deleteCronSessions_dispatchesAndReportsBusySessions() {
        client.deleteCronSessions("job-1", OWNER);
        assertThat(handler.deleteRequests).hasSize(1);
        assertThat(handler.deleteRequests.get(0).params()).containsEntry("cron_id", "job-1");

        handler.isBusyDelete = true;
        assertThatThrownBy(() -> client.deleteCronSessions("job-1", OWNER))
                .isInstanceOf(CronExecutionException.class)
                .hasMessageContaining("session is busy")
                .isInstanceOfSatisfying(CronExecutionException.class,
                        error -> assertThat(error.getCode()).isEqualTo("SESSION_BUSY"));
    }

    @Test
    void run_timeout_cancelsTheChat() {
        handler.holdNextChat();
        CronExecutionSession session = client.openSession(request("hang", false, 60));

        CronExecutionResult result = client.run(session, request("hang", false, 1));

        assertThat(result.failed()).isTrue();
        assertThat(result.finalText()).contains("任务执行超时");
        assertThat(handler.methods).contains("chat.interrupt");
    }

    @Test
    void openSession_whenTheServerRefuses_reportsTheReason() {
        handler.isRefuseSessions = true;

        assertThatThrownBy(() -> client.openSession(request("final", false, 60)))
                .hasMessageContaining("Requested model is not configured");
        assertThat(handler.methods).containsExactly("session.create");
    }

    @Test
    void pushDispatcher_deliversAResultWithoutTheSessionStreamKey() {
        AgentServerCronPushDispatcher dispatcher = new AgentServerCronPushDispatcher(serverPush);
        CronPushMessage message = new CronPushMessage("job-1:1767225600", "job-1", "喝水提醒", OWNER, "web",
                "done", false, false, NOW, "web-cron-1", null, null, "default", NOW, "Asia/Shanghai",
                "agent.work.normal", true, "succeeded");

        dispatcher.dispatch(message);

        assertThat(pushedFrames).hasSize(1);
        Map<String, Object> wire = E2AJson.readMap(pushedFrames.get(0));
        Map<String, Object> result = resultOf(wire);
        assertThat(result).containsEntry("event_type", "chat.final").containsEntry("content", "done")
                .containsKey("cron").doesNotContainKey("cron_session_stream");
        assertThat(wire).doesNotContainKey("session_id").containsEntry("channel", "web");
        assertThat(metadataOf(wire)).containsEntry(E2AServerPush.SERVER_PUSH_METADATA_KEY, true);
    }

    private static CronExecutionRequest request(String behaviour, boolean isManual, int timeoutSeconds) {
        return new CronExecutionRequest("job-1:1767225600", "job-1", OWNER, behaviour, "提醒：站起来喝水",
                "agent.work.normal", "default", "work", null, null, List.of(), "web", timeoutSeconds, NOW, NOW,
                isManual, "default", "Asia/Shanghai", null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metadataOf(Map<String, Object> wire) {
        return (Map<String, Object>) wire.get("metadata");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resultOf(Map<String, Object> wire) {
        return (Map<String, Object>) ((Map<String, Object>) wire.get("body")).get("result");
    }

    /** Answers the eight required RPCs. {@code chat.send} follows the job name of the request. */
    private static final class RecordingHandler implements E2ARequestHandler {
        private final List<String> methods = new CopyOnWriteArrayList<>();
        private final List<E2ARequestContext> requests = new CopyOnWriteArrayList<>();
        private final List<E2ARequestContext> historyCalls = new CopyOnWriteArrayList<>();
        private final List<E2ARequestContext> deleteRequests = new CopyOnWriteArrayList<>();
        private volatile boolean isRefuseSessions;
        private volatile boolean isBusyDelete;
        private volatile CountDownLatch gate;

        void holdNextChat() {
            gate = new CountDownLatch(1);
        }

        void releaseGate() {
            CountDownLatch latch = gate;
            if (latch != null) {
                latch.countDown();
            }
        }

        @Override
        public HandlerResult createSession(E2ARequestContext request) {
            methods.add("session.create");
            requests.add(request);
            if (isRefuseSessions) {
                return HandlerResult.fail("MODEL_NOT_CONFIGURED", "Requested model is not configured: model-x");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("session_id", "web-cron-1");
            result.put("created", true);
            return HandlerResult.ok(result);
        }

        @Override
        public void chat(E2ARequestContext request, ResponseChannel channel) {
            methods.add("chat.send");
            requests.add(request);
            Object cron = request.params().get("cron");
            String behaviour = cron instanceof Map<?, ?> map ? String.valueOf(map.get("job_name")) : "final";
            CountDownLatch latch = gate;
            if ("hang".equals(behaviour) && latch != null) {
                await(latch);
            }
            if ("error".equals(behaviour)) {
                channel.send(E2AResponse.error(request.requestId(), "MODEL_NOT_CONFIGURED",
                        "model is not configured", request.channel(), 0, true));
                channel.close();
                return;
            }
            channel.send(E2AResponse.chunk(request.requestId(),
                    Map.of("event_type", "chat.delta", "content", "he"), request.channel(), 0));
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event_type", "approval".equals(behaviour) ? "chat.ask_user_question" : "chat.final");
            event.put("content", "hello");
            channel.send(E2AResponse.complete(request.requestId(), event, request.channel(), true, 1));
            channel.close();
        }

        private static void await(CountDownLatch latch) {
            try {
                latch.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                throw new IllegalStateException("interrupted while waiting in test", exception);
            }
        }

        @Override
        public HandlerResult appendHistoryRecord(E2ARequestContext request) {
            historyCalls.add(request);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("session_id", request.sessionId());
            return HandlerResult.ok(result);
        }

        @Override
        public HandlerResult deleteCronSessions(E2ARequestContext request) {
            deleteRequests.add(request);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("cron_id", String.valueOf(request.params().get("cron_id")));
            if (isBusyDelete) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("session_id", "s1");
                item.put("ok", false);
                item.put("code", "SESSION_BUSY");
                item.put("error", "session is busy: s1");
                result.put("succeeded_count", 0);
                result.put("failed_count", 1);
                result.put("results", List.of(item));
            } else {
                result.put("succeeded_count", 1);
                result.put("failed_count", 0);
                result.put("results", List.of());
            }
            return HandlerResult.ok(result);
        }

        @Override
        public HandlerResult interrupt(E2ARequestContext request) {
            methods.add("chat.interrupt");
            requests.add(request);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("event_type", "chat.interrupt_result");
            result.put("accepted", true);
            return HandlerResult.ok(result);
        }

        @Override
        public HandlerResult listSessions(E2ARequestContext request) {
            return HandlerResult.ok(Map.of());
        }

        @Override
        public HandlerResult getSession(E2ARequestContext request) {
            return HandlerResult.ok(Map.of());
        }

        @Override
        public HandlerResult renameSession(E2ARequestContext request) {
            return HandlerResult.ok(Map.of());
        }

        @Override
        public HandlerResult deleteSession(E2ARequestContext request) {
            return HandlerResult.ok(Map.of());
        }

        @Override
        public void history(E2ARequestContext request, ResponseChannel channel) {
            channel.close();
        }
    }
}
