/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.E2ARequestHandler;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests routing, the session rules and the in-flight bookkeeping of the dispatcher.
 *
 * @since 2026-12-18
 */
class E2ADispatcherTest {
    private ScriptedHandler handler;
    private E2ADispatcher dispatcher;

    /** Channel that records frames and whether it was closed. */
    private static final class RecordingChannel implements ResponseChannel {
        private final List<E2AResponse> frames = new ArrayList<>();
        private boolean isClosed;

        @Override
        public void send(E2AResponse response) {
            frames.add(response);
        }

        @Override
        public void close() {
            isClosed = true;
        }
    }

    @BeforeEach
    void setUp() {
        handler = new ScriptedHandler();
        dispatcher = new E2ADispatcher(handler, null);
    }

    /**
     * Handler whose answers are scripted per method, and which records the chat channels it received.
     */
    private static class ScriptedHandler implements E2ARequestHandler {
        private final Map<String, HandlerResult> results = new LinkedHashMap<>();
        private final List<ResponseChannel> chatChannels = new ArrayList<>();
        private final List<E2ARequestContext> chats = new ArrayList<>();
        private HandlerResult interruptResult = HandlerResult.ok(Map.of());

        @Override
        public HandlerResult createSession(E2ARequestContext request) {
            return results.getOrDefault("session.create", HandlerResult.ok(Map.of("session_id", "new")));
        }

        @Override
        public HandlerResult listSessions(E2ARequestContext request) {
            return results.getOrDefault("session.list", HandlerResult.ok(Map.of("sessions", List.of())));
        }

        @Override
        public HandlerResult getSession(E2ARequestContext request) {
            return results.getOrDefault("session.get_metadata", HandlerResult.ok(Map.of()));
        }

        @Override
        public HandlerResult renameSession(E2ARequestContext request) {
            return results.getOrDefault("session.rename", HandlerResult.ok(Map.of()));
        }

        @Override
        public HandlerResult deleteSession(E2ARequestContext request) {
            return results.getOrDefault("session.delete", HandlerResult.ok(Map.of()));
        }

        @Override
        public void history(E2ARequestContext request, ResponseChannel channel) {
            channel.send(E2AResponse.chunk(request.requestId(),
                    Map.of("event_type", "history.message", "content", "earlier"), request.channel(), 0));
            channel.close();
        }

        @Override
        public void chat(E2ARequestContext request, ResponseChannel channel) {
            chatChannels.add(channel);
            chats.add(request);
        }

        @Override
        public HandlerResult interrupt(E2ARequestContext request) {
            return interruptResult;
        }

        @Override
        public HandlerResult getSessionPermission(E2ARequestContext request) {
            return results.getOrDefault("session.permission.get", HandlerResult.ok(Map.of("ready", true)));
        }

        @Override
        public HandlerResult setSessionPermission(E2ARequestContext request) {
            return results.getOrDefault("session.permission.set", HandlerResult.ok(Map.of("ready", true)));
        }

        @Override
        public HandlerResult getConfig(E2ARequestContext request) {
            return results.getOrDefault("config.get", HandlerResult.ok(Map.of("model", "m")));
        }

        @Override
        public HandlerResult getLocale(E2ARequestContext request) {
            return results.getOrDefault("locale.get_conf", HandlerResult.ok(Map.of("preferred_language", "zh")));
        }

        @Override
        public HandlerResult listModels(E2ARequestContext request) {
            return results.getOrDefault("models.list", HandlerResult.ok(Map.of("models", List.of())));
        }

        @Override
        public HandlerResult getModel(E2ARequestContext request) {
            return results.getOrDefault("models.get", HandlerResult.ok(Map.of("model", Map.of())));
        }

        @Override
        public HandlerResult upsertModel(E2ARequestContext request) {
            return results.getOrDefault("models.upsert", HandlerResult.ok(Map.of("model", Map.of())));
        }

        @Override
        public HandlerResult validateModel(E2ARequestContext request) {
            return results.getOrDefault("config.validate_model", HandlerResult.ok(Map.of("ok", true)));
        }

        @Override
        public HandlerResult replaceModels(E2ARequestContext request) {
            return results.getOrDefault("models.replace_all", HandlerResult.ok(Map.of("count", 1)));
        }

        @Override
        public HandlerResult listProjects(E2ARequestContext request) {
            return results.getOrDefault("project.list", HandlerResult.ok(Map.of("projects", List.of())));
        }

        @Override
        public HandlerResult getProject(E2ARequestContext request) {
            return results.getOrDefault("project.info", HandlerResult.ok(Map.of()));
        }

        @Override
        public HandlerResult listProjectSessions(E2ARequestContext request) {
            return results.getOrDefault("project.get_sessions", HandlerResult.ok(Map.of("sessions", List.of())));
        }

        @Override
        public HandlerResult listProjectCronSessions(E2ARequestContext request) {
            return results.getOrDefault("project.get_cron_sessions",
                    HandlerResult.ok(Map.of("sessions", List.of())));
        }

        @Override
        public HandlerResult listPinnedSessions(E2ARequestContext request) {
            return results.getOrDefault("project.pinned_sessions", HandlerResult.ok(Map.of("sessions", List.of())));
        }

        @Override
        public HandlerResult createProject(E2ARequestContext request) {
            return results.getOrDefault("project.create", HandlerResult.ok(Map.of("project_id", "p")));
        }

        @Override
        public HandlerResult renameProject(E2ARequestContext request) {
            return results.getOrDefault("project.rename", HandlerResult.ok(Map.of()));
        }

        @Override
        public HandlerResult pinProject(E2ARequestContext request) {
            return results.getOrDefault("project.pin", HandlerResult.ok(Map.of()));
        }

        @Override
        public HandlerResult removeProject(E2ARequestContext request) {
            return results.getOrDefault("project.remove", HandlerResult.ok(Map.of("hidden", true)));
        }

        @Override
        public HandlerResult restoreProject(E2ARequestContext request) {
            return results.getOrDefault("project.restore", HandlerResult.ok(Map.of()));
        }

        @Override
        public HandlerResult getPermissionTools(E2ARequestContext request) {
            return results.getOrDefault("permissions.tools.get", HandlerResult.ok(Map.of("tools", Map.of())));
        }

        @Override
        public HandlerResult setPermissionTools(E2ARequestContext request) {
            return results.getOrDefault("permissions.tools.set", HandlerResult.ok(Map.of("ok", true)));
        }

        @Override
        public HandlerResult updatePermissionTool(E2ARequestContext request) {
            return results.getOrDefault("permissions.tools.update", HandlerResult.ok(Map.of("tools", Map.of())));
        }

        @Override
        public HandlerResult updateUserPermissionTool(E2ARequestContext request) {
            return results.getOrDefault("permissions.tools.update_user", HandlerResult.ok(Map.of("level", "ask")));
        }

        @Override
        public HandlerResult deletePermissionTool(E2ARequestContext request) {
            return results.getOrDefault("permissions.tools.delete", HandlerResult.ok(Map.of("tools", Map.of())));
        }

        @Override
        public HandlerResult getPermissionRules(E2ARequestContext request) {
            return results.getOrDefault("permissions.rules.get", HandlerResult.ok(Map.of("rules", List.of())));
        }

        @Override
        public HandlerResult createPermissionRule(E2ARequestContext request) {
            return results.getOrDefault("permissions.rules.create", HandlerResult.ok(Map.of("rule", Map.of())));
        }

        @Override
        public HandlerResult updatePermissionRule(E2ARequestContext request) {
            return results.getOrDefault("permissions.rules.update", HandlerResult.ok(Map.of("rule", Map.of())));
        }

        @Override
        public HandlerResult deletePermissionRule(E2ARequestContext request) {
            return results.getOrDefault("permissions.rules.delete", HandlerResult.ok(Map.of("ok", true)));
        }

        @Override
        public HandlerResult getApprovalOverrides(E2ARequestContext request) {
            return results.getOrDefault("permissions.approval_overrides.get",
                    HandlerResult.ok(Map.of("approval_overrides", List.of())));
        }

        @Override
        public HandlerResult deleteApprovalOverride(E2ARequestContext request) {
            return results.getOrDefault("permissions.approval_overrides.delete", HandlerResult.ok(Map.of("ok", true)));
        }

        @Override
        public HandlerResult getPermissionPolicy(E2ARequestContext request) {
            return results.getOrDefault("permissions.policy.get", HandlerResult.ok(Map.of("tools", Map.of())));
        }

        @Override
        public HandlerResult setPermissionPolicy(E2ARequestContext request) {
            return results.getOrDefault("permissions.policy.set", HandlerResult.ok(Map.of("tools", Map.of())));
        }
    }

    private static E2ARequestContext request(String method, String sessionId, Map<String, Object> params) {
        return new E2ARequestContext(method, params, sessionId, "r-" + method, "u1", "web", true, Map.of());
    }

    @Nested
    @DisplayName("routing")
    class Routing {
        /**
         * Every configuration and project RPC the dispatcher routes in phase one, with the scripted result the
         * stub answers.
         */
        private static final Map<String, HandlerResult> PHASE_ONE_UNARY_RPC = buildPhaseOneUnaryRpc();

        @Test
        void dispatch_memoryPortalOpen_reachesTheHandlerAsAUnaryRpc() {
            ScriptedHandler scripted = new ScriptedHandler() {
                @Override
                public HandlerResult openMemoryPortal(E2ARequestContext request) {
                    return HandlerResult.ok(Map.of("status", "ready",
                            "portal_url", "http://127.0.0.1:8137/portal/?access=session"));
                }
            };
            E2ADispatcher routed = new E2ADispatcher(scripted, null);
            RecordingChannel channel = new RecordingChannel();

            routed.dispatch(request("memory.portal.open", null, Map.of()), channel, "c1");

            assertThat(channel.frames).singleElement().satisfies(frame -> {
                assertThat(frame.responseKind()).isEqualTo(E2AConstants.KIND_COMPLETE);
                assertThat(frame.body()).containsEntry("result", Map.of("status", "ready",
                        "portal_url", "http://127.0.0.1:8137/portal/?access=session"));
            });
        }

        @Test
        void dispatch_handlerFailure_answersErrorWithBusinessCode() {
            // Given
            handler.results.put("session.get_metadata", HandlerResult.fail("SESSION_NOT_FOUND", "gone"));
            RecordingChannel channel = new RecordingChannel();

            // When
            dispatcher.dispatch(request("session.get_metadata", "s1", Map.of()), channel, "c1");

            // Then
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) channel.frames.get(0).body().get("details");
            assertThat(details).containsEntry("code", "SESSION_NOT_FOUND");
            assertThat(channel.isClosed).isTrue();
        }
        @Test
        void dispatch_unknownMethod_answersMethodNotFound() {
            // Given
            RecordingChannel channel = new RecordingChannel();

            // When
            dispatcher.dispatch(request("session.unknown", "s1", Map.of()), channel, "c1");

            // Then
            assertThat(channel.frames).hasSize(1);
            E2AResponse frame = channel.frames.get(0);
            assertThat(frame.responseKind()).isEqualTo(E2AConstants.KIND_ERROR);
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) frame.body().get("details");
            assertThat(details).containsEntry("code", E2AConstants.CODE_METHOD_NOT_FOUND);
            assertThat(channel.isClosed).isTrue();
        }

        @Test
        void dispatch_unarySuccess_answersCompleteWithResult() {
            // Given
            RecordingChannel channel = new RecordingChannel();

            // When
            dispatcher.dispatch(request("session.create", null, Map.of()), channel, "c1");

            // Then
            E2AResponse frame = channel.frames.get(0);
            assertThat(frame.responseKind()).isEqualTo(E2AConstants.KIND_COMPLETE);
            assertThat(frame.body()).containsEntry("result", Map.of("session_id", "new"));
            assertThat(frame.isFinalFrame()).isTrue();
        }

        @Test
        void dispatch_historyStream_writesFramesAndCloses() {
            // Given
            RecordingChannel channel = new RecordingChannel();

            // When
            dispatcher.dispatch(request("history.get", "s1", Map.of()), channel, "c1");

            // Then
            assertThat(channel.frames).hasSize(1);
            assertThat(channel.frames.get(0).body()).containsEntry("event_type", "history.message");
            assertThat(channel.isClosed).isTrue();
        }

        @Test
        void dispatch_sessionPermission_reachesTheHandlerInsteadOfMethodNotFound() {
            // Given: Map.of refuses the null revision of a session without a selection.
            Map<String, Object> selection = new LinkedHashMap<>();
            selection.put("profile", "default");
            selection.put("revision", null);
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("permission_selection", selection);
            handler.results.put("session.permission.get", HandlerResult.ok(answer));
            handler.results.put("session.permission.set", HandlerResult.fail("PERMISSION_CONFLICT", "stale"));
            RecordingChannel getChannel = new RecordingChannel();
            RecordingChannel setChannel = new RecordingChannel();

            // When
            dispatcher.dispatch(request("session.permission.get", "s1", Map.of()), getChannel, "c1");
            dispatcher.dispatch(request("session.permission.set", "s1", Map.of()), setChannel, "c1");

            // Then: both methods are routed to the handler, and the handler's business code travels back as is.
            assertThat(getChannel.frames.get(0).responseKind()).isEqualTo(E2AConstants.KIND_COMPLETE);
            assertThat(getChannel.frames.get(0).body()).containsEntry("result", answer);
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) setChannel.frames.get(0).body().get("details");
            assertThat(details).containsEntry("code", E2AConstants.CODE_PERMISSION_CONFLICT);
        }

        @Test
        void dispatch_sessionPermission_handlerWithoutOverride_answersMethodNotFound() {
            // Given: a handler that leaves the optional permission RPCs at their default.
            E2ADispatcher plain = new E2ADispatcher(new E2ARequestHandler() {
                @Override
                public HandlerResult createSession(E2ARequestContext request) {
                    return HandlerResult.ok(Map.of());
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

                @Override
                public void chat(E2ARequestContext request, ResponseChannel channel) {
                    channel.close();
                }

                @Override
                public HandlerResult interrupt(E2ARequestContext request) {
                    return HandlerResult.ok(Map.of());
                }
            }, null);
            RecordingChannel channel = new RecordingChannel();

            // When
            plain.dispatch(request("session.permission.get", "s1", Map.of()), channel, "c1");

            // Then: the answer is the one the dispatcher gave before the method existed.
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) channel.frames.get(0).body().get("details");
            assertThat(details).containsEntry("code", E2AConstants.CODE_METHOD_NOT_FOUND);
        }

        private static Map<String, HandlerResult> buildPhaseOneUnaryRpc() {
            Map<String, HandlerResult> rpcs = new LinkedHashMap<>();
            rpcs.put("config.get", HandlerResult.ok(Map.of("model", "m")));
            rpcs.put("locale.get_conf", HandlerResult.ok(Map.of("preferred_language", "zh")));
            rpcs.put("models.list", HandlerResult.ok(Map.of("models", List.of())));
            rpcs.put("models.get", HandlerResult.ok(Map.of("model", Map.of("model_id", "mdl_x"))));
            rpcs.put("models.upsert", HandlerResult.ok(Map.of("applied_without_restart", true)));
            rpcs.put("config.validate_model", HandlerResult.ok(Map.of("ok", true)));
            rpcs.put("models.replace_all", HandlerResult.ok(Map.of("count", 1)));
            rpcs.put("project.list", HandlerResult.ok(Map.of("projects", List.of())));
            rpcs.put("project.info", HandlerResult.ok(Map.of()));
            rpcs.put("project.get_sessions", HandlerResult.ok(Map.of("sessions", List.of())));
            rpcs.put("project.get_cron_sessions", HandlerResult.ok(Map.of("sessions", List.of())));
            rpcs.put("project.pinned_sessions", HandlerResult.ok(Map.of("sessions", List.of())));
            rpcs.put("project.create", HandlerResult.ok(Map.of("project_id", "p")));
            rpcs.put("project.rename", HandlerResult.ok(Map.of()));
            rpcs.put("project.pin", HandlerResult.ok(Map.of()));
            rpcs.put("project.remove", HandlerResult.ok(Map.of("hidden", true)));
            rpcs.put("project.restore", HandlerResult.ok(Map.of()));
            rpcs.put("permissions.tools.get", HandlerResult.ok(Map.of("tools", Map.of())));
            rpcs.put("permissions.tools.set", HandlerResult.ok(Map.of("ok", true)));
            rpcs.put("permissions.tools.update", HandlerResult.ok(Map.of("tools", Map.of("bash", "ask"))));
            rpcs.put("permissions.tools.update_user", HandlerResult.ok(Map.of("level", "ask")));
            rpcs.put("permissions.tools.delete", HandlerResult.ok(Map.of("tools", Map.of())));
            rpcs.put("permissions.rules.get", HandlerResult.ok(Map.of("rules", List.of())));
            rpcs.put("permissions.rules.create", HandlerResult.ok(Map.of("rule", Map.of("id", "ui_rule_1"))));
            rpcs.put("permissions.rules.update", HandlerResult.ok(Map.of("rule", Map.of("id", "ui_rule_1"))));
            rpcs.put("permissions.rules.delete", HandlerResult.ok(Map.of("ok", true)));
            rpcs.put("permissions.approval_overrides.get", HandlerResult.ok(Map.of("approval_overrides", List.of())));
            rpcs.put("permissions.approval_overrides.delete", HandlerResult.ok(Map.of("ok", true)));
            rpcs.put("permissions.policy.get", HandlerResult.ok(Map.of("tools", Map.of())));
            rpcs.put("permissions.policy.set", HandlerResult.ok(Map.of("tools", Map.of("bash", "ask"))));
            return rpcs;
        }

        @Test
        void dispatch_configAndProjectRpc_reachesTheHandler() {
            // Each method is routed to its interface method and the scripted result travels back.
            for (Map.Entry<String, HandlerResult> entry : PHASE_ONE_UNARY_RPC.entrySet()) {
                ScriptedHandler scripted = new ScriptedHandler();
                scripted.results.put(entry.getKey(), entry.getValue());
                E2ADispatcher routed = new E2ADispatcher(scripted, null);
                RecordingChannel channel = new RecordingChannel();

                routed.dispatch(request(entry.getKey(), null, Map.of()), channel, "c1");

                assertThat(channel.frames).as("%s answers", entry.getKey()).hasSize(1);
                assertThat(channel.frames.get(0).responseKind()).as("%s answers", entry.getKey())
                        .isEqualTo(E2AConstants.KIND_COMPLETE);
                assertThat(channel.frames.get(0).body()).as("%s answers", entry.getKey())
                        .containsEntry("result", entry.getValue().getResult());
                // A successful unary answer does not close the channel: the transports are shared
                // connections, and only a failure ends the exchange (design section 5.4).
            }
        }

        @Test
        void dispatch_configAndProjectRpc_handlerWithoutOverride_answersMethodNotFound() {
            // Given: a handler that overrides only the eight session and chat RPCs, so every configuration
            // and project method stays at its default.
            E2ADispatcher plain = new E2ADispatcher(new E2ARequestHandler() {
                @Override
                public HandlerResult createSession(E2ARequestContext request) {
                    return HandlerResult.ok(Map.of());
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

                @Override
                public void chat(E2ARequestContext request, ResponseChannel channel) {
                    channel.close();
                }

                @Override
                public HandlerResult interrupt(E2ARequestContext request) {
                    return HandlerResult.ok(Map.of());
                }
            }, null);

            // When & Then: every new method answers METHOD_NOT_FOUND, the answer before the methods existed.
            for (String method : PHASE_ONE_UNARY_RPC.keySet()) {
                RecordingChannel channel = new RecordingChannel();
                plain.dispatch(request(method, null, Map.of()), channel, "c1");
                @SuppressWarnings("unchecked")
                Map<String, Object> details = (Map<String, Object>) channel.frames.get(0).body().get("details");
                assertThat(details).as("%s answers", method).containsEntry("code",
                        E2AConstants.CODE_METHOD_NOT_FOUND);
            }
        }
    }

    @Nested
    @DisplayName("session rules")
    class Sessions {
        @Test
        void dispatch_chatWithoutSessionId_answersBadRequest() {
            // Given
            RecordingChannel channel = new RecordingChannel();

            // When
            dispatcher.dispatch(request("chat.send", null, Map.of("query", "hi")), channel, "c1");

            // Then
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) channel.frames.get(0).body().get("details");
            assertThat(details).containsEntry("code", E2AConstants.CODE_BAD_REQUEST);
            assertThat(handler.chatChannels).isEmpty();
        }

        @Test
        void dispatch_secondChatOnBusySession_answersSessionBusy() {
            // Given
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "first")), new RecordingChannel(),
                    "c1");
            RecordingChannel second = new RecordingChannel();

            // When
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "second")), second, "c2");

            // Then
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) second.frames.get(0).body().get("details");
            assertThat(details).containsEntry("code", E2AConstants.CODE_SESSION_BUSY);
            assertThat(handler.chatChannels).hasSize(1);
        }

        @Test
        void dispatch_chatAfterClose_acceptsNextRequest() {
            // Given
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "first")), new RecordingChannel(),
                    "c1");
            handler.chatChannels.get(0).close();

            // When
            RecordingChannel second = new RecordingChannel();
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "again")), second, "c1");

            // Then
            assertThat(second.frames).isEmpty();
            assertThat(handler.chatChannels).hasSize(2);
        }

        @Test
        void dispatch_chatHandlerThrows_answersErrorAndReleasesSession() {
            // Given: the handler fails once, then behaves normally
            E2ARequestHandler failing = new ScriptedHandler() {
                private boolean isFailed;

                @Override
                public void chat(E2ARequestContext request, ResponseChannel channel) {
                    if (!isFailed) {
                        isFailed = true;
                        throw new IllegalStateException("boom");
                    }
                    super.chat(request, channel);
                }
            };
            E2ADispatcher failingDispatcher = new E2ADispatcher(failing, null);

            // When
            RecordingChannel first = new RecordingChannel();
            failingDispatcher.dispatch(request("chat.send", "s1", Map.of("query", "x")), first, "c1");
            RecordingChannel second = new RecordingChannel();
            failingDispatcher.dispatch(request("chat.send", "s1", Map.of("query", "y")), second, "c2");

            // Then: the first request is answered with an error, and the second reaches the handler
            assertThat(first.frames).hasSize(1);
            assertThat(first.frames.get(0).responseKind()).isEqualTo(E2AConstants.KIND_ERROR);
            assertThat(second.frames).isEmpty();
            assertThat(((ScriptedHandler) failing).chatChannels).hasSize(1);
        }

        @Test
        void dispatch_interruptWithActiveRequest_marksCancelledAndAnswers() {
            // Given
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "hi")), new RecordingChannel(), "c1");
            RecordingChannel interrupt = new RecordingChannel();

            // When
            dispatcher.dispatch(request("chat.interrupt", "s1", Map.of()), interrupt, "c1");

            // Then
            assertThat(interrupt.frames).hasSize(1);
            assertThat(interrupt.frames.get(0).body().get("result")).isEqualTo(
                    Map.of("accepted", true, "session_id", "s1", "cancelled", true));
        }

        @Test
        void dispatch_interruptHandlerFails_relaysFailure() {
            // Given
            handler.interruptResult = HandlerResult.fail("SESSION_NOT_FOUND", "gone");
            RecordingChannel interrupt = new RecordingChannel();

            // When
            dispatcher.dispatch(request("chat.interrupt", "s1", Map.of()), interrupt, "c1");

            // Then
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) interrupt.frames.get(0).body().get("details");
            assertThat(details).containsEntry("code", "SESSION_NOT_FOUND");
        }

        @Test
        void dispatch_interruptHandlerFails_keepsRequestRunning() {
            // Given: a chat request is in flight, and the handler refuses to interrupt it
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "hi")), new RecordingChannel(), "c1");
            ResponseChannel inFlight = handler.chatChannels.get(0);
            handler.interruptResult = HandlerResult.fail("SESSION_NOT_FOUND", "gone");

            // When
            dispatcher.dispatch(request("chat.interrupt", "s1", Map.of()), new RecordingChannel(), "c1");

            // Then: the request is not cancelled, so the handler keeps producing its answer
            assertThat(inFlight.isCancelled()).isFalse();
        }

        @Test
        void dispatch_interruptWithActiveRequest_handlerSeesCancellation() {
            // Given: a chat request is in flight
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "hi")), new RecordingChannel(), "c1");
            ResponseChannel inFlight = handler.chatChannels.get(0);
            assertThat(inFlight.isCancelled()).isFalse();

            // When
            dispatcher.dispatch(request("chat.interrupt", "s1", Map.of()), new RecordingChannel(), "c1");

            // Then: the handler can learn that the gateway interrupted the request
            assertThat(inFlight.isCancelled()).isTrue();
        }

        @Test
        void dispatch_disconnect_handlerSeesCancellation() {
            // Given: a chat request arrived on connection c1
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "hi")), new RecordingChannel(), "c1");
            ResponseChannel inFlight = handler.chatChannels.get(0);

            // When
            dispatcher.disconnect("c1");

            // Then
            assertThat(inFlight.isCancelled()).isTrue();
        }

        @Test
        void dispatch_chatHandlerFailsAfterFrames_answersErrorWithNextSequence() {
            // Given: the handler writes one frame, then fails
            E2ARequestHandler failing = new ScriptedHandler() {
                @Override
                public void chat(E2ARequestContext request, ResponseChannel channel) {
                    channel.send(E2AResponse.chunk(request.requestId(), Map.of("event_type", "chat.delta",
                            "content", "part"), request.channel(), 0));
                    throw new IllegalStateException("boom");
                }
            };
            E2ADispatcher failingDispatcher = new E2ADispatcher(failing, null);
            RecordingChannel channel = new RecordingChannel();

            // When
            failingDispatcher.dispatch(request("chat.send", "s1", Map.of("query", "x")), channel, "c1");

            // Then: the error frame follows the frame already written, with the next sequence number
            assertThat(channel.frames).hasSize(2);
            assertThat(channel.frames.get(0).sequence()).isEqualTo(0);
            assertThat(channel.frames.get(1).sequence()).isEqualTo(1);
            assertThat(channel.frames.get(1).responseKind()).isEqualTo(E2AConstants.KIND_ERROR);
            assertThat(channel.frames.get(1).isFinalFrame()).isTrue();
            assertThat(channel.isClosed).isTrue();
        }

        @Test
        void dispatch_chatHandlerForgetsClose_sessionStaysBusy() {
            // Given: a handler that neither closes nor fails
            E2ARequestHandler forgetful = new ScriptedHandler() {
                @Override
                public void chat(E2ARequestContext request, ResponseChannel channel) {
                    channel.send(E2AResponse.complete(request.requestId(), Map.of("event_type", "chat.final"),
                            request.channel(), true, 0));
                }
            };
            E2ADispatcher forgetfulDispatcher = new E2ADispatcher(forgetful, null);
            forgetfulDispatcher.dispatch(request("chat.send", "s1", Map.of("query", "x")), new RecordingChannel(),
                    "c1");

            // When: another request for the same session arrives
            RecordingChannel second = new RecordingChannel();
            forgetfulDispatcher.dispatch(request("chat.send", "s1", Map.of("query", "y")), second, "c2");

            // Then: the session is still registered, so the second request is refused rather than run in
            // parallel. The handler owns closing; the dispatcher does not guess when an answer ended.
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) second.frames.get(0).body().get("details");
            assertThat(details).containsEntry("code", E2AConstants.CODE_SESSION_BUSY);
        }

        @Test
        void dispatch_historyHandlerForgetsClose_closesTransport() {
            // Given: a history handler that writes a frame and returns without closing
            E2ARequestHandler forgetful = new ScriptedHandler() {
                @Override
                public void history(E2ARequestContext request, ResponseChannel channel) {
                    channel.send(E2AResponse.chunk(request.requestId(), Map.of("event_type", "history.message"),
                            request.channel(), 0));
                }
            };
            E2ADispatcher forgetfulDispatcher = new E2ADispatcher(forgetful, null);
            RecordingChannel channel = new RecordingChannel();

            // When
            forgetfulDispatcher.dispatch(request("history.get", "s1", Map.of()), channel, "c1");

            // Then: the transport is released, so the caller does not wait for a frame that never comes
            assertThat(channel.isClosed).isTrue();
        }

        @Test
        void dispatch_historyHandlerThrows_answersErrorAndCloses() {
            // Given: a history handler that fails
            E2ARequestHandler failing = new ScriptedHandler() {
                @Override
                public void history(E2ARequestContext request, ResponseChannel channel) {
                    throw new IllegalStateException("history unavailable");
                }
            };
            E2ADispatcher failingDispatcher = new E2ADispatcher(failing, null);
            RecordingChannel channel = new RecordingChannel();

            // When
            failingDispatcher.dispatch(request("history.get", "s1", Map.of()), channel, "c1");

            // Then
            assertThat(channel.frames).hasSize(1);
            assertThat(channel.frames.get(0).responseKind()).isEqualTo(E2AConstants.KIND_ERROR);
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) channel.frames.get(0).body().get("details");
            assertThat(details).containsEntry("code", E2AConstants.CODE_AGENT_EXECUTION_ERROR);
            assertThat(channel.isClosed).isTrue();
        }
    }

    @Nested
    @DisplayName("approval pause and resume")
    class Approval {
        private Map<String, Object> askEvent() {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event_type", "chat.ask_user_question");
            event.put("source", "permission_interrupt");
            return event;
        }

        @Test
        void dispatch_chatWithoutAnswersWhileApprovalPending_answersApprovalPending() {
            // Given
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "hi")), new RecordingChannel(), "c1");
            ResponseChannel paused = handler.chatChannels.get(0);
            paused.send(E2AResponse.complete("r-chat.send", askEvent(), "web", true, 1));
            paused.close();

            // When
            RecordingChannel plain = new RecordingChannel();
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "again")), plain, "c1");

            // Then
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) plain.frames.get(0).body().get("details");
            assertThat(details).containsEntry("code", E2AConstants.CODE_APPROVAL_PENDING);
        }

        @Test
        void dispatch_chatWithAnswersWhileApprovalPending_reachesHandler() {
            // Given
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "hi")), new RecordingChannel(), "c1");
            ResponseChannel paused = handler.chatChannels.get(0);
            paused.send(E2AResponse.complete("r-chat.send", askEvent(), "web", true, 1));
            paused.close();

            // When
            RecordingChannel resume = new RecordingChannel();
            dispatcher.dispatch(request("chat.send", "s1", Map.of("answers", List.of(Map.of("selected_options",
                    List.of("approve"))))), resume, "c1");

            // Then
            assertThat(resume.frames).isEmpty();
            assertThat(handler.chatChannels).hasSize(2);
        }

        @Test
        void dispatch_interruptDropsApproval_nextChatIsPlainRequest() {
            // Given
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "hi")), new RecordingChannel(), "c1");
            ResponseChannel paused = handler.chatChannels.get(0);
            paused.send(E2AResponse.complete("r-chat.send", askEvent(), "web", true, 1));
            paused.close();
            dispatcher.dispatch(request("chat.interrupt", "s1", Map.of()), new RecordingChannel(), "c1");

            // When
            RecordingChannel next = new RecordingChannel();
            dispatcher.dispatch(request("chat.send", "s1", Map.of("query", "fresh")), next, "c1");

            // Then
            assertThat(next.frames).isEmpty();
            assertThat(handler.chatChannels).hasSize(2);
        }
    }

    @Test
    void isApprovalAnswer_sourceNotInterrupt_isFalse() {
        // Given
        E2ARequestContext other = request("chat.send", "s1", Map.of("answers", List.of("approve"), "source",
                "other"));

        // When / Then
        assertThat(E2ADispatcher.isApprovalAnswer(other)).isFalse();
    }

    @Test
    void shutdown_thenDispatch_answersError() {
        // Given
        dispatcher.shutdown();
        RecordingChannel channel = new RecordingChannel();

        // When
        dispatcher.dispatch(request("session.list", null, Map.of()), channel, "c1");

        // Then
        assertThat(channel.frames.get(0).responseKind()).isEqualTo(E2AConstants.KIND_ERROR);
    }
}
