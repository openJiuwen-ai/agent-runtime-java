/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.verify;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.runtime.cron.CronExecutionClient;
import com.openjiuwen.runtime.cron.CronExecutionException;
import com.openjiuwen.runtime.cron.CronExecutionRequest;
import com.openjiuwen.runtime.cron.CronExecutionResult;
import com.openjiuwen.runtime.cron.CronExecutionSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Executes Java cron runs through the Python-compatible AgentServer runtime
 * protocol used by the local enterprise stack.
 *
 * <p>This mirrors Python {@code CronSchedulerService._allocate_execution_session}
 * and {@code _run_stream_cron_job}: route a session through Runtime Manager,
 * call {@code session.create}, rebind the temporary route key, send
 * {@code chat.send} as SSE, and mirror selected live frames to the local
 * Gateway live bridge. Final result delivery is performed by
 * {@link GatewayCronPushDispatcher} after the execution returns.</p>
 *
 * @since 0.1.6
 */
public class AgentServerHttpCronExecutionClient implements CronExecutionClient {
    private static final Logger LOG = LoggerFactory.getLogger(AgentServerHttpCronExecutionClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final String DEFAULT_RUNTIME_URL = "http://127.0.0.1:8091";
    private static final String DEFAULT_GATEWAY_URL = "http://127.0.0.1:19000";
    private static final String DEFAULT_TIMEZONE = "Asia/Shanghai";
    private static final String DEFAULT_WORK_MODE = "work";
    private static final DateTimeFormatter ISO_OFFSET = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final Set<String> LIVE_FORWARD_EVENTS = Set.of(
            "chat.processing_status",
            "chat.delta",
            "chat.output",
            "chat.tool_call",
            "chat.tool_update",
            "chat.tool_result",
            "chat.usage_summary",
            "chat.file",
            "chat.media",
            "workflow.updated");
    private static final Set<String> INTERRUPT_EVENTS = Set.of(
            "chat.ask_user_question",
            "chat.client_tool_request",
            "plan.approval_required",
            "harness.activate_interaction");
    private static final Set<String> TERMINAL_ERROR_EVENTS = Set.of(
            "chat.error",
            "runtime.error",
            "execution.error",
            "team.error",
            "error");
    private static final String CRON_INTERRUPT_RESULT_TEXT = "[cron] 定时任务不支持审批， 请修改任务提示词。";
    private static final String TEAM_NO_RESULT_TEXT = "[cron] 定时任务未产生有效报告";
    private static final String TEAM_EARLY_END_TEXT =
            "[cron] 任务流提前结束，仍有工作未完成，无法生成完整报告。";
    private static final String STREAM_EARLY_END_TEXT = "[cron] 任务执行流提前结束，未收到完成信号";
    private static final String EMPTY_RESULT_TEXT = "[cron] 任务执行完成但未返回结果内容";
    private static final List<String> LEADER_PLACEHOLDER_MARKERS = List.of(
            "最终报告即将生成", "Integration 阶段进行中", "整合阶段进行中");
    private static final long TOUCH_INTERVAL_SECONDS = 20L;
    private static final int ROUTE_ATTEMPTS = 3;

    private final URI runtimeBase;
    private final URI gatewayBase;
    private final boolean isLiveBridgeEnabled;
    private final HttpClient httpClient;
    private final ScheduledThreadPoolExecutor schedulerExecutor;
    private final ThreadPoolExecutor pushExecutor;

    /**
     * Creates the execution client.
     *
     * @param runtimeUrl Runtime Manager base URL
     * @param gatewayUrl local Gateway base URL used for live bridging
     * @param isLiveBridgeEnabled whether to mirror stream frames to the Gateway
     */
    public AgentServerHttpCronExecutionClient(String runtimeUrl, String gatewayUrl,
            boolean isLiveBridgeEnabled) {
        this.runtimeBase = URI.create(stripSlash(blankTo(runtimeUrl, DEFAULT_RUNTIME_URL)));
        this.gatewayBase = URI.create(stripSlash(blankTo(gatewayUrl, DEFAULT_GATEWAY_URL)));
        this.isLiveBridgeEnabled = isLiveBridgeEnabled;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        AtomicInteger counter = new AtomicInteger();
        this.schedulerExecutor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = Executors.defaultThreadFactory().newThread(runnable);
            thread.setName("cron-http-keepalive-" + counter.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((source, error) ->
                    LOG.error("uncaught exception in cron http keepalive thread", error));
            return thread;
        });
        this.schedulerExecutor.setRemoveOnCancelPolicy(true);
        this.pushExecutor = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(16), runnable -> {
                    Thread thread = new Thread(runnable,
                            "cron-server-push-" + counter.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((source, error) ->
                            LOG.error("uncaught exception in cron server push thread", error));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * Releases client background executors when the owning bean is destroyed.
     */
    public void close() {
        schedulerExecutor.shutdownNow();
        pushExecutor.shutdownNow();
    }

    @Override
    public CronExecutionSession openSession(CronExecutionRequest request) {
        if ("proactive.tick".equals(blankTo(request.mode(), ""))) {
            return new CronExecutionSession("cron_" + request.jobId(), false, false);
        }
        Map<String, Object> createParams = new LinkedHashMap<>();
        createParams.put("create_token", "cron:" + request.runId());
        createParams.put("mode", blankTo(request.mode(), "agent.work.normal"));
        createParams.put("is_swarm", false);
        createParams.put("project_id", nullToEmpty(request.projectId()));
        createParams.put("work_mode", blankTo(request.workMode(), DEFAULT_WORK_MODE));
        if (notBlank(request.modelName())) {
            createParams.put("model_name", request.modelName());
        }
        if (request.modelSelection() != null && !request.modelSelection().isEmpty()) {
            createParams.put("model_selection", request.modelSelection());
        }
        createParams.put("cron_id", request.jobId());
        createParams.put("user_id", request.tenant().userId());
        createParams.put("title", nullToEmpty(request.jobName()));

        String routeRequestId = "cron-session-create-" + request.runId();
        Map<String, String> headers = identityHeaders(request, routeRequestId, "application/json");
        headers.put("Content-Type", "application/json");
        String temporarySessionId = "cron_" + System.currentTimeMillis() + "_" + request.jobId();
        String podBase = route(temporarySessionId, routeRequestId, request);
        HttpResponse<String> response = sendPostJson(podBase + "/api/v1/sessions", createParams, headers,
                Duration.ofSeconds(60));
        JsonNode root = parseJson(response.body(), "session.create");
        if (response.statusCode() >= 400 || !root.path("ok").asBoolean(false)) {
            throw new CronExecutionException("cron session.create failed: "
                    + errorMessage(root, response.body()));
        }
        JsonNode data = root.path("data");
        String sessionId = data.path("session_id").asText("");
        if (sessionId.isBlank()) {
            sessionId = data.path("sessionId").asText("");
        }
        if (sessionId.isBlank()) {
            throw new CronExecutionException("cron session.create returned empty session_id");
        }
        rebind(routeRequestId, temporarySessionId, sessionId);
        return new CronExecutionSession(sessionId, false, false);
    }

    @Override
    public CronExecutionResult run(CronExecutionSession session, CronExecutionRequest request) {
        if ("proactive.tick".equals(blankTo(request.mode(), ""))) {
            return runProactiveTick(session, request);
        }
        String requestId = "cron-" + request.runId();
        String podBase = route(session.sessionId(), requestId, request);
        return executeRun(podBase, session, request, requestId);
    }

    private Map<String, Object> buildRunBody(CronExecutionSession session, CronExecutionRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("session_id", session.sessionId());
        body.put("content", nullToEmpty(request.prompt()));
        body.put("query", nullToEmpty(request.prompt()));
        body.put("mode", blankTo(request.mode(), "agent.work.normal"));
        body.put("cron_id", request.jobId());
        body.put("project_id", nullToEmpty(request.projectId()));
        body.put("work_mode", blankTo(request.workMode(), DEFAULT_WORK_MODE));
        body.put("cron", cronMeta(request));
        if (notBlank(request.modelName())) {
            body.put("model_name", request.modelName());
        }
        if (request.modelSelection() != null && !request.modelSelection().isEmpty()) {
            body.put("model_selection", request.modelSelection());
        }
        if (request.mcp() != null && !request.mcp().isEmpty()) {
            body.put("mcp", request.mcp());
        }
        if (notBlank(request.credentialRef())) {
            Map<String, Object> modelAuth = resolveModelAuth(request.credentialRef());
            if (modelAuth != null && !modelAuth.isEmpty()) {
                body.put("_model_auth", modelAuth);
            }
        }
        return body;
    }

    private Map<String, String> buildRunHeaders(CronExecutionSession session, CronExecutionRequest request,
            String requestId) {
        Map<String, String> headers = identityHeaders(request, requestId, "text/event-stream");
        headers.put("Content-Type", "application/json");
        headers.put("X-Session-Id", session.sessionId());
        headers.put("X-Cron-Targets", nullToEmpty(request.targets()));
        Map<String, Object> cronHeader = new LinkedHashMap<>();
        cronHeader.put("job_id", request.jobId());
        cronHeader.put("run_id", request.runId());
        cronHeader.put("timezone", timezoneName(request));
        headers.put("X-Cron-Meta", toJson(cronHeader));
        return headers;
    }

    private CronExecutionResult executeRun(String podBase, CronExecutionSession session,
            CronExecutionRequest request, String requestId) {
        InputStream responseStream = null;
        ScheduledFuture<?> timeoutFuture = null;
        ServerPushSubscription pushSubscription = null;
        Map<String, Object> body = buildRunBody(session, request);
        Map<String, String> headers = buildRunHeaders(session, request, requestId);
        int timeoutSeconds = Math.max(1, request.timeoutSeconds());
        ScheduledFuture<?> touchFuture = startTouchKeepalive(session.sessionId(), requestId);
        AtomicBoolean isTimedOut = new AtomicBoolean(false);
        AtomicInteger liveSeq = new AtomicInteger();
        ExecutionScope scope = new ExecutionScope(session, request, requestId, liveSeq);
        CronTeamRoundState teamRound = isTeamMode(request.mode()) ? new CronTeamRoundState() : null;
        try {
            pushSubscription = startServerPush(podBase, scope);
            HttpResponse<InputStream> response = openChatStream(podBase, headers, body, timeoutSeconds);
            responseStream = response.body();
            InputStream watchedStream = responseStream;
            timeoutFuture = schedulerExecutor.schedule(() -> {
                isTimedOut.set(true);
                closeQuietly(watchedStream);
            }, timeoutSeconds, TimeUnit.SECONDS);
            StreamOutcome outcome = consumeSse(responseStream, scope, teamRound);
            if (timeoutFuture != null) {
                timeoutFuture.cancel(false);
            }
            sendProcessingFinished(session, request, requestId);
            return resolveRunOutcome(scope, teamRound, outcome);
        } catch (InterruptedException exception) {
            cancel(session, request, "timeout");
            throw new CronExecutionException("cron chat.send interrupted", exception);
        } catch (IOException exception) {
            if (isTimedOut.get()) {
                int timeoutMin = Math.max(1, timeoutSeconds / 60);
                cancel(session, request, "timeout");
                LOG.warn("cron execution timed out runId={} timeoutSeconds={}", request.runId(), timeoutSeconds);
                return resolveTimeoutOutcome(teamRound, timeoutMin);
            }
            throw new CronExecutionException("cron chat.send failed", exception);
        } finally {
            cleanupRun(timeoutFuture, touchFuture, pushSubscription, responseStream);
        }
    }

    private HttpResponse<InputStream> openChatStream(String podBase, Map<String, String> headers,
            Map<String, Object> body, int timeoutSeconds) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(podBase + "/api/v1/chat/completions"))
                .timeout(Duration.ofSeconds(timeoutSeconds));
        headers.forEach(builder::header);
        builder.POST(HttpRequest.BodyPublishers.ofString(toJson(body), StandardCharsets.UTF_8));
        HttpResponse<InputStream> response = httpClient.send(builder.build(),
                HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() >= 400) {
            String text = readAll(response.body());
            throw new CronExecutionException("cron chat.send failed: http=" + response.statusCode()
                    + " " + text);
        }
        return response;
    }

    private CronExecutionResult resolveRunOutcome(ExecutionScope scope, CronTeamRoundState teamRound,
            StreamOutcome outcome) {
        CronExecutionSession session = scope.session();
        CronExecutionRequest request = scope.request();
        if (outcome.isApprovalPaused) {
            return new CronExecutionResult(null, false, true);
        }
        if (outcome.isInterrupted) {
            cancel(session, request, "interrupt");
            return new CronExecutionResult(CRON_INTERRUPT_RESULT_TEXT, true, false);
        }
        if (teamRound != null) {
            return finishTeamOutcome(teamRound, outcome, session, request);
        }
        if (notBlank(outcome.error)) {
            return new CronExecutionResult(outcome.error, true, false);
        }
        String text = notBlank(outcome.finalText) ? outcome.finalText : outcome.fallbackText;
        if (!notBlank(text)) {
            return new CronExecutionResult(outcome.hasSeenComplete ? EMPTY_RESULT_TEXT
                    : STREAM_EARLY_END_TEXT, true, false);
        }
        return CronExecutionResult.success(text);
    }

    private CronExecutionResult resolveTimeoutOutcome(CronTeamRoundState teamRound, int timeoutMin) {
        if (teamRound != null) {
            CronTeamRoundState.TeamTimeoutResult timeoutResult =
                    teamRound.resolveTimeoutResult(timeoutMin);
            return new CronExecutionResult(timeoutResult.text(),
                    !timeoutResult.isSucceeded(), false);
        }
        return new CronExecutionResult("[cron] 任务执行超时（>" + timeoutMin + "min）", true, false);
    }

    private static void cleanupRun(ScheduledFuture<?> timeoutFuture, ScheduledFuture<?> touchFuture,
            ServerPushSubscription pushSubscription, InputStream responseStream) {
        if (timeoutFuture != null) {
            timeoutFuture.cancel(false);
        }
        if (touchFuture != null) {
            touchFuture.cancel(false);
        }
        if (pushSubscription != null) {
            pushSubscription.close();
        }
        closeQuietly(responseStream);
    }

    private CronExecutionResult runProactiveTick(CronExecutionSession session, CronExecutionRequest request) {
        String requestId = "proactive-tick-" + request.runId();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            if (notBlank(request.targets())) {
                body.put("target_channel", request.targets());
            }
            Map<String, String> headers = identityHeaders(request, requestId, "application/json");
            headers.put("Content-Type", "application/json");
            headers.put("X-Channel-Id", "__cron__");
            headers.put("X-Session-Id", session.sessionId());
            Map<String, Object> cron = new LinkedHashMap<>();
            cron.put("job_id", request.jobId());
            cron.put("run_id", request.runId());
            headers.put("X-Cron-Meta", toJson(cron));
            String podBase = route(session.sessionId(), requestId, request);
            HttpResponse<String> response = sendPostJson(podBase + "/api/v1/proactive/actions/tick",
                    body, headers, Duration.ofSeconds(Math.max(30, request.timeoutSeconds())));
            JsonNode root = parseJson(response.body(), "proactive.tick");
            if (response.statusCode() >= 400 || !root.path("ok").asBoolean(false)) {
                LOG.warn("proactive.tick rejected runId={} error={}", request.runId(),
                        errorMessage(root, response.body()));
                return CronExecutionResult.failed("主动推荐检查失败，请稍后重试");
            }
            JsonNode data = root.path("data").isObject() ? root.path("data") : root;
            boolean isSuccess = data.path("success").asBoolean(false);
            return isSuccess ? CronExecutionResult.success("推荐已触发")
                    : CronExecutionResult.skipped(
                            "本次未触发推荐（暂无合适内容、会话忙碌或未满足推荐条件）");
        } catch (CronExecutionException exception) {
            LOG.warn("proactive.tick failed runId={}", request.runId(), exception);
            return CronExecutionResult.failed("主动推荐检查失败，请稍后重试");
        }
    }

    @Override
    public void cancel(CronExecutionSession session, CronExecutionRequest request, String reason) {
        if (session == null || request == null || !notBlank(session.sessionId())) {
            return;
        }
        try {
            String channelId = isWebTarget(request.targets()) ? "web" : "__cron__";
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("intent", "cancel");
            params.put("mode", blankTo(request.mode(), "agent.work.normal"));
            params.put("work_mode", blankTo(request.workMode(), DEFAULT_WORK_MODE));
            params.put("session_id", session.sessionId());
            Map<String, Object> cron = new LinkedHashMap<>();
            cron.put("job_id", request.jobId());
            cron.put("run_id", request.runId());
            params.put("cron", cron);
            if ("web".equals(channelId) && ("timeout".equals(reason) || "interrupt".equals(reason))) {
                params.put("target_request_id", "cron-" + request.runId());
                params.put("request_id", "cron-" + request.runId());
            }
            if (notBlank(request.projectId())) {
                params.put("project_id", request.projectId());
            }
            String requestId = "cron-cancel-" + request.runId();
            Map<String, String> headers = identityHeaders(request, requestId, "application/json");
            headers.put("Content-Type", "application/json");
            headers.put("X-Session-Id", session.sessionId());
            headers.put("X-Cron-Targets", nullToEmpty(request.targets()));
            String path = "/api/v1/chat/" + session.sessionId() + "/actions/interrupt";
            String podBase = route(session.sessionId(), requestId, request);
            HttpResponse<String> response = sendPostJson(podBase + path, params, headers,
                    Duration.ofSeconds(30));
            LOG.info("cron cancel sent reason={} runId={} sessionId={} status={}",
                    reason, request.runId(), session.sessionId(), response.statusCode());
        } catch (CronExecutionException exception) {
            LOG.warn("cron cancel failed reason={} runId={}", reason, request.runId(), exception);
        }
    }

    private ScheduledFuture<?> startTouchKeepalive(String sessionId, String requestId) {
        return schedulerExecutor.scheduleAtFixedRate(() -> {
            try {
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("request_id", requestId);
                metadata.put("session_id", sessionId);
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("type", "touch");
                body.put("metadata", metadata);
                body.put("rawdata", Map.of());
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("Content-Type", "application/json");
                sendPostJson(runtimeBase + "/api/session/touch", body, headers, Duration.ofSeconds(10));
            } catch (CronExecutionException exception) {
                LOG.debug("cron session touch failed sessionId={}", sessionId, exception);
            }
        }, TOUCH_INTERVAL_SECONDS, TOUCH_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private StreamOutcome consumeSse(InputStream stream, ExecutionScope scope,
            CronTeamRoundState teamRound) throws IOException {
        StreamOutcome outcome = new StreamOutcome();
        List<String> dataLines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    flushSseFrame(dataLines, outcome, scope, teamRound);
                    dataLines.clear();
                    if (outcome.shouldStopStream) {
                        break;
                    }
                    continue;
                }
                String text = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
                if (text.startsWith("data:")) {
                    dataLines.add(text.substring(5).stripLeading());
                }
            }
            if (!dataLines.isEmpty()) {
                flushSseFrame(dataLines, outcome, scope, teamRound);
            }
        }
        return outcome;
    }

    private void flushSseFrame(List<String> dataLines, StreamOutcome outcome, ExecutionScope scope,
            CronTeamRoundState teamRound) {
        if (dataLines.isEmpty()) {
            return;
        }
        String raw = String.join("\n", dataLines);
        try {
            JsonNode frame = MAPPER.readTree(raw);
            if (frame == null || !frame.isObject()) {
                return;
            }
            boolean isFrameComplete = frame.path("is_complete").asBoolean(false);
            if (isFrameComplete) {
                outcome.hasSeenComplete = true;
            }
            JsonNode payload = frame.path("payload");
            if (!payload.isObject()) {
                return;
            }
            String eventType = payload.path("event_type").asText("");
            boolean isPauseEvent = isInterruptEvent(eventType)
                    || "chat.invocation_paused".equals(eventType)
                    || payload.path("awaiting_user_input").asBoolean(false);
            boolean isManualPause = isPauseEvent && scope.request().manual();
            if (isManualPause) {
                outcome.isApprovalPaused = true;
                outcome.shouldStopStream = true;
            }
            if (!isManualPause && isInterruptEvent(eventType)) {
                outcome.isInterrupted = true;
                outcome.shouldStopStream = true;
            }
            if (teamRound != null) {
                applyTeamFrame(teamRound, outcome, payload, eventType, isFrameComplete);
            } else {
                if (!outcome.isApprovalPaused && !outcome.isInterrupted) {
                    applySingleFrame(outcome, payload, eventType);
                }
            }
            if (isLiveBridgeEnabled && (LIVE_FORWARD_EVENTS.contains(eventType)
                    || eventType.startsWith("team.") || eventType.startsWith("workflow."))) {
                bridgeLive(eventType, payload, scope);
            }
        } catch (JsonProcessingException exception) {
            LOG.warn("ignore invalid cron SSE frame requestId={}", scope.requestId(), exception);
        }
    }

    private void applySingleFrame(StreamOutcome outcome, JsonNode payload, String eventType) {
        if (TERMINAL_ERROR_EVENTS.contains(eventType)) {
            String error = payload.path("error").asText("");
            if (!notBlank(error) && "chat.error".equals(eventType)) {
                error = payload.path("content").asText("");
            }
            if (!notBlank(error)) {
                error = payload.path("message").asText("");
            }
            outcome.error = notBlank(error) ? error : "任务执行失败";
            return;
        }
        if ("chat.final".equals(eventType)) {
            String content = payload.path("content").asText("");
            if (notBlank(content)) {
                outcome.finalText = content;
            }
            outcome.hasSeenComplete = true;
            return;
        }
        if ("workflow.updated".equals(eventType)) {
            String workflowText = extractWorkflowResultText(payload);
            if (notBlank(workflowText)) {
                outcome.workflowText = workflowText;
                outcome.fallbackText = workflowText;
            }
            return;
        }
        if (!"chat.reasoning".equals(eventType)) {
            String content = payload.path("content").asText("");
            if (notBlank(content)) {
                outcome.fallbackText = content;
            }
        }
    }

    private void applyTeamFrame(CronTeamRoundState teamRound, StreamOutcome outcome, JsonNode payload,
            String eventType, boolean isFrameComplete) {
        if (outcome.isApprovalPaused || outcome.isInterrupted) {
            return;
        }
        teamRound.apply(payload);
        if (TERMINAL_ERROR_EVENTS.contains(eventType)) {
            String error = payload.path("error").asText("");
            if (!notBlank(error)) {
                error = payload.path("message").asText("");
            }
            outcome.error = notBlank(error) ? error : "任务执行失败";
            outcome.shouldStopStream = true;
            outcome.isTeamEndedEarly = !isFrameComplete;
            return;
        }
        if ("workflow.updated".equals(eventType)) {
            String workflowText = extractWorkflowResultText(payload);
            if (notBlank(workflowText)) {
                teamRound.setWorkflowText(workflowText);
            }
        }
        if (teamRound.shouldEnd()) {
            outcome.shouldStopStream = true;
            outcome.isTeamEndedEarly = !isFrameComplete;
        }
    }

    private CronExecutionResult finishTeamOutcome(CronTeamRoundState teamRound, StreamOutcome outcome,
            CronExecutionSession session, CronExecutionRequest request) {
        if (outcome.isTeamEndedEarly) {
            cancel(session, request, "interrupt");
        }
        if (notBlank(outcome.error)) {
            return new CronExecutionResult("[cron] 任务执行失败: " + outcome.error, true, false);
        }
        if (teamRound.hasInFlightWork()) {
            cancel(session, request, "interrupt");
            return new CronExecutionResult(TEAM_EARLY_END_TEXT, true, false);
        }
        String text = teamRound.pickResultText();
        if (!notBlank(text) || CronTeamRoundState.isPlaceholder(text)) {
            return new CronExecutionResult(TEAM_NO_RESULT_TEXT, true, false);
        }
        return CronExecutionResult.success(text);
    }

    private Map<String, Object> resolveModelAuth(String credentialRef) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("credential_ref", credentialRef);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        Map<String, Object> result = null;
        try {
            HttpResponse<String> response = sendPostJson(gatewayBase + "/api/v1/cron/internal/model-auth",
                    body, headers, Duration.ofSeconds(10));
            if (response.statusCode() >= 400) {
                LOG.warn("cron model auth bridge failed status={} refTail={}",
                        response.statusCode(), tail(credentialRef));
            } else {
                JsonNode root = MAPPER.readTree(response.body());
                JsonNode modelAuth = root == null ? null : root.path("model_auth");
                if (modelAuth != null && modelAuth.isObject()) {
                    result = MAPPER.convertValue(modelAuth, MAP_TYPE);
                }
            }
        } catch (CronExecutionException | JsonProcessingException exception) {
            LOG.warn("cron model auth bridge failed refTail={}", tail(credentialRef), exception);
        }
        return result;
    }

    private static String tail(String value) {
        String text = nullToEmpty(value);
        return text.length() <= 8 ? text : text.substring(text.length() - 8);
    }

    private void sendProcessingFinished(CronExecutionSession session, CronExecutionRequest request,
            String requestId) {
        if (!isLiveBridgeEnabled) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "chat.processing_status");
        payload.put("session_id", session.sessionId());
        payload.put("request_id", requestId);
        payload.put("is_processing", false);
        payload.put("is_complete", true);
        payload.put("cron_session_stream", isWebTarget(request.targets()));
        try {
            bridgePost("/api/v1/cron/internal/live", Map.of(
                    "session_id", session.sessionId(),
                    "event", "chat.processing_status",
                    "payload", payload));
        } catch (CronExecutionException exception) {
            LOG.warn("cron live processing finished bridge failed sessionId={}", session.sessionId(), exception);
        }
    }

    private void bridgeLive(String eventType, JsonNode payloadNode, ExecutionScope scope) {
        try {
            Map<String, Object> payload = MAPPER.convertValue(payloadNode, MAP_TYPE);
            enrichLivePayload(payload, eventType, scope);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("session_id", scope.session().sessionId());
            body.put("event", eventType);
            body.put("payload", payload);
            bridgePost("/api/v1/cron/internal/live", body);
        } catch (IllegalArgumentException | CronExecutionException exception) {
            LOG.warn("cron live bridge failed requestId={} event={}", scope.requestId(), eventType,
                    exception);
        }
    }

    private void enrichLivePayload(Map<String, Object> payload, String eventType, ExecutionScope scope) {
        payload.put("event_type", eventType);
        payload.put("session_id", scope.session().sessionId());
        payload.put("live_seq", scope.liveSeq().incrementAndGet());
        if (isWebTarget(scope.request().targets())) {
            payload.put("cron_session_stream", true);
        }
    }

    private ServerPushSubscription startServerPush(String podBase, ExecutionScope scope) {
        ServerPushSubscription result = null;
        if (isLiveBridgeEnabled) {
            ServerPushSubscription subscription = new ServerPushSubscription();
            try {
                Future<?> future = pushExecutor.submit(() -> listenServerPush(subscription, podBase, scope));
                subscription.attachFuture(future);
                result = subscription;
            } catch (RejectedExecutionException exception) {
                LOG.debug("cron server push listener rejected requestId={}", scope.requestId(), exception);
            }
        }
        return result;
    }

    private void listenServerPush(ServerPushSubscription subscription, String podBase,
            ExecutionScope scope) {
        InputStream stream = null;
        try {
            Map<String, String> headers = identityHeaders(scope.request(),
                    "cron-push-" + scope.request().runId(), "text/event-stream");
            headers.put("X-Jiuwen-Push-Consumer", "gateway");
            HttpRequest.Builder builder = HttpRequest.newBuilder(
                            URI.create(podBase + "/api/v1/events/stream"))
                    .timeout(Duration.ofSeconds(Math.max(120, scope.request().timeoutSeconds() + 60)));
            headers.forEach(builder::header);
            builder.GET();
            HttpResponse<InputStream> response = httpClient.send(builder.build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            stream = response.body();
            subscription.attach(stream);
            if (response.statusCode() >= 400) {
                LOG.debug("cron server push stream rejected runId={} status={}",
                        scope.request().runId(), response.statusCode());
                return;
            }
            List<String> dataLines = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while (!subscription.isClosed() && (line = reader.readLine()) != null) {
                    if (line.isEmpty()) {
                        handleServerPushFrame(String.join("\n", dataLines), scope);
                        dataLines.clear();
                        continue;
                    }
                    String text = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
                    if (text.startsWith("data:")) {
                        dataLines.add(text.substring(5).stripLeading());
                    }
                }
            }
        } catch (InterruptedException exception) {
            LOG.debug("cron server push listener interrupted", exception);
        } catch (IOException | IllegalArgumentException exception) {
            if (!subscription.isClosed()) {
                LOG.debug("cron server push stream ended runId={}", scope.request().runId(), exception);
            }
        } finally {
            subscription.attach(stream);
            closeQuietly(stream);
        }
    }

    private void handleServerPushFrame(String raw, ExecutionScope scope) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            JsonNode frame = MAPPER.readTree(raw);
            if (frame == null || !frame.isObject()) {
                return;
            }
            if ("gateway.push_ready".equals(frame.path("event_type").asText(""))) {
                return;
            }
            JsonNode metadata = frame.path("metadata");
            boolean isServerPush = metadata.path("_jiuwenswarm_server_push").asBoolean(false)
                    || "true".equalsIgnoreCase(metadata.path("_jiuwenswarm_server_push").asText(""));
            if (!isServerPush) {
                return;
            }
            JsonNode payload = extractServerPushPayload(frame);
            if (payload == null || !payload.isObject()) {
                return;
            }
            String eventType = payload.path("event_type").asText("");
            if (!"chat.file".equals(eventType) && !"chat.media".equals(eventType)) {
                return;
            }
            String frameSessionId = frame.path("session_id").asText("");
            if (frameSessionId.isBlank()) {
                frameSessionId = payload.path("session_id").asText("");
            }
            String frameRequestId = frame.path("request_id").asText("");
            boolean isSessionMatched = !frameSessionId.isBlank()
                    && frameSessionId.equals(scope.session().sessionId());
            boolean isRequestMatched = frameSessionId.isBlank()
                    && frameRequestId.equals(scope.requestId());
            if (!isSessionMatched && !isRequestMatched) {
                return;
            }
            bridgeLive(eventType, payload, scope);
        } catch (JsonProcessingException exception) {
            LOG.debug("ignore invalid cron server push frame requestId={}", scope.requestId(),
                    exception);
        }
    }

    private static JsonNode extractServerPushPayload(JsonNode frame) {
        JsonNode payload = frame.path("payload");
        if (payload.isObject()) {
            return payload;
        }
        JsonNode extracted = null;
        JsonNode body = frame.path("body");
        if (body.isObject()) {
            extracted = extractServerPushBody(body);
        }
        return extracted;
    }

    private static JsonNode extractServerPushBody(JsonNode body) {
        JsonNode delta = body.path("delta");
        if (delta.isObject()) {
            return delta;
        }
        JsonNode result = body.path("result");
        if (result.isObject()) {
            return result;
        }
        JsonNode details = body.path("details");
        return details.isObject() ? details : body;
    }

    private void bridgePost(String path, Map<String, Object> body) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        sendPostJson(gatewayBase + path, body, headers, Duration.ofSeconds(5));
    }

    private Map<String, Object> cronMeta(CronExecutionRequest request) {
        ZoneId zone = resolveZone(request.timezone());
        Map<String, Object> cron = new LinkedHashMap<>();
        cron.put("job_id", request.jobId());
        cron.put("job_name", nullToEmpty(request.jobName()));
        cron.put("run_id", request.runId());
        cron.put("wake_at", formatInstant(request.fireAt(), zone));
        cron.put("push_at", formatInstant(request.pushAt(), zone));
        cron.put("current_time", ZonedDateTime.now(zone).format(ISO_OFFSET));
        return cron;
    }

    private String route(String sessionId, String requestId, CronExecutionRequest request) {
        CronExecutionException last = null;
        for (int attempt = 1; attempt <= ROUTE_ATTEMPTS; attempt++) {
            try {
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("request_id", requestId);
                metadata.put("session_id", sessionId);
                metadata.put("bot_id", request.tenant().botId());
                metadata.put("extra", Map.of("group_id", request.tenant().groupId()));
                metadata.put("user_id", request.tenant().userId());
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("type", "route");
                body.put("metadata", metadata);
                body.put("rawdata", Map.of());
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("Content-Type", "application/json");
                HttpResponse<String> response = sendPostJson(runtimeBase + "/api/session/route", body, headers,
                        Duration.ofSeconds(60));
                if (response.statusCode() >= 500 || response.statusCode() == 429) {
                    throw new CronExecutionException("route retryable status=" + response.statusCode());
                }
                JsonNode root = parseJson(response.body(), "session.route");
                JsonNode raw = root.path("rawdata").isObject() ? root.path("rawdata") : root;
                String podUrl = raw.path("pod_sse_url").asText("");
                if (response.statusCode() >= 400 || !root.path("ok").asBoolean(true) || podUrl.isBlank()) {
                    throw new CronExecutionException("cron session route failed: "
                            + errorMessage(root, response.body()));
                }
                try {
                    URI pod = URI.create(podUrl);
                    String origin = pod.getScheme() + "://" + pod.getRawAuthority();
                    return stripSlash(origin);
                } catch (IllegalArgumentException exception) {
                    throw new CronExecutionException("invalid pod_sse_url: " + podUrl, exception);
                }
            } catch (CronExecutionException exception) {
                last = exception;
                if (attempt < ROUTE_ATTEMPTS) {
                    try {
                        Thread.sleep(200L * attempt);
                    } catch (InterruptedException interrupted) {
                        throw new CronExecutionException("cron session route interrupted", interrupted);
                    }
                }
            }
        }
        throw last == null ? new CronExecutionException("cron session route failed") : last;
    }

    private void rebind(String requestId, String temporarySessionId, String realSessionId) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("request_id", requestId);
        metadata.put("session_id", temporarySessionId);
        Map<String, Object> rawdata = new LinkedHashMap<>();
        rawdata.put("to", realSessionId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "rebind");
        body.put("metadata", metadata);
        body.put("rawdata", rawdata);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        try {
            HttpResponse<String> response = sendPostJson(runtimeBase + "/api/session/rebind", body, headers,
                    Duration.ofSeconds(30));
            JsonNode root = parseJson(response.body(), "session.rebind");
            if (response.statusCode() >= 400 || !root.path("ok").asBoolean(true)) {
                LOG.warn("cron session rebind failed temp={} real={} response={}",
                        temporarySessionId, realSessionId, response.body());
            }
        } catch (CronExecutionException exception) {
            LOG.warn("cron session rebind failed temp={} real={}", temporarySessionId, realSessionId, exception);
        }
    }

    private Map<String, String> identityHeaders(CronExecutionRequest request, String requestId, String accept) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Request-Id", requestId);
        headers.put("X-Channel-Id", isWebTarget(request.targets()) ? "web" : "__cron__");
        headers.put("Accept", accept);
        headers.put("X-User-Id", request.tenant().userId());
        headers.put("X-Group-Id", request.tenant().groupId());
        headers.put("X-Bot-Id", request.tenant().botId());
        headers.put("X-App-Id", isWebTarget(request.targets())
                ? blankTo(request.appId(), "default") : nullToEmpty(request.appId()));
        return headers;
    }

    private HttpResponse<String> sendPostJson(String url, Map<String, Object> body, Map<String, String> headers,
            Duration timeout) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(timeout);
            headers.forEach(builder::header);
            builder.POST(HttpRequest.BodyPublishers.ofString(toJson(body), StandardCharsets.UTF_8));
            return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException exception) {
            throw new CronExecutionException("http request interrupted: " + url, exception);
        } catch (IOException | IllegalArgumentException exception) {
            throw new CronExecutionException("http request failed: " + url, exception);
        }
    }

    private static JsonNode parseJson(String raw, String label) {
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (node != null && node.isObject()) {
                return node;
            }
        } catch (JsonProcessingException exception) {
            throw new CronExecutionException("invalid JSON from " + label, exception);
        }
        throw new CronExecutionException("invalid JSON response from " + label);
    }

    private static String errorMessage(JsonNode root, String raw) {
        JsonNode error = root.path("error");
        if (error.isObject()) {
            String message = error.path("message").asText("");
            if (notBlank(message)) {
                return message;
            }
            String code = error.path("code").asText("");
            if (notBlank(code)) {
                return code;
            }
        }
        if (error.isTextual() && notBlank(error.asText())) {
            return error.asText();
        }
        String message = root.path("message").asText("");
        if (notBlank(message)) {
            return message;
        }
        return raw == null ? "" : raw.length() > 300 ? raw.substring(0, 300) : raw;
    }

    private static String readAll(InputStream stream) {
        try (InputStream input = stream) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            return "";
        }
    }

    private static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new CronExecutionException("failed to encode JSON request", exception);
        }
    }

    private static boolean isWebTarget(String targets) {
        return "web".equalsIgnoreCase(nullToEmpty(targets).trim());
    }

    private static boolean isInterruptEvent(String eventType) {
        return INTERRUPT_EVENTS.contains(eventType);
    }

    private static boolean isTeamMode(String mode) {
        String normalized = nullToEmpty(mode).trim().toLowerCase();
        return normalized.startsWith("team") || normalized.contains("team.");
    }

    private static boolean isTeammateFinal(JsonNode payload) {
        String role = payload.path("role").asText("").trim().toLowerCase();
        if ("teammate".equals(role)) {
            return true;
        }
        return notBlank(payload.path("member_name").asText(""));
    }

    private static boolean isLeaderPlaceholder(String text) {
        String normalized = nullToEmpty(text).trim();
        if (normalized.isEmpty()) {
            return true;
        }
        for (String marker : LEADER_PLACEHOLDER_MARKERS) {
            if (normalized.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private static String extractWorkflowResultText(JsonNode payload) {
        if (payload == null || !"workflow.updated".equals(payload.path("event_type").asText(""))) {
            return "";
        }
        JsonNode workflow = payload.path("workflow");
        if (!workflow.isObject()) {
            return "";
        }
        String status = workflow.path("status").asText("").trim().toLowerCase();
        if (!"completed".equals(status) && !"failed".equals(status)) {
            return "";
        }
        String summary = workflow.path("summary").asText("").trim();
        if (!summary.isEmpty()) {
            return summary;
        }
        String result = workflow.path("result").asText("").trim();
        if (!result.isEmpty()) {
            return normalizeWorkflowResultText(result);
        }
        JsonNode phases = workflow.path("phases");
        if (phases.isArray()) {
            String outcome = lastAgentOutcome(phases);
            if (!outcome.isEmpty()) {
                return outcome;
            }
        }
        if ("failed".equals(status) && workflow.has("error")) {
            return "[cron] SwarmFlow 执行失败: " + workflow.path("error").asText("");
        }
        return "";
    }

    private static String lastAgentOutcome(JsonNode phases) {
        for (int i = phases.size() - 1; i >= 0; i--) {
            JsonNode agents = phases.get(i).path("agents");
            if (!agents.isArray()) {
                continue;
            }
            for (int j = agents.size() - 1; j >= 0; j--) {
                String outcome = agents.get(j).path("outcome").asText("").trim();
                if (!outcome.isEmpty()) {
                    return outcome;
                }
            }
        }
        return "";
    }

    private static String normalizeWorkflowResultText(String result) {
        String text = result.trim();
        String prefix = "Workflow completed, result:";
        if (!text.startsWith(prefix)) {
            return text;
        }
        String remainder = text.substring(prefix.length()).trim();
        try {
            JsonNode parsed = MAPPER.readTree(remainder);
            if (parsed != null && parsed.isObject()) {
                for (String key : List.of("final_report", "executive_summary", "summary", "report")) {
                    String value = parsed.path(key).asText("").trim();
                    if (!value.isEmpty()) {
                        return value;
                    }
                }
            }
        } catch (JsonProcessingException exception) {
            LOG.debug("workflow result is not JSON", exception);
        }
        return remainder;
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException exception) {
            LOG.debug("close cron stream failed", exception);
        }
    }

    private static ZoneId resolveZone(String timezone) {
        try {
            return ZoneId.of(blankTo(timezone, DEFAULT_TIMEZONE));
        } catch (DateTimeParseException exception) {
            return ZoneId.of(DEFAULT_TIMEZONE);
        }
    }

    private static String timezoneName(CronExecutionRequest request) {
        return resolveZone(request.timezone()).getId();
    }

    private static String formatInstant(Instant instant, ZoneId zone) {
        if (instant == null) {
            return "";
        }
        return ZonedDateTime.ofInstant(instant, zone).format(ISO_OFFSET);
    }

    private static String stripSlash(String value) {
        String text = value == null ? "" : value.trim();
        while (text.endsWith("/") && text.length() > 1) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }

    private static String blankTo(String value, String fallback) {
        String text = value == null ? "" : value.trim();
        return text.isEmpty() ? fallback : text;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static final class ExecutionScope {
        private final CronExecutionSession session;
        private final CronExecutionRequest request;
        private final String requestId;
        private final AtomicInteger liveSeq;

        ExecutionScope(CronExecutionSession session, CronExecutionRequest request,
                String requestId, AtomicInteger liveSeq) {
            this.session = session;
            this.request = request;
            this.requestId = requestId;
            this.liveSeq = liveSeq;
        }

        CronExecutionSession session() {
            return session;
        }

        CronExecutionRequest request() {
            return request;
        }

        String requestId() {
            return requestId;
        }

        AtomicInteger liveSeq() {
            return liveSeq;
        }
    }

    private static final class ServerPushSubscription implements AutoCloseable {
        private volatile InputStream stream;
        private volatile boolean hasClosed;
        private volatile Future<?> future;

        void attach(InputStream value) {
            this.stream = value;
            if (hasClosed) {
                closeQuietly(value);
            }
        }

        void attachFuture(Future<?> value) {
            this.future = value;
            if (hasClosed) {
                value.cancel(true);
            }
        }

        boolean isClosed() {
            return hasClosed;
        }

        @Override
        public void close() {
            hasClosed = true;
            Future<?> current = future;
            if (current != null) {
                current.cancel(true);
            }
            closeQuietly(stream);
        }
    }

    private static final class StreamOutcome {
        private String finalText = "";
        private String fallbackText = "";
        private String leaderText = "";
        private String workflowText = "";
        private String error = "";
        private boolean hasSeenComplete;
        private boolean isInterrupted;
        private boolean isApprovalPaused;
        private boolean shouldStopStream;
        private boolean isTeamEndedEarly;
    }
}
