/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.ResponseChannel;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AResponse;
import com.openjiuwen.service.server.session.FileSessionStore;
import com.openjiuwen.service.server.session.SessionCreateRequest;
import com.openjiuwen.service.server.skill.FileTrees;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.Ordered;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Runs the agent through the same path as a chat message, with a channel that only collects the outcome.
 *
 * <p>Session storage and workspace of a run lie in a temporary directory of their own, so {@code session.list} never
 * shows the run and nothing of it stays. The shared directories are copied into that workspace, see
 * {@link SilentWorkspace}: the prompt may name them by their absolute paths, and what the agent changed is written back
 * only when it finished without an error.
 *
 * @since 2026-12-28
 */
public final class SilentAgentRunner implements SilentAgentRun, ApplicationListener<ContextClosedEvent>, Ordered {
    private static final Logger log = LoggerFactory.getLogger(SilentAgentRunner.class);

    /** Python has no limit of its own here; without one a model that never finishes would hold a thread for ever. */
    private static final Duration LIMIT = Duration.ofMinutes(30);
    private static final long REPEAT_STOP_MILLIS = 1000L;
    private static final String FAILED = "The agent run failed";

    /**
     * Codes whose text this server wrote for the user. Every other error may repeat an address or the text of a
     * transport exception, and the callers show the outcome to the user.
     */
    private static final Set<String> SHOWN_CODES = Set.of(AgentServerHandler.CODE_MODEL_NOT_CONFIGURED,
            ChatExecution.CODE_APPROVAL_IMPOSSIBLE, ChatExecution.CODE_PRESET_UNAVAILABLE);
    private static final String SHUTTING_DOWN = "The server is shutting down";

    private final Supplier<AgentServerHandler> handler;
    private final Duration limit;
    private final Set<Turn> turns = ConcurrentHashMap.newKeySet();
    private final ScheduledThreadPoolExecutor timer;

    /**
     * Creates the runner.
     *
     * @param handler the request handler, asked for at the first run because it depends on the skill RPCs itself
     */
    public SilentAgentRunner(Supplier<AgentServerHandler> handler) {
        this(handler, LIMIT);
    }

    /**
     * Creates the runner with another time limit.
     *
     * @param handler the request handler
     * @param limit longest duration of a run
     */
    SilentAgentRunner(Supplier<AgentServerHandler> handler, Duration limit) {
        this.handler = handler;
        this.limit = limit;
        this.timer = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = Executors.defaultThreadFactory().newThread(task);
            thread.setName("silent-agent-limit");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((failed, error) ->
                    log.error("The thread {} ended with an error", failed.getName(), error));
            return thread;
        });
        this.timer.setRemoveOnCancelPolicy(true);
    }

    @Override
    public Outcome run(E2ARequestContext request, Task task) {
        Path directory = null;
        try {
            directory = Files.createTempDirectory("jiuwenswarm_silent_run_").toRealPath();
            SilentWorkspace workspace = SilentWorkspace.create(directory.resolve("workspace"), task.directories());
            Outcome outcome = runIn(directory, request, task, workspace.localize(task.prompt()));
            if (outcome.isSuccess()) {
                workspace.writeBack();
            }
            return outcome;
        } catch (IOException error) {
            log.warn("The files of a silent run failed, request_id={}", request.requestId(), error);
            return new Outcome("The files of the agent run cannot be read or written");
        } finally {
            delete(directory);
        }
    }

    private Outcome runIn(Path directory, E2ARequestContext origin, Task task, String prompt) {
        AgentServerHandler agent = handler.get();
        Turn turn = null;
        Future<?> expiry = null;
        try {
            FileSessionStore sessions = new FileSessionStore(directory.resolve("sessions"));
            String sessionId = sessions.create(new SessionCreateRequest(UUID.randomUUID().toString(),
                    origin.channel(), "", "", "agent", "work", agent.requestedModel(origin), "",
                    directory.resolve("workspace").toString())).metadata().sessionId();
            Turn started = new Turn(agent, sessionId);
            turn = started;
            turns.add(turn);
            // A runner that is shut down refuses this; one that is shut down later finds the turn in the set.
            // Repeated, because a tool may swallow the interrupt and let the agent go on.
            expiry = timer.scheduleWithFixedDelay(() -> started.stop("The agent run exceeded its time limit"),
                    limit.toMillis(), REPEAT_STOP_MILLIS, TimeUnit.MILLISECONDS);
            agent.chatApart(message(origin, sessionId, task, prompt), sessions, directory, turn);
            return turn.outcome();
        } catch (RejectedExecutionException shutDown) {
            return new Outcome(SHUTTING_DOWN);
        } catch (RuntimeException error) {
            // A caller in the background has nobody to throw to.
            log.warn("A silent run failed, request_id={}", origin.requestId(), error);
            return new Outcome(FAILED);
        } finally {
            if (expiry != null) {
                expiry.cancel(false);
            }
            if (turn != null) {
                turns.remove(turn);
            }
        }
    }

    /**
     * Builds the chat message. Only identity, model and language come from the original request.
     *
     * @param origin the request that asks for the run
     * @param sessionId the session created for the run
     * @param task the task, for the skills it names
     * @param prompt the prompt of the task, with paths the agent can open
     * @return a chat request on the session of the run
     */
    private static E2ARequestContext message(E2ARequestContext origin, String sessionId, Task task, String prompt) {
        String requestId = origin.requestId() + "-silent";
        Map<String, Object> params = new LinkedHashMap<>();
        params.put(E2ARequestContext.SESSION_ID_KEY, sessionId);
        params.put("query", prompt);
        params.put("skills", task.skills());
        for (String key : new String[] {"preferred_response_language", "language"}) {
            if (origin.params().get(key) != null) {
                params.put(key, origin.params().get(key));
            }
        }
        Map<String, Object> metadata = new LinkedHashMap<>(origin.metadata());
        metadata.put("request_id", requestId);
        return new E2ARequestContext("chat.send", params, sessionId, requestId, origin.userId(), origin.channel(), true,
                metadata, origin.tenantIdentity());
    }

    private static void delete(Path directory) {
        if (directory == null) {
            return;
        }
        try {
            FileTrees.delete(directory);
        } catch (IOException error) {
            log.warn("The directory of a silent run remains, directory={}", directory, error);
        }
    }

    /**
     * Stops every run and refuses new ones.
     *
     * @param event the application context begins to close
     */
    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
        timer.shutdownNow();
        turns.forEach(turn -> turn.stop(SHUTTING_DOWN));
    }

    /**
     * Comes before the listener of the SDK that cancels all streams: the end of a turn cancelled there cannot be told
     * from a normal one.
     *
     * @return the highest precedence
     */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    /** One run as its channel sees it. */
    private static final class Turn implements ResponseChannel {
        private final AgentServerHandler agent;
        private final String sessionId;
        private volatile String stopReason = "";
        private String error = "";
        private boolean isEnded;

        Turn(AgentServerHandler agent, String sessionId) {
            this.agent = agent;
            this.sessionId = sessionId;
        }

        synchronized void stop(String reason) {
            // In this order: an agent that is not built yet sees the reason, a running one the interrupt.
            if (stopReason.isEmpty()) {
                stopReason = reason;
            }
            agent.stopAgent(sessionId);
        }

        @Override
        public synchronized void send(E2AResponse response) {
            isEnded |= response.isFinalFrame();
            // The first error is the cause, later ones follow from it.
            if (error.isEmpty()) {
                error = errorOf(response);
            }
        }

        private String errorOf(E2AResponse response) {
            Map<String, Object> body = response.body();
            if (E2AConstants.KIND_ERROR.equals(response.responseKind())) {
                return textOf(body.get(E2AResponse.BODY_DETAILS), sessionId);
            }
            if (body.get(E2AResponse.BODY_DELTA) instanceof Map<?, ?> event) {
                if (E2AResponse.EVENT_CHAT_ERROR.equals(event.get(E2AResponse.BODY_EVENT_TYPE))) {
                    return textOf(event, sessionId);
                }
                if (Boolean.TRUE.equals(event.get("cancelled"))) {
                    return "The agent run was cancelled";
                }
            }
            return "";
        }

        @Override
        public void close() {
            // The run ends when the handler returns.
        }

        @Override
        public boolean isCancelled() {
            return !stopReason.isEmpty();
        }

        synchronized Outcome outcome() {
            if (!stopReason.isEmpty()) {
                return new Outcome(stopReason);
            }
            return new Outcome(isEnded || !error.isEmpty() ? error : "The agent run ended without an answer");
        }

        private static String textOf(Object details, String sessionId) {
            if (details instanceof Map<?, ?> values) {
                String code = String.valueOf(values.get("code"));
                if (SHOWN_CODES.contains(code)) {
                    return String.valueOf(values.get("error"));
                }
                log.warn("The agent of a silent run failed, session_id={} code={}", sessionId, code);
            }
            return FAILED;
        }
    }
}
