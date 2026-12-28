/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.e2a.bridge.ChunkEventMapper;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.adapters.agentcore.harness.event.HarnessChunkEventMapper;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpUnavailableException;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import com.openjiuwen.service.server.session.HistoryRecord;
import com.openjiuwen.service.server.session.SessionContextUsage;
import com.openjiuwen.service.server.session.SessionMetadata;
import com.openjiuwen.service.server.session.SessionStore;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * One {@code chat.send} execution: the observer that routes the agent's results, and the terminal transitions
 * that close the stream and persist the turn.
 *
 * <p>The dispatcher owns frame numbering, session mutual exclusion and the pending-approval gate; this class
 * owns everything that is specific to one turn: the event mapper, the visible-event forwarding, the three ways
 * an execution can end (complete, fail, pause for approval) and the history records each of them writes.
 *
 * <p>An instance is created per request and must be used from one thread at a time; the observer methods are
 * synchronized because the agent may emit from several threads.
 *
 * @since 2026-12-18
 */
final class ChatExecution {
    private static final Logger log = LoggerFactory.getLogger(ChatExecution.class);

    /** Code of the Python kernel for a connector of the administrator that the user selected and that is broken. */
    static final String CODE_PRESET_UNAVAILABLE = "enterprise_preset_mcp_unavailable";

    /** Code of the error of a turn that needed an approval and could not ask for it. */
    static final String CODE_APPROVAL_IMPOSSIBLE = "APPROVAL_IMPOSSIBLE";
    private static final String TERMINAL_COMPLETE = "complete";
    private static final String TERMINAL_CANCELLED = "cancelled";
    private static final String TERMINAL_ERROR = "error";
    private static final String EVENT_CONTEXT_USAGE = "context.usage";
    private static final String EVENT_PROCESSING_STATUS = "chat.processing_status";

    private final String sessionId;
    private final String requestId;
    private final String channel;
    private final SessionStore store;
    private final ServeOrchestrator orchestrator;
    private final ChunkEventMapper mapper;
    private final ResponseChannel outbound;
    private final Consumer<ChatExecution> onPaused;
    private final boolean isResumed;
    private final boolean isEnterprise;
    private final AtomicBoolean terminal = new AtomicBoolean();

    /** Fields of the error event that replace the general ones. */
    private volatile Map<String, Object> errorDetails = Map.of();
    private volatile PendingInteraction pendingInteraction;
    private volatile long runtimeStateRevision;

    /**
     * Creates the execution.
     *
     * @param sessionId session the request belongs to
     * @param requestId request identifier
     * @param channel ingress name echoed in the frames
     * @param store session storage
     * @param orchestrator the SDK orchestrator that drives the turn; it acquires the agent of this request
     *                     from the routing handler and releases it when the turn ends
     * @param mapper event mapper of this request
     * @param outbound channel the frames are written to
     * @param isResumed whether this request resumes a paused approval
     * @param isEnterprise whether the session belongs to the enterprise edition, which decides the choices an
     *                   approval offers
     * @param onPaused receives this execution when it pauses on an approval, so the caller can record the
     *                  pending interaction and resume it with the next request; null when nobody can answer, a
     *                  tool call that needs an approval then fails the execution
     */
    ChatExecution(String sessionId, String requestId, String channel, SessionStore store,
            ServeOrchestrator orchestrator,
            ChunkEventMapper mapper, ResponseChannel outbound, boolean isResumed, boolean isEnterprise,
            Consumer<ChatExecution> onPaused) {
        this.sessionId = sessionId;
        this.requestId = requestId;
        this.channel = channel;
        this.store = store;
        this.orchestrator = orchestrator;
        this.mapper = mapper;
        this.outbound = outbound;
        this.isResumed = isResumed;
        this.isEnterprise = isEnterprise;
        this.onPaused = onPaused;
    }

    /**
     * Returns the request identifier.
     *
     * @return the request identifier
     */
    String requestId() {
        return requestId;
    }

    /**
     * Returns whether this execution resumes a paused approval.
     *
     * @return whether this execution resumes a paused approval
     */
    boolean isResume() {
        return isResumed;
    }

    /**
     * Returns the interaction this execution paused on, {@code null} unless it paused.
     *
     * @return the interaction this execution paused on, {@code null} unless it paused
     */
    PendingInteraction pendingInteraction() {
        return pendingInteraction;
    }

    /**
     * Returns whether a terminal transition already happened.
     *
     * @return whether a terminal transition already happened
     */
    boolean isTerminal() {
        return terminal.get();
    }

    /**
     * Runs the turn on the calling thread. Returns once the agent has finished or the execution has ended
     * for another reason; the frames were sent meanwhile.
     *
     * <p>The turn is started through the SDK orchestrator rather than the agent directly, so that admission,
     * stream registration and cancellation run the same way as for every other ingress of the SDK. The
     * orchestrator acquires the agent of this request from the routing handler and releases it in its own
     * {@code finally} block, whether this method returns normally or throws.
     *
     * <p>The turn has always ended when this method returns, and the thread carries no interrupt meant for it.
     *
     * @param request the serve request
     */
    void run(ServeRequest request) {
        try {
            orchestrator.streamQuery(request, observer());
            // The orchestrator returns without a terminal call when the turn was cancelled before the agent ran, by the
            // user or by the drain at shutdown. Ending it here keeps the session from staying in processing.
            finish(true, null);
        } catch (CancellationException cancelled) {
            log.info("chat cancelled before the agent ran, session_id={} request_id={}", sessionId, requestId);
            finish(true, null);
        } catch (RuntimeException error) {
            log.warn("chat failed, session_id={} request_id={}", sessionId, requestId, error);
            fail(error);
        } finally {
            // An interrupt that arrived after the end was recorded must not reach the next task of this thread.
            clearInterrupt();
        }
    }

    /**
     * Ends the turn after a failure. What fails after the user cancelled is a consequence of that, not an error.
     *
     * @param error the failure
     */
    private void fail(Throwable error) {
        if (outbound.isCancelled()) {
            finish(true, null);
        } else {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof McpUnavailableException unavailable && unavailable.isPreset()) {
                    // The WebUI switches these connectors off in the conversation, as with the Python kernel.
                    errorDetails = Map.of("code", CODE_PRESET_UNAVAILABLE, "mcp_names", unavailable.names());
                }
            }
            finish(false, error.getMessage());
        }
    }

    private QueryStreamObserver observer() {
        return new QueryStreamObserver() {
            @Override
            public synchronized void onNext(QueryChunk chunk) {
                if (terminal.get() || outbound.isCancelled()) {
                    return;
                }
                Object data = chunk.getData();
                try {
                    if (data instanceof Map<?, ?> map && "permission.awaiting".equals(map.get("type"))
                            && isInteractiveInterrupt(data)) {
                        pause(map);
                    } else if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())) {
                        if (isInteractiveInterrupt(data)) {
                            pause(data);
                        } else {
                            finish(true, null);
                        }
                    } else if (QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
                        finish(false, extractError(data));
                    } else {
                        mapper.visibleEvents(chunk).forEach(ChatExecution.this::send);
                    }
                } catch (RuntimeException error) {
                    finish(false, error.getMessage());
                }
            }

            @Override
            public void onError(Throwable error) {
                fail(error == null ? new IllegalStateException("Agent stream failed") : error);
            }

            @Override
            public void onComplete() {
                finish(outbound.isCancelled(), null);
            }

            @Override
            public boolean isCancelled() {
                return terminal.get() || outbound.isCancelled();
            }
        };
    }

    /**
     * Closes the stream and persists the turn. Exactly one of the terminal transitions runs; later calls
     * are ignored.
     *
     * @param isCancelledRequested whether the gateway interrupted the request
     * @param error failure text, null on success
     */
    void finish(boolean isCancelledRequested, String error) {
        if (!terminal.compareAndSet(false, true)) {
            return;
        }
        clearInterrupt();
        mapper.closePendingTools(isCancelledRequested).forEach(this::send);
        boolean isFailed = error != null && !error.isBlank();
        if (isFailed) {
            Map<String, Object> event = new LinkedHashMap<>(
                    mapper.errorEvent(E2AConstants.CODE_AGENT_STREAM_ERROR, error));
            event.putAll(errorDetails);
            send(event);
        } else {
            mapper.fallbackUsageEvent().ifPresent(this::send);
        }
        // The status comes last: the enterprise gateway ends its event stream there, and an answer after it is lost.
        send(mapper.finalEvent(isCancelledRequested));
        sendTerminal(processingStatusEvent());
        persistAssistant(isCancelledRequested, isFailed ? error : null);
    }

    /**
     * Ends the stream with the approval question and keeps the interaction pending for the resume request.
     * The turn is not over, so no processing status is sent: the WebUI keeps the session in processing
     * until the resumed turn ends.
     *
     * @param interruptData the interrupt data of the execution
     */
    void pause(Object interruptData) {
        if (onPaused == null) {
            errorDetails = Map.of("code", CODE_APPROVAL_IMPOSSIBLE);
            finish(false, "An approval is required, which nobody can give here, for tool: "
                    + PendingInteraction.from(interruptData, mapper, requestId).toolName());
            return;
        }
        if (!terminal.compareAndSet(false, true)) {
            return;
        }
        clearInterrupt();
        PendingInteraction pending = PendingInteraction.from(interruptData, mapper, requestId);
        this.pendingInteraction = pending;
        sendTerminal(pending.visibleEvent(isEnterprise));
        try {
            persistToolEvents();
            store.markProcessing(sessionId, false);
        } finally {
            onPaused.accept(this);
        }
    }

    /**
     * Clears the interrupt that stopped this turn. The session store locks a file, which fails on an interrupted
     * thread, and the session would then stay in processing.
     */
    private static void clearInterrupt() {
        Thread.interrupted();
    }

    private void send(Map<String, Object> event) {
        enrich(event);
        persistContextUsage(event);
        outbound.send(E2AResponse.chunk(requestId, event, channel, 0));
    }

    private void sendTerminal(Map<String, Object> event) {
        enrich(event);
        outbound.send(E2AResponse.complete(requestId, event, channel, true, 0));
        outbound.close();
    }

    /**
     * Records the execution state version this turn was accepted under. The frame that ends the turn
     * carries it: the WebUI only accepts a {@code chat.processing_status} frame whose version is higher than
     * the last one it applied, and drops a frame without a version. Without it a finished turn leaves the
     * session shown as processing.
     *
     * @param revision version the session reached when this turn was accepted
     */
    void accept(long revision) {
        this.runtimeStateRevision = revision;
    }

    /**
     * Builds the event that tells the WebUI the turn is no longer processing. It is the terminal frame, after
     * {@code chat.final}, in the order of the Python kernel: the WebUI only updates the session's processing
     * state from this event, and
     * the personal gateway forwards it for a {@code chat.send} but never synthesizes it, so a turn that ends
     * without it leaves the session shown as processing. The version is written at the top level and under
     * {@code metadata}, the two places the WebUI reads it from.
     *
     * <p>The start of the turn is not announced the same way: the WebUI marks the session as processing
     * itself when it sends the message.
     *
     * @return the processing status event
     */
    private Map<String, Object> processingStatusEvent() {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", EVENT_PROCESSING_STATUS);
        event.put("is_processing", false);
        event.put("is_complete", true);
        if (runtimeStateRevision > 0) {
            event.put(SessionMetadata.KEY_RUNTIME_STATE_REVISION, runtimeStateRevision);
            event.put("metadata", Map.of(SessionMetadata.KEY_RUNTIME_STATE_REVISION, runtimeStateRevision));
        }
        return event;
    }

    private void enrich(Map<String, Object> payload) {
        payload.put("session_id", sessionId);
        payload.put("request_id", requestId);
        payload.put("stream_id", requestId);
    }

    private void persistContextUsage(Map<String, Object> event) {
        if (!EVENT_CONTEXT_USAGE.equals(event.get("event_type"))) {
            return;
        }
        try {
            store.saveContextUsage(sessionId, SessionContextUsage.fromMap(event));
        } catch (RuntimeException error) {
            log.warn("persist context usage failed, session_id={} msg={}", sessionId, error.getMessage());
        }
    }

    private void persistAssistant(boolean isCancelledRequested, String error) {
        String status = isCancelledRequested ? TERMINAL_CANCELLED : error == null ? TERMINAL_COMPLETE : TERMINAL_ERROR;
        try {
            persistToolEvents();
            Map<String, Object> terminalDetails = new LinkedHashMap<>();
            terminalDetails.put("stream_id", requestId);
            terminalDetails.put("sequence", mapper.toolEvents().size() + 1);
            terminalDetails.put("cancelled", isCancelledRequested);
            if (error != null) {
                terminalDetails.put("error", error);
            }
            store.appendHistory(sessionId, HistoryRecord.assistant(requestId, channel, mapper.text(), now(),
                    status, mapper.pendingReasoning(), mapper.reasoningUpdatedAt(), terminalDetails));
        } finally {
            try {
                store.markProcessing(sessionId, false);
            } catch (RuntimeException ignored) {
                // Preserve the original stream result when best-effort metadata cleanup fails.
            }
        }
    }

    private void persistToolEvents() {
        int ordinal = 0;
        for (Map<String, Object> event : mapper.toolEvents()) {
            Map<String, Object> persisted = new LinkedHashMap<>(event);
            persisted.put("stream_id", requestId);
            persisted.put("sequence", ordinal + 1);
            store.appendHistory(sessionId, HistoryRecord.toolEvent(requestId, channel, persisted, ordinal++));
        }
    }

    private static String extractError(Object data) {
        if (data instanceof Map<?, ?> map) {
            Object error = map.get("error");
            if (error == null) {
                error = map.get("message");
            }
            if (error != null) {
                return String.valueOf(error);
            }
        }
        String text = HarnessChunkEventMapper.extractText(data);
        return text.isBlank() ? "Agent stream failed" : text;
    }

    private static boolean isInteractiveInterrupt(Object value) {
        if (value instanceof Map<?, ?> map) {
            if ("__interaction__".equals(text(map.get("type")))
                    || "permission_interrupt".equals(text(map.get("source")))) {
                return true;
            }
            return map.values().stream().anyMatch(ChatExecution::isInteractiveInterrupt);
        }
        if (value instanceof Iterable<?> values) {
            for (Object item : values) {
                if (isInteractiveInterrupt(item)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static double now() {
        return Instant.now().toEpochMilli() / 1000.0D;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
