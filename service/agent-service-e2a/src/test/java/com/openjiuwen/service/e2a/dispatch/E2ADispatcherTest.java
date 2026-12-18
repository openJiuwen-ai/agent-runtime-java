/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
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

    /** Handler whose answers are scripted per method, and which records the chat channels it received. */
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
    }

    /** Channel that records frames and whether it was closed. */
    private static final class RecordingChannel implements ResponseChannel {
        private final List<E2AResponse> frames = new ArrayList<>();
        private boolean closed;

        @Override
        public void send(E2AResponse response) {
            frames.add(response);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private ScriptedHandler handler;
    private E2ADispatcher dispatcher;

    @BeforeEach
    void setUp() {
        handler = new ScriptedHandler();
        dispatcher = new E2ADispatcher(handler, null);
    }

    private static E2ARequestContext request(String method, String sessionId, Map<String, Object> params) {
        return new E2ARequestContext(method, params, sessionId, "r-" + method, "u1", "web", true, Map.of());
    }

    @Nested
    @DisplayName("routing")
    class Routing {

        @Test
        void dispatch_unknownMethod_answersMethodNotFound() {
            // Given
            RecordingChannel channel = new RecordingChannel();

            // When
            dispatcher.dispatch(request("session.pin", "s1", Map.of()), channel, "c1");

            // Then
            assertThat(channel.frames).hasSize(1);
            E2AResponse frame = channel.frames.get(0);
            assertThat(frame.responseKind()).isEqualTo(E2AConstants.KIND_ERROR);
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) frame.body().get("details");
            assertThat(details).containsEntry("code", E2AConstants.CODE_METHOD_NOT_FOUND);
            assertThat(channel.closed).isTrue();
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
            assertThat(frame.finalFrame()).isTrue();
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
            assertThat(channel.closed).isTrue();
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
            assertThat(channel.closed).isTrue();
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
                private boolean failed;

                @Override
                public void chat(E2ARequestContext request, ResponseChannel channel) {
                    if (!failed) {
                        failed = true;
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
            assertThat(channel.frames.get(1).finalFrame()).isTrue();
            assertThat(channel.closed).isTrue();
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
            assertThat(channel.closed).isTrue();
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
            assertThat(channel.closed).isTrue();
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
