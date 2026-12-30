/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.cron;

import com.openjiuwen.runtime.cron.CronExecutionClient;
import com.openjiuwen.runtime.cron.CronExecutionException;
import com.openjiuwen.runtime.cron.CronExecutionRequest;
import com.openjiuwen.runtime.cron.CronExecutionResult;
import com.openjiuwen.runtime.cron.CronExecutionSession;
import com.openjiuwen.runtime.cron.CronPushFrames;
import com.openjiuwen.runtime.cron.CronTenantIdentity;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.dispatch.E2ADispatcher;
import com.openjiuwen.service.e2a.ingress.E2AServerPush;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs scheduled tasks through the E2A ingress of this AgentServer.
 *
 * <p>A run is two requests like the ones the Python gateway sends when it
 * owns cron: {@code session.create} for the execution session, then a
 * streamed {@code chat.send} carrying the prompt. Both go through the shared
 * dispatcher, so admission, session exclusion, history and the approval gate
 * behave as for a request that arrived on the WebSocket. The frames of the
 * chat are pushed to the gateway as server pushes, which lets the WebUI follow
 * the run on its session, and the final text is returned to the scheduler.
 *
 * @since 2026-12-23
 */
public class AgentServerCronExecutionClient implements CronExecutionClient {
    private static final Logger LOG = LoggerFactory.getLogger(AgentServerCronExecutionClient.class);
    private static final String EVENT_TYPE = "event_type";
    private static final String EVENT_ASK_USER_QUESTION = "chat.ask_user_question";
    private static final String EVENT_FINAL = "chat.final";
    private static final Set<String> TERMINAL_ERROR_EVENTS = Set.of(
            "chat.error", "runtime.error", "execution.error", "team.error", "error");
    private static final String INTERRUPT_RESULT_TEXT = "[cron] 定时任务不支持审批， 请修改任务提示词。";
    private static final String EMPTY_RESULT_TEXT = "[cron] 任务执行完成但未返回结果内容";
    private static final String STREAM_EARLY_END_TEXT = "[cron] 任务执行流提前结束，未收到完成信号";
    private static final String PROACTIVE_FAILED_TEXT = "主动推荐检查失败，请稍后重试";
    private static final DateTimeFormatter ISO_OFFSET = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    /** Threads that run a chat, one per run in flight; the scheduler waits on another thread. */
    private static final int RUN_THREADS = 8;
    private static final int RUN_QUEUE_CAPACITY = 64;

    private final Supplier<E2ADispatcher> dispatcher;
    private final E2AServerPush serverPush;
    private final ThreadPoolExecutor runExecutor;

    /**
     * Creates the execution client.
     *
     * @param dispatcher the dispatcher every ingress uses
     * @param serverPush registry of gateway connections, null to run without pushing frames
     */
    public AgentServerCronExecutionClient(E2ADispatcher dispatcher, E2AServerPush serverPush) {
        this(() -> dispatcher, serverPush);
    }

    /**
     * Creates the execution client with a dispatcher that is looked up when a run first needs it.
     *
     * @param dispatcher supplies the dispatcher every ingress uses
     * @param serverPush registry of gateway connections, null to run without pushing frames
     */
    public AgentServerCronExecutionClient(Supplier<E2ADispatcher> dispatcher, E2AServerPush serverPush) {
        this.dispatcher = dispatcher;
        this.serverPush = serverPush;
        AtomicInteger counter = new AtomicInteger();
        this.runExecutor = new ThreadPoolExecutor(RUN_THREADS, RUN_THREADS, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(RUN_QUEUE_CAPACITY), runnable -> {
                    Thread thread = new Thread(runnable, "cron-e2a-run-" + counter.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((source, error) ->
                            LOG.error("uncaught exception in cron e2a run thread", error));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * Stops the threads that run chats. Runs when the bean is destroyed.
     */
    public void close() {
        runExecutor.shutdownNow();
    }

    @Override
    public CronExecutionSession openSession(CronExecutionRequest request) {
        String mode = blankTo(request.mode(), "agent");
        if ("proactive.tick".equals(mode)) {
            return new CronExecutionSession("cron_" + request.jobId(), false, false);
        }
        if (mode.startsWith("team") || mode.contains("team.")) {
            throw new CronExecutionException("team cron modes are not supported by the Java AgentServer: "
                    + mode);
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("create_token", "cron:" + request.runId());
        params.put("mode", "agent");
        params.put("is_swarm", false);
        params.put("project_id", nullToEmpty(request.projectId()));
        params.put("work_mode", blankTo(request.workMode(), "work"));
        if (notBlank(request.modelName())) {
            params.put("model_name", request.modelName());
        }
        if (request.modelSelection() != null && !request.modelSelection().isEmpty()) {
            params.put("model_selection", request.modelSelection());
        }
        params.put("cron_id", request.jobId());
        params.put("user_id", nullToEmpty(request.tenant().userId()));
        params.put("title", nullToEmpty(request.jobName()));

        RunChannel channel = new RunChannel(null);
        dispatcher.get().dispatch(context(
                new DispatchCall("session.create", null, "cron-session-create-" + request.runId(), false),
                params, request), channel, connectionId(request));
        E2AResponse answer = channel.lastFrame();
        if (answer == null) {
            throw new CronExecutionException("cron session.create returned no answer");
        }
        if (!answer.isFinalFrame() || E2AConstants.KIND_ERROR.equals(answer.responseKind())) {
            throw new CronExecutionException("cron session.create failed: " + errorText(answer.body()));
        }
        String sessionId = "";
        if (answer.body().get(E2AResponse.BODY_RESULT) instanceof Map<?, ?> result) {
            sessionId = text(result.get("session_id"));
            if (sessionId.isBlank()) {
                sessionId = text(result.get("sessionId"));
            }
        }
        if (sessionId.isBlank()) {
            throw new CronExecutionException("cron session.create returned empty session_id");
        }
        return new CronExecutionSession(sessionId, false, false);
    }

    @Override
    public CronExecutionResult run(CronExecutionSession session, CronExecutionRequest request) {
        if ("proactive.tick".equals(blankTo(request.mode(), "agent"))) {
            // The proactive engine lives in the Python AgentServer; this server has nothing to tick.
            return CronExecutionResult.failed(PROACTIVE_FAILED_TEXT);
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("session_id", session.sessionId());
        params.put("content", nullToEmpty(request.prompt()));
        params.put("query", nullToEmpty(request.prompt()));
        params.put("mode", "agent");
        params.put("cron_id", request.jobId());
        params.put("project_id", nullToEmpty(request.projectId()));
        params.put("work_mode", blankTo(request.workMode(), "work"));
        params.put("cron", cronMeta(request));
        if (notBlank(request.modelName())) {
            params.put("model_name", request.modelName());
        }
        if (request.modelSelection() != null && !request.modelSelection().isEmpty()) {
            params.put("model_selection", request.modelSelection());
        }
        if (request.mcp() != null && !request.mcp().isEmpty()) {
            params.put("mcp", request.mcp());
        }

        RunChannel channel = new RunChannel(session.sessionId());
        int timeoutSeconds = Math.max(1, request.timeoutSeconds());
        // The handler runs the turn on the calling thread, so the dispatch gets its own thread and this
        // one stays free to time the run out.
        Future<?> running = runExecutor.submit(() -> dispatcher.get().dispatch(
                context(new DispatchCall("chat.send", session.sessionId(), "cron-" + request.runId(), true),
                        params, request),
                channel, connectionId(request)));
        if (!channel.await(timeoutSeconds)) {
            running.cancel(true);
            cancel(session, request, "timeout");
            LOG.warn("cron execution timed out runId={} timeoutSeconds={}", request.runId(), timeoutSeconds);
            return failure(session, request, "[cron] 任务执行超时（>" + Math.max(1, timeoutSeconds / 60)
                    + "min）");
        }
        return outcome(channel.frames(), session, request);
    }

    @Override
    public void cancel(CronExecutionSession session, CronExecutionRequest request, String reason) {
        if (session == null || !notBlank(session.sessionId())) {
            return;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("intent", "cancel");
        params.put("session_id", session.sessionId());
        RunChannel channel = new RunChannel(null);
        dispatcher.get().dispatch(context(new DispatchCall("chat.interrupt", session.sessionId(),
                "cron-cancel-" + request.runId(), false), params, request), channel, connectionId(request));
        LOG.info("cron execution cancelled reason={} runId={} sessionId={}", reason, request.runId(),
                session.sessionId());
    }

    private CronExecutionResult outcome(List<E2AResponse> frames, CronExecutionSession session,
            CronExecutionRequest request) {
        OutcomeState state = new OutcomeState();
        for (E2AResponse frame : frames) {
            if (E2AConstants.KIND_ERROR.equals(frame.responseKind())) {
                state.error = errorText(frame.body());
            } else if (frame.isFinalFrame()) {
                applyFinalFrame(frame, state);
            } else {
                applyDeltaFrame(frame, state);
            }
        }
        if (state.isPaused) {
            if (request.manual()) {
                // The user is on the page: the agent waits for the answer given on the session.
                return new CronExecutionResult(null, false, true);
            }
            cancel(session, request, "interrupt");
            return failure(session, request, INTERRUPT_RESULT_TEXT);
        }
        if (notBlank(state.error)) {
            return failure(session, request, state.error);
        }
        String result = notBlank(state.finalText) ? state.finalText : state.fallbackText;
        if (!notBlank(result)) {
            return failure(session, request, state.isSawFinal ? EMPTY_RESULT_TEXT : STREAM_EARLY_END_TEXT);
        }
        return CronExecutionResult.success(result);
    }

    private static void applyFinalFrame(E2AResponse frame, OutcomeState state) {
        if (!(frame.body().get(E2AResponse.BODY_RESULT) instanceof Map<?, ?> event)) {
            return;
        }
        String eventType = text(event.get(EVENT_TYPE));
        if (EVENT_FINAL.equals(eventType)) {
            state.isSawFinal = true;
            state.finalText = text(event.get("content"));
            return;
        }
        if (EVENT_ASK_USER_QUESTION.equals(eventType)) {
            state.isPaused = true;
        }
    }

    private static void applyDeltaFrame(E2AResponse frame, OutcomeState state) {
        if (!(frame.body().get(E2AResponse.BODY_DELTA) instanceof Map<?, ?> event)) {
            return;
        }
        String eventType = text(event.get(EVENT_TYPE));
        if (TERMINAL_ERROR_EVENTS.contains(eventType)) {
            state.error = text(event.get("error"));
            if (state.error.isBlank()) {
                state.error = text(event.get("message"));
            }
            return;
        }
        if (notBlank(text(event.get("content")))) {
            state.fallbackText = text(event.get("content"));
        }
    }

    private static final class OutcomeState {
        private String finalText = "";
        private String fallbackText = "";
        private String error = "";
        private boolean isSawFinal;
        private boolean isPaused;
    }

    /**
     * Returns a failed result after writing its note to the session history, as Python
     * {@code _append_failure_history_on_agentserver} does, so a failed run is visible in the session.
     *
     * @param session the execution session the failed run belongs to
     * @param request the cron request that failed
     * @param text the failure text recorded in the session and returned to the caller
     * @return the failed execution result
     */
    private CronExecutionResult failure(CronExecutionSession session, CronExecutionRequest request, String text) {
        appendFailureHistory(session, request, text);
        return CronExecutionResult.failed(text);
    }

    private void appendFailureHistory(CronExecutionSession session, CronExecutionRequest request, String content) {
        if (session == null || !notBlank(session.sessionId()) || !notBlank(content)) {
            return;
        }
        boolean isWeb = CronPushFrames.isWebTarget(request.targets());
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("session_id", session.sessionId());
        params.put("request_id", "cron-" + request.runId());
        params.put("channel_id", blankTo(request.targets(), "web"));
        params.put("role", "assistant");
        params.put("event_type", isWeb ? "chat.error" : "chat.final");
        params.put("cron_failure_record", isWeb);
        params.put("content", content);
        params.put("timestamp", System.currentTimeMillis() / 1000.0D);
        params.put("mode", blankTo(request.mode(), "agent"));
        params.put("title", nullToEmpty(request.jobName()));
        RunChannel channel = new RunChannel(null);
        if (dispatcher.get() == null) {
            LOG.warn("cron failure history append skipped runId={}", request.runId());
            return;
        }
        try {
            dispatcher.get().dispatch(context(new DispatchCall("history.append_record", session.sessionId(),
                    "cron-history-" + request.runId(), false), params, request),
                    channel, connectionId(request));
            E2AResponse answer = channel.lastFrame();
            if (answer == null || !answer.isFinalFrame()
                    || E2AConstants.KIND_ERROR.equals(answer.responseKind())) {
                LOG.warn("cron failure history append rejected runId={}", request.runId());
            }
        } catch (IllegalStateException | IllegalArgumentException | UnsupportedOperationException exception) {
            LOG.warn("cron failure history append failed runId={}", request.runId(), exception);
        }
    }

    @Override
    public void deleteCronSessions(String jobId, CronTenantIdentity tenant) {
        String cronId = nullToEmpty(jobId).trim();
        if (cronId.isEmpty()) {
            return;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("cron_id", cronId);
        String requestId = "cron-delete-sessions-" + cronId;
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("channel_id", "__cron__");
        String userId = tenant == null ? "" : nullToEmpty(tenant.userId());
        RunChannel channel = new RunChannel(null);
        dispatcher.get().dispatch(new E2ARequestContext("cron.sessions.delete", params, null, requestId,
                userId, "__cron__", false, metadata), channel, requestId);
        E2AResponse answer = channel.lastFrame();
        if (answer == null) {
            throw new CronExecutionException("cron.sessions.delete returned no answer", "DELETE_FAILED");
        }
        if (!answer.isFinalFrame() || E2AConstants.KIND_ERROR.equals(answer.responseKind())) {
            throw new CronExecutionException(errorText(answer.body()), "DELETE_FAILED");
        }
        Object rawResult = answer.body().get(E2AResponse.BODY_RESULT);
        if (rawResult instanceof Map<?, ?> result && failedCount(result) > 0) {
            throw deleteFailureOf(result);
        }
    }

    private static int failedCount(Map<?, ?> result) {
        return result.get("failed_count") instanceof Number failed ? failed.intValue() : 0;
    }

    private static CronExecutionException deleteFailureOf(Map<?, ?> result) {
        String code = "DELETE_FAILED";
        String message = "cron sessions could not be deleted";
        if (result.get("results") instanceof List<?> items) {
            for (Object item : items) {
                if (item instanceof Map<?, ?> entry && Boolean.FALSE.equals(entry.get("ok"))) {
                    code = entry.get("code") == null ? code : String.valueOf(entry.get("code"));
                    message = entry.get("error") == null ? message : String.valueOf(entry.get("error"));
                    break;
                }
            }
        }
        return new CronExecutionException(message, code);
    }

    private Map<String, Object> cronMeta(CronExecutionRequest request) {
        ZoneId zone = resolveZone(request.timezone());
        Map<String, Object> cron = new LinkedHashMap<>();
        cron.put("job_id", request.jobId());
        cron.put("job_name", nullToEmpty(request.jobName()));
        cron.put("run_id", request.runId());
        cron.put("timezone", zone.getId());
        cron.put("wake_at", format(request.fireAt(), zone));
        cron.put("push_at", format(request.pushAt(), zone));
        cron.put("current_time", ZonedDateTime.now(zone).format(ISO_OFFSET));
        return cron;
    }

    private static E2ARequestContext context(DispatchCall call, Map<String, Object> params,
            CronExecutionRequest request) {
        return new E2ARequestContext(call.method(), params, call.sessionId(), call.requestId(),
                nullToEmpty(request.tenant().userId()), channelOf(request), call.isStream(),
                new LinkedHashMap<>());
    }

    private record DispatchCall(String method, String sessionId, String requestId, boolean isStream) {
    }

    private static String connectionId(CronExecutionRequest request) {
        return "cron-" + request.runId();
    }

    /**
     * Returns the channel of the frames: the job's delivery channel, so the gateway routes them as the gateway would.
     *
     * @param request the cron request whose delivery target is read
     * @return the channel identifier
     */
    private static String channelOf(CronExecutionRequest request) {
        String targets = nullToEmpty(request.targets()).trim();
        return targets.isEmpty() ? "web" : targets;
    }

    private static String errorText(Map<String, Object> body) {
        if (body.get(E2AResponse.BODY_DETAILS) instanceof Map<?, ?> details) {
            String message = text(details.get("error"));
            if (notBlank(message)) {
                return message;
            }
        }
        String message = text(body.get(E2AResponse.BODY_MESSAGE));
        return notBlank(message) ? message : "任务执行失败";
    }

    private static String format(Instant instant, ZoneId zone) {
        return instant == null ? "" : ZonedDateTime.ofInstant(instant, zone).format(ISO_OFFSET);
    }

    private static ZoneId resolveZone(String timezone) {
        try {
            return ZoneId.of(blankTo(timezone, "Asia/Shanghai"));
        } catch (java.time.DateTimeException exception) {
            return ZoneId.of("Asia/Shanghai");
        }
    }

    private static String blankTo(String value, String fallback) {
        String text = nullToEmpty(value).trim();
        return text.isEmpty() ? fallback : text;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Channel of one run. It keeps the frames so the outcome can be read once
     * the stream is closed, and forwards each frame to the gateway when the
     * run has an execution session.
     */
    private final class RunChannel implements ResponseChannel {
        private final String pushSessionId;
        private final List<E2AResponse> frames = new ArrayList<>();
        private final CountDownLatch closed = new CountDownLatch(1);

        RunChannel(String pushSessionId) {
            this.pushSessionId = pushSessionId;
        }

        @Override
        public synchronized void send(E2AResponse frame) {
            frames.add(frame);
            if (pushSessionId != null && serverPush != null && serverPush.isConnected()) {
                serverPush.push(frame, pushSessionId, Map.of(CronPushFrames.CRON_SESSION_STREAM_KEY, true));
            }
        }

        @Override
        public void close() {
            // The dispatcher queues this after the last frame, so the frames are complete once it runs.
            closed.countDown();
        }

        /**
         * Waits for the dispatcher to close the stream.
         *
         * @param timeoutSeconds how long to wait
         * @return true once the stream is closed
         */
        boolean await(int timeoutSeconds) {
            try {
                return closed.await(timeoutSeconds, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                LOG.debug("cron run channel await interrupted", exception);
                return false;
            }
        }

        synchronized List<E2AResponse> frames() {
            return new ArrayList<>(frames);
        }

        synchronized E2AResponse lastFrame() {
            E2AResponse result = null;
            if (!frames.isEmpty()) {
                result = frames.get(frames.size() - 1);
            }
            return result;
        }
    }
}
