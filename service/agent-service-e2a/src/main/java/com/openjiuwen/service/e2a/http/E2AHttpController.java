/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * HTTP ingress of the enterprise edition.
 *
 * <p>The gateway reaches a runtime pod over HTTP and SSE. Each path maps to one of the RPCs of phase one; the
 * request is rebuilt as an {@link E2ARequestContext} and handed to the same dispatcher the WebSocket ingress
 * uses. Frames are encoded by {@link HttpFrames}.
 *
 * <p>Paths outside phase one are not mapped, so the framework answers 404 and the gateway reports a failure.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping(E2AHttpController.PREFIX)
public class E2AHttpController {

    /** Path prefix the gateway uses. */
    public static final String PREFIX = "/api/v1";

    private static final String SESSION_ID = "session_id";

    /** Gap between two keepalive comments on a push connection, in milliseconds. */
    private static final long PUSH_KEEPALIVE_MILLIS = 15_000L;

    private final E2ADispatcher dispatcher;
    private final ScheduledExecutorService keepaliveScheduler;
    private final AtomicInteger pushConnections = new AtomicInteger();

    /**
     * Create the controller.
     *
     * @param dispatcher the dispatcher
     * @param keepaliveScheduler scheduler that times keepalive comments of streamed answers
     */
    public E2AHttpController(E2ADispatcher dispatcher, ScheduledExecutorService keepaliveScheduler) {
        this.dispatcher = dispatcher;
        this.keepaliveScheduler = keepaliveScheduler;
    }

    /** @return the health answer the gateway polls */
    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("ok", true);
    }

    /**
     * Answer a request body that could not be read. Status 400, because the request itself is unusable.
     *
     * @param unreadable the framework's error
     * @return the failure body
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException unreadable) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(HttpFrames.invalidJson(unreadable.getMostSpecificCause()
                .getMessage()));
    }

    /**
     * Answer a path outside phase one with the gateway's failure shape. Status 404. The gateway turns it into a
     * failure, which has the same effect as {@code METHOD_NOT_FOUND} over WebSocket.
     *
     * @param missing the framework's error
     * @return the failure body
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> unknownPath(NoResourceFoundException missing) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(HttpFrames.failure(E2AConstants.CODE_METHOD_NOT_FOUND,
                "path not found: " + missing.getResourcePath()));
    }

    /**
     * Push subscription. Sends the handshake frame, then keeps the connection open.
     *
     * @return an emitter that stays open until the gateway disconnects
     */
    @GetMapping(value = "/events/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter eventsStream() {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.onCompletion(() -> pushConnections.decrementAndGet());
        emitter.onTimeout(() -> emitter.complete());
        pushConnections.incrementAndGet();
        Thread keepalive = new Thread(() -> {
            try {
                emitter.send(HttpFrames.pushReady(), MediaType.APPLICATION_JSON);
                while (true) {
                    Thread.sleep(PUSH_KEEPALIVE_MILLIS);
                    emitter.send(SseEmitter.event().comment(HttpFrames.KEEPALIVE_COMMENT));
                }
            } catch (Exception closed) {
                emitter.complete();
            }
        }, "e2a-push-" + pushConnections.get());
        keepalive.setDaemon(true);
        keepalive.start();
        return emitter;
    }

    /** @param body session parameters
     *  @return the new session */
    @PostMapping("/sessions")
    public ResponseEntity<Map<String, Object>> createSession(@RequestBody(required = false) Map<String, Object> body) {
        return unary("session.create", body, null, null);
    }

    /** @param requestId correlation id header
     *  @return the session page */
    @GetMapping("/sessions")
    public ResponseEntity<Map<String, Object>> listSessions(@RequestHeader(value = "X-Request-Id", required = false)
        String requestId) {
        return unary("session.list", Map.of(), null, requestId);
    }

    /** @param sessionId session id
     *  @param requestId correlation id header
     *  @return the session metadata */
    @GetMapping("/sessions/{session_id}")
    public ResponseEntity<Map<String, Object>> getSession(@PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId) {
        return unary("session.get_metadata", Map.of(), sessionId, requestId);
    }

    /** @param sessionId session id
     *  @param body new metadata
     *  @param requestId correlation id header
     *  @return the renamed session */
    @PatchMapping("/sessions/{session_id}")
    public ResponseEntity<Map<String, Object>> renameSession(@PathVariable(SESSION_ID) String sessionId,
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId) {
        return unary("session.rename", body, sessionId, requestId);
    }

    /** @param sessionId session id
     *  @param requestId correlation id header
     *  @return the deleted session */
    @DeleteMapping("/sessions/{session_id}")
    public ResponseEntity<Map<String, Object>> deleteSession(@PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId) {
        return unary("session.delete", Map.of(), sessionId, requestId);
    }

    /** @param sessionId session id
     *  @param requestId correlation id header
     *  @return the session history */
    @GetMapping("/sessions/{session_id}/history")
    public ResponseEntity<Map<String, Object>> history(@PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId) {
        return unary("history.get", Map.of(), sessionId, requestId, null, null, true);
    }

    /** @param sessionId session id
     *  @param requestId correlation id header
     *  @return the interrupt result */
    @PostMapping("/sessions/{session_id}/actions/interrupt")
    public ResponseEntity<Map<String, Object>> interrupt(@PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId) {
        return unary("chat.interrupt", Map.of(), sessionId, requestId);
    }

    /** @param body chat parameters
     *  @param accept {@code Accept} header, selects the streamed variant
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param channelId channel id header
     *  @return a stream of events, or the final answer */
    @PostMapping("/chat/completions")
    public Object chat(@RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "Accept", required = false) String accept,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        String sessionId = text(body == null ? null : body.get(SESSION_ID));
        boolean stream = accept != null && accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE);
        E2ARequestContext context = context("chat.send", body, sessionId, requestId, userId, channelId, stream);
        if (!stream) {
            UnaryChannel channel = new UnaryChannel();
            dispatcher.dispatch(context, channel, "http-" + UUID.randomUUID());
            return answer(channel.response());
        }
        SseEmitter emitter = new SseEmitter(0L);
        SseChannel channel = new SseChannel(emitter, keepaliveScheduler);
        channel.start();
        dispatcher.dispatch(context, channel, "http-" + UUID.randomUUID());
        return emitter;
    }

    private ResponseEntity<Map<String, Object>> unary(String method, Map<String, Object> body, String sessionId,
            String requestId) {
        return unary(method, body, sessionId, requestId, null, null, false);
    }

    private ResponseEntity<Map<String, Object>> unary(String method, Map<String, Object> body, String sessionId,
            String requestId, String userId, String channelId, boolean collectRecords) {
        E2ARequestContext context = context(method, body, sessionId, requestId, userId, channelId, false);
        UnaryChannel channel = new UnaryChannel(collectRecords);
        dispatcher.dispatch(context, channel, "http-" + UUID.randomUUID());
        return answer(channel.response());
    }

    /** Wrap the frame a unary handler produced into the body the gateway reads. */
    private static ResponseEntity<Map<String, Object>> answer(E2AResponse response) {
        if (response == null) {
            return ResponseEntity.status(HttpStatus.OK).body(HttpFrames.failure(E2AConstants.CODE_AGENT_EXECUTION_ERROR,
                    "no answer"));
        }
        if (E2AConstants.KIND_ERROR.equals(response.responseKind())) {
            return ResponseEntity.status(HttpStatus.OK).body(HttpFrames.failure(response));
        }
        return ResponseEntity.status(HttpStatus.OK).body(HttpFrames.ok(response));
    }

    /**
     * Rebuild the request context of an HTTP request. The path session id overrides the body, a missing request
     * id gets a generated one, and an absent user is anonymous, as for the WebSocket ingress.
     *
     * @param method RPC name
     * @param body request body, may be null
     * @param sessionId session id from the path, may be null
     * @param requestId {@code X-Request-Id}, may be null
     * @param userId {@code X-User-Id}, may be null
     * @param channelId {@code X-Channel-Id}, may be null
     * @param stream whether the gateway asked for a streamed answer
     * @return the context
     */
    static E2ARequestContext context(String method, Map<String, Object> body, String sessionId, String requestId,
        String userId, String channelId, boolean stream) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (body != null) {
            params.putAll(body);
        }
        if (sessionId != null) {
            params.put(SESSION_ID, sessionId);
        }
        String id = requestId == null || requestId.isBlank() ? UUID.randomUUID().toString() : requestId;
        String user = userId == null || userId.isBlank() ? E2ARequestContext.ANONYMOUS_USER : userId;
        String channel = channelId == null || channelId.isBlank() ? "web" : channelId;
        return new E2ARequestContext(method, params, sessionId, id, user, channel, stream, new LinkedHashMap<>());
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
