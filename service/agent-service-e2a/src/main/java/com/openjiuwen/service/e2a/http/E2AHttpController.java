/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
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

    /** Longest the aggregated variant of {@code chat.send} waits for the answer to be closed. */
    private static final Duration AGGREGATED_ANSWER_TIMEOUT = Duration.ofMinutes(10);

    private static final Logger log = LoggerFactory.getLogger(E2AHttpController.class);

    private final E2ADispatcher dispatcher;
    private final ScheduledExecutorService keepaliveScheduler;
    private final ExecutorService dispatchExecutor;
    private final AtomicInteger pushConnections = new AtomicInteger();

    /**
     * Create the controller without a dispatch pool, running stream bodies on the servlet thread.
     *
     * @param dispatcher the dispatcher
     * @param keepaliveScheduler scheduler that times keepalive comments of streamed answers
     */
    public E2AHttpController(E2ADispatcher dispatcher, ScheduledExecutorService keepaliveScheduler) {
        this(dispatcher, keepaliveScheduler, null);
    }

    /**
     * Create the controller.
     *
     * @param dispatcher the dispatcher
     * @param keepaliveScheduler scheduler that times keepalive comments of streamed answers
     * @param dispatchExecutor pool that runs streamed dispatch bodies off the servlet thread, null to run inline
     */
    public E2AHttpController(E2ADispatcher dispatcher, ScheduledExecutorService keepaliveScheduler,
            ExecutorService dispatchExecutor) {
        this.dispatcher = dispatcher;
        this.keepaliveScheduler = keepaliveScheduler;
        this.dispatchExecutor = dispatchExecutor;
    }

    /**
     * Returns the health answer the gateway polls.
     *
     * @return the health answer the gateway polls
     */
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
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(HttpFrames.invalidJson(unreadable.getMostSpecificCause().getMessage()));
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

    /**
     * Create a session.
     *
     * @param body session parameters
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the new session
     */
    @PostMapping("/sessions")
    public ResponseEntity<Map<String, Object>> createSession(@RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("session.create", body, null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * List the sessions the request may see.
     *
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the session page
     */
    @GetMapping("/sessions")
    public ResponseEntity<Map<String, Object>> listSessions(@RequestHeader(value = "X-Request-Id", required = false)
        String requestId, @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("session.list", Map.of(), null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Read the metadata of a session.
     *
     * @param sessionId session id
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the session metadata
     */
    @GetMapping("/sessions/{session_id}")
    public ResponseEntity<Map<String, Object>> getSession(@PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("session.get_metadata", Map.of(), sessionId, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Rename a session with the new metadata.
     *
     * @param sessionId session id
     * @param body new metadata
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the renamed session
     */
    @PatchMapping("/sessions/{session_id}")
    public ResponseEntity<Map<String, Object>> renameSession(@PathVariable(SESSION_ID) String sessionId,
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("session.rename", body, sessionId, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Delete a session.
     *
     * @param sessionId session id
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the deleted session
     */
    @DeleteMapping("/sessions/{session_id}")
    public ResponseEntity<Map<String, Object>> deleteSession(@PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("session.delete", Map.of(), sessionId, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Read the history of a session.
     *
     * @param sessionId session id
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the session history
     */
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

    /**
     * Gateway's streamed history.get contract. The web UI restores a session with a streamed history request to
     * {@code /sessions/{session_id}/history/stream}; the Python agent server serves it, while the Java server only
     * had the unary {@code /history} alias. Without this route every refresh got a 404, which the gateway turned
     * into {@code chat.error} and the UI showed as an empty history with an unknown-error message.
     *
     * @param sessionId session id
     * @param limit optional page size
     * @param cursor optional cursor key
     * @param pageIdx optional page index
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the SSE stream of history frames
     */
    @GetMapping("/sessions/{session_id}/history/stream")
    public SseEmitter historyStream(@PathVariable(SESSION_ID) String sessionId,
        @RequestParam(value = "limit", required = false) Integer limit,
        @RequestParam(value = "cursor", required = false) String cursor,
        @RequestParam(value = "page_idx", required = false) Integer pageIdx,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (limit != null) {
            params.put("limit", limit);
        }
        if (cursor != null && !cursor.isBlank()) {
            params.put("cursor", cursor);
        }
        if (pageIdx != null) {
            params.put("page_idx", pageIdx);
        }
        E2ARequestContext context = context("history.get", params, sessionId, requestId, userId, channelId,
                identity(groupId, botId, userId), true);
        SseEmitter emitter = new SseEmitter(0L);
        SseChannel channel = new SseChannel(emitter, keepaliveScheduler);
        channel.start();
        dispatchStream(context, channel);
        return emitter;
    }

    /**
     * Interrupt the running turn of a session.
     *
     * @param sessionId session id
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the interrupt result
     */
    @PostMapping("/chat/{session_id}/actions/interrupt")
    public ResponseEntity<Map<String, Object>> interrupt(@PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("chat.interrupt", Map.of(), sessionId, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Store the model the user picked for a session.
     *
     * @param body carries {@code model_selection}, the model the user picked for the session
     * @param sessionId session id
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the stored selection
     */
    @PostMapping("/sessions/{session_id}/actions/selection")
    public ResponseEntity<Map<String, Object>> setSessionSelection(
        @RequestBody(required = false) Map<String, Object> body,
        @PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("session.selection.set", body == null ? Map.of() : body, sessionId, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * List the projects of the work mode.
     *
     * @param body project filters
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the projects of the work mode
     */
    @GetMapping("/projects")
    public ResponseEntity<Map<String, Object>> listProjects(@RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.list", orEmpty(body), null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Create a project.
     *
     * @param body project parameters
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the created project
     */
    @PostMapping("/projects")
    public ResponseEntity<Map<String, Object>> createProject(@RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.create", orEmpty(body), null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * List the pinned sessions, empty in phase one.
     *
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the pinned sessions, empty in phase one
     */
    @GetMapping("/projects/pinned-sessions")
    public ResponseEntity<Map<String, Object>> listPinnedSessions(
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.pinned_sessions", Map.of(), null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Restore a project that was removed.
     *
     * @param body the removal to undo, carrying {@code project_id}
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the restored project
     */
    @PostMapping("/projects/actions/restore")
    public ResponseEntity<Map<String, Object>> restoreProject(
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.restore", orEmpty(body), null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Resolve a cron job's project binding.
     *
     * @param body binding query, carrying {@code work_mode}, {@code project_id} or {@code project_dir}
     * @param headers the request headers; the correlation, user, group, bot and channel ids are read from them
     * @return the resolved project binding
     */
    @PostMapping("/projects/actions/resolve-cron-binding")
    public ResponseEntity<Map<String, Object>> resolveCronProjectBinding(
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader HttpHeaders headers) {
        return unary("project.cron.resolve_binding", orEmpty(body), null, headers, false);
    }

    /**
     * Read the metadata of a project.
     *
     * @param projectId project id
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the project metadata
     */
    @GetMapping("/projects/{project_id}")
    public ResponseEntity<Map<String, Object>> getProject(@PathVariable(PROJECT_ID) String projectId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.info", Map.of(PROJECT_ID, projectId), null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * List the sessions of a project.
     *
     * @param projectId project id
     * @param body paging parameters
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the sessions of the project
     */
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
        return unary("project.get_sessions", params, null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * List the cron execution sessions of a project.
     *
     * @param projectId project id
     * @param cronId optional cron job id filter
     * @param limit optional page size
     * @param offset optional page offset
     * @param headers the request headers; the correlation, user, group, bot and channel ids are read from them
     * @return the cron execution sessions of the project
     */
    @GetMapping("/projects/{project_id}/cron-sessions")
    public ResponseEntity<Map<String, Object>> listProjectCronSessions(@PathVariable(PROJECT_ID) String projectId,
        @RequestParam(value = "cron_id", required = false) String cronId,
        @RequestParam(value = "limit", required = false) String limit,
        @RequestParam(value = "offset", required = false) String offset,
        @RequestHeader HttpHeaders headers) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put(PROJECT_ID, projectId);
        if (cronId != null) {
            params.put("cron_id", cronId);
        }
        if (limit != null) {
            params.put("limit", limit);
        }
        if (offset != null) {
            params.put("offset", offset);
        }
        return unary("project.get_cron_sessions", params, null, headers, false);
    }

    /**
     * Delete the execution sessions of a cron job.
     *
     * @param cronId cron job id whose execution sessions are deleted
     * @param headers the request headers; the correlation, user, group, bot and channel ids are read from them
     * @return the per-session deletion results
     */
    @DeleteMapping("/cron/{cron_id}/sessions")
    public ResponseEntity<Map<String, Object>> deleteCronSessions(
        @PathVariable("cron_id") String cronId,
        @RequestHeader HttpHeaders headers) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("cron_id", cronId);
        return unary("cron.sessions.delete", params, null, headers, false);
    }

    /**
     * Pin or unpin a project.
     *
     * @param projectId project id
     * @param body the pin flag, carrying {@code pinned}
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the pinned or unpinned project
     */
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
        return unary("project.pin", params, null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Rename a project with the new metadata.
     *
     * @param projectId project id
     * @param body new metadata, carrying {@code name}
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the renamed project
     */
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
        return unary("project.rename", params, null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Remove a project.
     *
     * @param projectId project id
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the removed project
     */
    @DeleteMapping("/projects/{project_id}")
    public ResponseEntity<Map<String, Object>> removeProject(@PathVariable(PROJECT_ID) String projectId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("project.remove", Map.of(PROJECT_ID, projectId), null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Returns an empty map for a missing request body, so a bodyless call reads as empty params.
     *
     * @param body the request body, may be {@code null}
     * @return the body, or an empty map when the body is missing
     */
    private static Map<String, Object> orEmpty(Map<String, Object> body) {
        return body == null ? Map.of() : body;
    }

    /**
     * Install an agent template package.
     *
     * @param templateId the agent template package
     * @param body optional version and other install parameters
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the installed package id and version
     */
    @PostMapping("/agent-templates/{template_id}/actions/install")
    public ResponseEntity<Map<String, Object>> installAgentTemplate(
        @PathVariable("template_id") String templateId,
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        Map<String, Object> params = new java.util.LinkedHashMap<>(orEmpty(body));
        params.put("name", templateId);
        return unary("agent_templates.install", params, null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Uninstall an agent template package.
     *
     * @param templateId the agent template package
     * @param body optional uninstall parameters
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the uninstalled package id and version
     */
    @PostMapping("/agent-templates/{template_id}/actions/uninstall")
    public ResponseEntity<Map<String, Object>> uninstallAgentTemplate(
        @PathVariable("template_id") String templateId,
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        Map<String, Object> params = new java.util.LinkedHashMap<>(orEmpty(body));
        params.put("name", templateId);
        return unary("agent_templates.uninstall", params, null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * List the agent templates the request may see.
     *
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the agent templates the request may see
     */
    @GetMapping("/agent-templates")
    public ResponseEntity<Map<String, Object>> listAgentTemplates(
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("agent_templates.list", Map.of(), null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Show the card of an agent template.
     *
     * @param templateId the agent template package
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the template card
     */
    @GetMapping("/agent-templates/{template_id}")
    public ResponseEntity<Map<String, Object>> showAgentTemplate(
        @PathVariable("template_id") String templateId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("agent_templates.show", Map.of("name", templateId), null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * List the files of an agent template package.
     *
     * @param templateId the agent template package
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the file tree
     */
    @GetMapping("/agent-templates/{template_id}/files")
    public ResponseEntity<Map<String, Object>> listAgentTemplateFiles(
        @PathVariable("template_id") String templateId,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("agent_templates.file.list", Map.of("name", templateId), null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Read one file of an agent template package.
     *
     * @param templateId the agent template package
     * @param path the file inside the package
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the file preview
     */
    @GetMapping("/agent-templates/{template_id}/files/content")
    public ResponseEntity<Map<String, Object>> readAgentTemplateFile(
        @PathVariable("template_id") String templateId,
        @RequestParam(value = "path", required = false) String path,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("agent_templates.file.read", workspaceParams("name", templateId, "path", path), null,
                requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /**
     * The query parameters of a workspace call; a parameter the request omitted stays out of the params.
     *
     * @param keyValues the names and values of the parameters, alternating
     * @return the parameters that carry a value
     */
    private static Map<String, Object> workspaceParams(Object... keyValues) {
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        for (int index = 0; index + 1 < keyValues.length; index += 2) {
            if (keyValues[index + 1] != null && !String.valueOf(keyValues[index + 1]).isEmpty()) {
                params.put(String.valueOf(keyValues[index]), keyValues[index + 1]);
            }
        }
        return params;
    }

    /**
     * List a directory of the workspace.
     *
     * @param relativePath the directory relative to the tenant profile
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the directory listing
     */
    @GetMapping("/workspace/tree")
    public ResponseEntity<Map<String, Object>> workspaceTree(
        @RequestParam(value = "relative_path", required = false) String relativePath,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("workspace.tree", workspaceParams("relative_path", relativePath), null, requestId, userId,
                channelId, identity(groupId, botId, userId), false);
    }

    /**
     * Read the bytes the workspace profile uses.
     *
     * @param forceRefresh {@code 1} measures the profile before answering
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the bytes the profile uses
     */
    @GetMapping("/workspace/usage")
    public ResponseEntity<Map<String, Object>> workspaceUsage(
        @RequestParam(value = "force_refresh", required = false) String forceRefresh,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("workspace.usage", workspaceParams("force_refresh", forceRefresh), null, requestId, userId,
                channelId, identity(groupId, botId, userId), false);
    }

    /**
     * Read a small preview of a workspace file.
     *
     * @param relativePath the file to preview
     * @param maxBytes the most bytes the preview returns
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the preview
     */
    @GetMapping("/workspace/preview")
    public ResponseEntity<Map<String, Object>> workspacePreview(
        @RequestParam(value = "relative_path", required = false) String relativePath,
        @RequestParam(value = "max_bytes", required = false) String maxBytes,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("workspace.preview", workspaceParams("relative_path", relativePath, "max_bytes", maxBytes),
                null, requestId, userId, channelId, identity(groupId, botId, userId), false);
    }

    /**
     * Delete workspace entries.
     *
     * @param body the deletion, carrying {@code relative_paths}
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the per-path results and the usage after the deletion
     */
    @DeleteMapping("/workspace/entries")
    public ResponseEntity<Map<String, Object>> deleteWorkspaceEntries(
        @RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("workspace.entries.delete", orEmpty(body), null, requestId, userId, channelId,
                identity(groupId, botId, userId), false);
    }

    /**
     * Download a workspace file, or a directory as a zip archive.
     *
     * @param relativePath the file, or the directory that is downloaded as a zip archive
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return the content in base64
     */
    @GetMapping("/workspace/download")
    public ResponseEntity<Map<String, Object>> downloadWorkspaceEntry(
        @RequestParam(value = "relative_path", required = false) String relativePath,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return unary("workspace.download", workspaceParams("relative_path", relativePath), null, requestId, userId,
                channelId, identity(groupId, botId, userId), false);
    }

    /**
     * Reads the A4P configuration.
     *
     * @param headers the request headers; the correlation, user, group, bot and channel ids are read from them
     * @return the A4P configuration answer
     */
    @GetMapping("/a4p/config")
    public ResponseEntity<Map<String, Object>> a4pConfigGet(@RequestHeader HttpHeaders headers) {
        return unary("a4p.config.get", Map.of(), null, headers, false);
    }

    /**
     * Updates the A4P configuration.
     *
     * @param body body carrying {@code enabled}
     * @param headers the request headers; the correlation, user, group, bot and channel ids are read from them
     * @return the updated A4P configuration answer
     */
    @PutMapping("/a4p/config")
    public ResponseEntity<Map<String, Object>> a4pConfigUpdate(
            @RequestBody(required = false) Map<String, Object> body, @RequestHeader HttpHeaders headers) {
        return unary("a4p.config.update", orEmpty(body), null, headers, false);
    }

    /**
     * Queries the pending A4P authorization of a session.
     *
     * @param sessionId session id query parameter
     * @param headers the request headers; the correlation, user, group, bot and channel ids are read from them
     * @return the pending authorization answer
     */
    @GetMapping("/a4p/authorization/pending")
    public ResponseEntity<Map<String, Object>> a4pAuthorizationPending(
            @RequestParam(value = "session_id", required = false) String sessionId,
            @RequestHeader HttpHeaders headers) {
        return unary("a4p.authorization.pending", Map.of(), sessionId, headers, false);
    }

    /**
     * Completes an A4P authorization.
     *
     * @param body body carrying {@code requestId}
     * @param headers the request headers; the correlation, user, group, bot and channel ids are read from them
     * @return the completion answer
     */
    @PostMapping("/a4p/authorization/actions/complete")
    public ResponseEntity<Map<String, Object>> a4pAuthorizationComplete(
            @RequestBody(required = false) Map<String, Object> body, @RequestHeader HttpHeaders headers) {
        return unary("a4p.authorization.complete", orEmpty(body), sessionIdOf(body).orElse(null), headers, false);
    }

    /**
     * Rejects an A4P authorization.
     *
     * @param body body carrying {@code requestId} and optional {@code reason}
     * @param headers the request headers; the correlation, user, group, bot and channel ids are read from them
     * @return the rejection answer
     */
    @PostMapping("/a4p/authorization/actions/reject")
    public ResponseEntity<Map<String, Object>> a4pAuthorizationReject(
            @RequestBody(required = false) Map<String, Object> body, @RequestHeader HttpHeaders headers) {
        return unary("a4p.authorization.reject", orEmpty(body), sessionIdOf(body).orElse(null), headers, false);
    }

    /**
     * Re-prepares an A4P authorization with a selected subset of actions.
     *
     * @param body body carrying {@code requestId} and {@code selectedActionIndexes}
     * @param headers the request headers; the correlation, user, group, bot and channel ids are read from them
     * @return the reprepare answer
     */
    @PostMapping("/a4p/authorization/actions/reprepare")
    public ResponseEntity<Map<String, Object>> a4pAuthorizationReprepare(
            @RequestBody(required = false) Map<String, Object> body, @RequestHeader HttpHeaders headers) {
        return unary("a4p.authorization.reprepare", orEmpty(body), sessionIdOf(body).orElse(null), headers, false);
    }

    private static Optional<String> sessionIdOf(Map<String, Object> body) {
        if (body == null || body.get("session_id") == null) {
            return Optional.empty();
        }
        String value = String.valueOf(body.get("session_id")).strip();
        return value.isEmpty() ? Optional.empty() : Optional.of(value);
    }

    /**
     * Send a chat message.
     *
     * @param body chat parameters
     * @param accept {@code Accept} header, selects the streamed variant
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return a stream of events, or the final answer
     */
    @PostMapping("/chat/completions")
    public Object chat(@RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "Accept", required = false) String accept,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        String sessionId = text(body == null ? null : body.get(SESSION_ID));
        return doChat("chat.send", body, sessionId, accept, requestId, userId, groupId, botId, channelId);
    }

    /**
     * Deliver the answers of the user to the pending approvals of a session.
     *
     * @param body the approval answers ({@code answers}, optional {@code source}/{@code interrupt_id})
     * @param sessionId session id (path)
     * @param accept {@code Accept} header, selects the streamed variant
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return a stream of events, or the final answer
     */
    @PostMapping("/chat/{session_id}/actions/answer")
    public Object chatUserAnswer(@RequestBody(required = false) Map<String, Object> body,
        @PathVariable(SESSION_ID) String sessionId,
        @RequestHeader(value = "Accept", required = false) String accept,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        return doChat("chat.user_answer", body, sessionId, accept, requestId, userId, groupId, botId, channelId);
    }

    /**
     * Resume the interrupted execution of a session.
     *
     * @param body resume parameters
     * @param accept {@code Accept} header, selects the streamed variant
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return a stream of events, or the final answer
     */
    @PostMapping("/chat/resume")
    public Object chatResume(@RequestBody(required = false) Map<String, Object> body,
        @RequestHeader(value = "Accept", required = false) String accept,
        @RequestHeader(value = "X-Request-Id", required = false) String requestId,
        @RequestHeader(value = "X-User-Id", required = false) String userId,
        @RequestHeader(value = "X-Group-Id", required = false) String groupId,
        @RequestHeader(value = "X-Bot-Id", required = false) String botId,
        @RequestHeader(value = "X-Channel-Id", required = false) String channelId) {
        String sessionId = text(body == null ? null : body.get(SESSION_ID));
        return doChat("chat.resume", body, sessionId, accept, requestId, userId, groupId, botId, channelId);
    }

    /**
     * Shared ingress of {@code chat.send} / {@code chat.user_answer} / {@code chat.resume}: all three continue an
     *        execution through the dispatcher's {@code chat()} flow, the only difference being the method tag.
     *
     * @param method the E2A method tag that tells the three calls apart
     * @param body the chat parameters
     * @param sessionId the session the message belongs to
     * @param accept the {@code Accept} header, selects the streamed variant
     * @param requestId correlation id header
     * @param userId user id header
     * @param groupId group id header for the tenant key
     * @param botId bot id header for the tenant key
     * @param channelId channel id header
     * @return a stream of events, or the final answer
     */
    private Object doChat(String method, Map<String, Object> body, String sessionId, String accept,
            String requestId, String userId, String groupId, String botId, String channelId) {
        boolean isStream = accept != null && accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE);
        E2ARequestContext context = context(method, body, sessionId, requestId, userId, channelId,
                identity(groupId, botId, userId), isStream);
        if (!isStream) {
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
        dispatchStream(context, channel);
        return emitter;
    }

    /**
     * Start a streamed dispatch on the HTTP dispatch pool. Spring MVC only commits the SSE response headers when the
     *       controller returns the emitter. Running the dispatch on the servlet thread would buffer every frame inside
     *       the emitter until the whole execution finished.
     *
     * @param context the request context that is dispatched
     * @param channel the channel that carries the stream to the client
     */
    private void dispatchStream(E2ARequestContext context, SseChannel channel) {
        String connectionId = "http-" + UUID.randomUUID();
        Runnable dispatchTask = () -> {
            try {
                dispatcher.dispatch(context, channel, connectionId);
            } catch (RuntimeException failure) {
                log.warn("stream dispatch failed, request_id={}", context.requestId(), failure);
                channel.send(E2AResponse.error(context.requestId(), E2AConstants.CODE_INTERNAL_ERROR,
                        "stream dispatch failed", context.channel()));
                channel.close();
            }
        };
        if (dispatchExecutor == null) {
            dispatchTask.run();
        } else {
            try {
                dispatchExecutor.execute(dispatchTask);
            } catch (RejectedExecutionException rejected) {
                log.warn("HTTP dispatch pool saturated, request_id={}", context.requestId());
                channel.send(E2AResponse.error(context.requestId(), E2AConstants.CODE_SERVER_BUSY,
                        "too many requests in flight", context.channel()));
                channel.close();
            }
        }
    }

    /**
     * Dispatches a unary call whose correlation, user, channel and identity headers are read from the request
     * headers, so an endpoint needs one header parameter instead of five.
     *
     * @param method the E2A method tag
     * @param body the request parameters, may be {@code null}
     * @param sessionId session id from the path, may be {@code null}
     * @param headers the request headers that carry the correlation, user, channel and identity ids
     * @param shouldCollectRecords whether the handler's records are collected
     * @return the answer of the handler
     */
    private ResponseEntity<Map<String, Object>> unary(String method, Map<String, Object> body, String sessionId,
            HttpHeaders headers, boolean shouldCollectRecords) {
        return unary(method, body, sessionId, header(headers, "X-Request-Id"), header(headers, "X-User-Id"),
                header(headers, "X-Channel-Id"), identity(headers), shouldCollectRecords);
    }

    private ResponseEntity<Map<String, Object>> unary(String method, Map<String, Object> body, String sessionId,
            String requestId, String userId, String channelId, E2ARequestContext.TenantIdentity identity,
            boolean shouldCollectRecords) {
        E2ARequestContext context = context(method, body, sessionId, requestId, userId, channelId, identity, false);
        UnaryChannel channel = new UnaryChannel(shouldCollectRecords);
        dispatcher.dispatch(context, channel, "http-" + UUID.randomUUID());
        return answer(channel.response());
    }

    /**
     * Waits for the close of an aggregated chat answer; a timeout leaves the frames that did arrive.
     *
     * @param channel the channel whose close is awaited
     */
    private static void awaitClose(UnaryChannel channel) {
        try {
            channel.awaitClose(AGGREGATED_ANSWER_TIMEOUT);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Wrap the frame a unary handler produced into the body the gateway reads.
     *
     * @param response the frame a unary handler produced
     * @return the body the gateway reads
     */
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
     * carried untouched for the instance's tenant resolution (protocol design v1.16). The enterprise headers
     * the gateway attaches travel in the metadata under the names the Python kernel uses.
     *
     * @param method RPC name
     * @param body request body, may be null
     * @param sessionId session id from the path, may be null
     * @param requestId {@code X-Request-Id}, may be null
     * @param userId {@code X-User-Id}, may be null
     * @param channelId {@code X-Channel-Id}, may be null
     * @param identity raw identity headers of the request, never null
     * @param isStream whether the gateway asked for a streamed answer
     * @return the context
     */
    static E2ARequestContext context(String method, Map<String, Object> body, String sessionId, String requestId,
        String userId, String channelId, E2ARequestContext.TenantIdentity identity, boolean isStream) {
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
        return new E2ARequestContext(method, params, sessionId, id, user, channel, isStream,
                enterpriseMetadata(currentRequest(), identity), identity);
    }

    /**
     * The servlet request of the calling thread, null outside a servlet exchange.
     *
     * <p>The {@code DispatcherServlet} populates the request context around every controller call, so a
     * production request always finds it. Tests that build the controller without a web application, or that
     * call the builders directly, find none and answer without enterprise metadata.
     *
     * @return the current request, null when there is none
     */
    private static HttpServletRequest currentRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
    }

    /**
     * Collects the enterprise headers of the request into the metadata keys the Python kernel reads.
     *
     * <p>The keys follow the Python HTTP ingress ({@code jiuwenswarm/server/agent_http_routes.py}): the
     * internal routing fields and the agent display identity land flat or nested, the cron fields keep their
     * names, and the expert package list stays the raw header value for now — the experts feature decodes it
     * when it arrives. A header that is absent or blank contributes nothing, so a personal-edition request
     * carries none of these keys.
     *
     * @param request the servlet request, null outside a servlet exchange
     * @param identity the raw identity triple of the request, may be null
     * @return the metadata entries, empty when nothing is present
     */
    static Map<String, Object> enterpriseMetadata(HttpServletRequest request,
            E2ARequestContext.TenantIdentity identity) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        Map<String, Object> routing = new LinkedHashMap<>();
        putIfPresent(routing, "group_id", identity == null ? null : identity.groupId());
        putIfPresent(routing, "bot_id", identity == null ? null : identity.botId());
        putIfPresent(routing, "gateway_id", header(request, "X-Gateway-Id"));
        if (!routing.isEmpty()) {
            metadata.put("routing", routing);
        }
        putIfPresent(metadata, "service_id", header(request, "X-Service-Id"));
        putIfPresent(metadata, "agent_id", header(request, "X-Agent-Id"));
        putIfPresent(metadata, "workspace_key", header(request, "X-Workspace-Key"));
        Map<String, Object> agentIdentity = new LinkedHashMap<>();
        putIfPresent(agentIdentity, "agent_id", header(request, "X-Agent-Identity-Id"));
        putIfPresent(agentIdentity, "runtime_template_id", header(request, "X-Runtime-Template-Id"));
        putIfPresent(agentIdentity, "agent_template_id", header(request, "X-Agent-Template-Id"));
        if (!agentIdentity.isEmpty()) {
            metadata.put("agent_identity", agentIdentity);
        }
        putIfPresent(metadata, "targets", header(request, "X-Cron-Targets"));
        putIfPresent(metadata, "cron", header(request, "X-Cron-Meta"));
        putIfPresent(metadata, "expert_packages", header(request, "X-Jiuwenswarm-Expert-Packages"));
        return metadata;
    }

    /**
     * Returns the header value, {@code null} when the request is {@code null} or the header is absent or blank.
     *
     * @param request the request that carries the header, may be {@code null}
     * @param name the name of the header
     * @return the header value, {@code null} when the request is {@code null} or the header is absent or blank
     */
    private static String header(HttpServletRequest request, String name) {
        if (request == null) {
            return null;
        }
        String value = request.getHeader(name);
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * Returns the header value, {@code null} when the headers are {@code null} or the header is absent or blank.
     *
     * @param headers the request headers, may be {@code null}
     * @param name the name of the header
     * @return the header value, {@code null} when absent or blank
     */
    private static String header(HttpHeaders headers, String name) {
        String value = headers == null ? null : headers.getFirst(name);
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * Puts a non-null, non-blank value under the key; blank strings and absent values contribute nothing.
     *
     * @param target the map that receives the value
     * @param key the key the value is put under
     * @param value the value that is put, when it is non-null and non-blank
     */
    private static void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (value instanceof String text && text.isBlank()) {
            return;
        }
        if (value != null) {
            target.put(key, value);
        }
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
     * @param isStream whether the gateway asked for a streamed answer
     * @return the context
     */
    static E2ARequestContext context(String method, Map<String, Object> body, String sessionId, String requestId,
        String userId, String channelId, boolean isStream) {
        return context(method, body, sessionId, requestId, userId, channelId, null, isStream);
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

    /**
     * Collects the identity headers of one request in their raw form.
     *
     * @param headers the request headers
     * @return the raw identity triple
     */
    private static E2ARequestContext.TenantIdentity identity(HttpHeaders headers) {
        return identity(header(headers, "X-Group-Id"), header(headers, "X-Bot-Id"), header(headers, "X-User-Id"));
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
