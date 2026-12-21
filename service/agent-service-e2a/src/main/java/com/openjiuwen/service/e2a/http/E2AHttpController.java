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

import java.time.Duration;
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
 * <p>Paths under this prefix outside phase one are not mapped and are answered by
 * {@link E2AHttpUnknownPathAdvice} with the gateway's failure shape.
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping(E2AHttpController.PREFIX)
public class E2AHttpController {

    /** Path prefix the gateway uses. */
    public static final String PREFIX = "/api/v1";

    private static final String SESSION_ID = "session_id";

    private static final String PROJECT_ID = "project_id";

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
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the new session */
    @PostMapping("/sessions")
    public ResponseEntity<Map<String, Object>> createSession(@RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("session.create", body, null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the session page */
    @GetMapping("/sessions")
    public ResponseEntity<Map<String, Object>> listSessions(@RequestHeader(value = "X-Request-Id", required = false)
        String requestId, @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("session.list", Map.of(), null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param sessionId session id
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the session metadata */
    @GetMapping("/sessions/{session_id}")
    public ResponseEntity<Map<String, Object>> getSession(@PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("session.get_metadata", Map.of(), sessionId, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param sessionId session id
     *  @param body new metadata
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the renamed session */
    @PatchMapping("/sessions/{session_id}")
    public ResponseEntity<Map<String, Object>> renameSession(@PathVariable(SESSION_ID) String sessionId,
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("session.rename", body, sessionId, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param sessionId session id
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the deleted session */
    @DeleteMapping("/sessions/{session_id}")
    public ResponseEntity<Map<String, Object>> deleteSession(@PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("session.delete", Map.of(), sessionId, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param sessionId session id
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the session history */
    @GetMapping("/sessions/{session_id}/history")
    public ResponseEntity<Map<String, Object>> history(@PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("history.get", Map.of(), sessionId, requestId, userId, channelId,
                identity(groupId, botId, userId), true);
    }

    /** @param sessionId session id
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the interrupt result */
    @PostMapping("/sessions/{session_id}/actions/interrupt")
    public ResponseEntity<Map<String, Object>> interrupt(@PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("chat.interrupt", Map.of(), sessionId, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param body project filters
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the projects of the work mode */
    @GetMapping("/projects")
    public ResponseEntity<Map<String, Object>> listProjects(@RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.list", orEmpty(body), null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param body project parameters
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the created project */
    @PostMapping("/projects")
    public ResponseEntity<Map<String, Object>> createProject(@RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.create", orEmpty(body), null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the pinned sessions, empty in phase one */
    @GetMapping("/projects/pinned-sessions")
    public ResponseEntity<Map<String, Object>> listPinnedSessions(
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.pinned_sessions", Map.of(), null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param body the removal to undo, carrying {@code project_id}
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the restored project */
    @PostMapping("/projects/actions/restore")
    public ResponseEntity<Map<String, Object>> restoreProject(
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.restore", orEmpty(body), null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param projectId project id
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the project metadata */
    @GetMapping("/projects/{project_id}")
    public ResponseEntity<Map<String, Object>> getProject(@PathVariable(PROJECT_ID) String projectId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.info", Map.of(PROJECT_ID, projectId), null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param projectId project id
     *  @param body paging parameters
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the sessions of the project */
    @GetMapping("/projects/{project_id}/sessions")
    public ResponseEntity<Map<String, Object>> listProjectSessions(@PathVariable(PROJECT_ID) String projectId,
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        Map<String, Object> params = new LinkedHashMap<>(orEmpty(body));
        params.put(PROJECT_ID, projectId);
        return unary("project.get_sessions", params, null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param projectId project id
     *  @param body the pin flag, carrying {@code pinned}
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the pinned or unpinned project */
    @PostMapping("/projects/{project_id}/actions/pin")
    public ResponseEntity<Map<String, Object>> pinProject(@PathVariable(PROJECT_ID) String projectId,
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        Map<String, Object> params = new LinkedHashMap<>(orEmpty(body));
        params.put(PROJECT_ID, projectId);
        return unary("project.pin", params, null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param projectId project id
     *  @param body new metadata, carrying {@code name}
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the renamed project */
    @PatchMapping("/projects/{project_id}")
    public ResponseEntity<Map<String, Object>> renameProject(@PathVariable(PROJECT_ID) String projectId,
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        Map<String, Object> params = new LinkedHashMap<>(orEmpty(body));
        params.put(PROJECT_ID, projectId);
        return unary("project.rename", params, null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @param projectId project id
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return the removed project */
    @DeleteMapping("/projects/{project_id}")
    public ResponseEntity<Map<String, Object>> removeProject(@PathVariable(PROJECT_ID) String projectId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.remove", Map.of(PROJECT_ID, projectId), null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /** @return an empty map for a missing request body, so a bodyless call reads as empty params */
    private static Map<String, Object> orEmpty(Map<String, Object> body) {
        return body == null ? Map.of() : body;
    }

    /** @param body chat parameters
     *  @param accept {@code Accept} header, selects the streamed variant
     *  @param requestId correlation id header
     *  @param userId user id header
     *  @param groupId group id header for the tenant key
     *  @param botId bot id header for the tenant key
     *  @param channelId channel id header
     *  @return a stream of events, or the final answer */
    @PostMapping("/chat/completions")
    public Object chat(@RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "Accept", required = false) String accept,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        String sessionId = text(body == null ? null : body.get(SESSION_ID));
        boolean stream = accept != null && accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE);
        E2ARequestContext context = context("chat.send", body, sessionId, requestId, userId, channelId,
                identity(groupId, botId, userId), stream);
        if (!stream) {
            // The dispatcher hands the answer to an ordered sender on another thread and queues close() behind
            // the last frame, so the answer is read once the channel reports that close, not when dispatch
            // returns: an immediate business failure (unknown session, missing text) would otherwise be
            // answered as "no answer" before its error frame has arrived.
            UnaryChannel channel = new UnaryChannel();
            dispatcher.dispatch(context, channel, "http-" + UUID.randomUUID());
            awaitClose(channel);
            return answer(channel.response());
        }
        SseEmitter emitter = new SseEmitter(0L);
        SseChannel channel = new SseChannel(emitter, keepaliveScheduler);
        channel.start();
        dispatcher.dispatch(context, channel, "http-" + UUID.randomUUID());
        return emitter;
    }

    private ResponseEntity<Map<String, Object>> unary(String method, Map<String, Object> body, String sessionId,
            String requestId, String userId, String channelId, E2ARequestContext.TenantIdentity identity,
            boolean collectRecords) {
        E2ARequestContext context = context(method, body, sessionId, requestId, userId, channelId, identity, false);
        UnaryChannel channel = new UnaryChannel(collectRecords);
        dispatcher.dispatch(context, channel, "http-" + UUID.randomUUID());
        return answer(channel.response());
    }

    /** Longest the aggregated variant of {@code chat.send} waits for the answer to be closed. */
    private static final Duration AGGREGATED_ANSWER_TIMEOUT = Duration.ofMinutes(10);

    /** Waits for the close of an aggregated chat answer; a timeout leaves the frames that did arrive. */
    private static void awaitClose(UnaryChannel channel) {
        try {
            channel.awaitClose(AGGREGATED_ANSWER_TIMEOUT);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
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
     * id gets a generated one, and an absent user is anonymous, as for the WebSocket ingress. The identity
     * triple keeps the raw header values: the user id is normalized as before, the group and bot ids are
     * carried untouched for the instance's tenant resolution (protocol design v1.16).
     *
     * @param method RPC name
     * @param body request body, may be null
     * @param sessionId session id from the path, may be null
     * @param requestId {@code X-Request-Id}, may be null
     * @param userId {@code X-User-Id}, may be null
     * @param channelId {@code X-Channel-Id}, may be null
     * @param identity raw identity headers of the request, never null
     * @param stream whether the gateway asked for a streamed answer
     * @return the context
     */
    static E2ARequestContext context(String method, Map<String, Object> body, String sessionId, String requestId,
        String userId, String channelId, E2ARequestContext.TenantIdentity identity, boolean stream) {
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
        return new E2ARequestContext(method, params, sessionId, id, user, channel, stream, new LinkedHashMap<>(),
                identity);
    }

    /**
     * Rebuilds the context of a request without identity headers, the form the transport-equivalence tests
     * use: it reads as a WebSocket request, so the instance resolves the personal fixed paths.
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
        return context(method, body, sessionId, requestId, userId, channelId, null, stream);
    }

    /**
     * Collects the identity headers of one request in their raw form. Every HTTP request carries the record,
     * even when all three headers are absent: the instance then computes the key of
     * {@code "default::default::default"}, which is not an error (section 5.15).
     *
     * @param groupId {@code X-Group-Id}, may be null
     * @param botId {@code X-Bot-Id}, may be null
     * @param userId {@code X-User-Id}, may be null
     * @return the raw identity triple
     */
    private static E2ARequestContext.TenantIdentity identity(String groupId, String botId, String userId) {
        return new E2ARequestContext.TenantIdentity(groupId, botId, userId);
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
