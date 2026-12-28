/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.GoalExecutionQuery;
import com.openjiuwen.service.spec.engine.GoalExecutionView;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.RemoteInvoker;
import com.openjiuwen.service.spec.engine.RunState;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.engine.WaitReason;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.SessionKey;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * The runtime engine.
 *
 * <p>It keeps a record of every goal, gives each input to the goal it belongs to, calls the agent
 * for a goal when the goal has its turn, and wakes a goal when what it waits for arrives.
 *
 * <p>Methods never block the calling thread. Work that may block, such as asking an agent to
 * classify an input, runs on the engine's own threads.
 *
 * <p>The engine owns its threads. Call {@link #close()} to stop them.
 *
 * @since 0.1.6
 */
public final class DefaultRuntimeEngine implements RuntimeEngine {

    private static final Logger log = LoggerFactory.getLogger(DefaultRuntimeEngine.class);

    private static final int RECEIPT_LIMIT = 10_000;

    private static final int DEFAULT_MAX_CONCURRENT_RUNS = 64;

    private static final String THREAD_PREFIX = "engine-run-";

    /** How many inputs may wait to be taken in before the engine answers that it is overloaded. */
    private static final int ADMISSION_QUEUE = 256;

    /** Metadata key that says how the agent classified the input. */
    public static final String KEY_INPUT_KIND = "runtime.inputKind";

    /** Metadata key for what a goal is about after the input changed it. */
    public static final String KEY_MODIFIED_DESCRIPTION = "runtime.modifiedDescription";

    /** Metadata key for the words of the user, when the input that changes a goal was replaced by
     * what the goal is about now. */
    public static final String KEY_INPUT_TEXT = "runtime.inputText";

    /** Value of the input kind for an input that changes a goal. */
    public static final String INPUT_KIND_MODIFICATION = "MODIFICATION";

    private static final long TURN_POLL_MILLIS = 100;

    private static final int REMOTE_WAIT_LIMIT_SECONDS = 120;

    private final Function<String, GoalAgentRegistration> agents;
    private final GoalInputRouter router;
    private final int maxConcurrentRuns;

    /** How many goals of one session may run at the same time. */
    private final int maxConcurrentGoalsPerSession;

    /** Writes what the engine knows about a session into the context shared by its goals. */
    private final SessionRecords sessions;

    /** The handler that started an agent, by agent identifier. It stops the agent when the engine closes. */
    private final Map<String, AgentHandler> starters = new ConcurrentHashMap<>();
    private final Registry registry;
    private final ExecutorService executor;

    /** Takes in inputs and controls. It is kept apart from the runs, so that runs that block never
     * stop an input from being accepted. */
    private final Scheduler admissionScheduler;
    private final RemoteCoordinator remote;
    private record MessageKey(SessionKey session, String messageId) {
    }

    private final Map<MessageKey, Receipt> receipts = new LinkedHashMap<>();

    private final GoalTransitions transitions;

    /** One entry per eligible session. Never take a goal or history lock while holding this lock. */
    private final Set<Registry.Session> ready = new LinkedHashSet<>();
    private int running;

    /**
     * Creates an engine.
     *
     * @param agents returns how an agent is hosted by its identifier: how a handler that runs is
     *     obtained, and how inputs are placed. Returns {@code null} for an agent that is not hosted.
     * @param remoteInvoker calls remote capabilities. {@code null} when remote calls are not
     *     supported, in which case a call fails and the failure is handed to the agent.
     * @param goalService manages the contexts of goals. {@code null} when no hosted agent works
     *     with goals.
     */
    public DefaultRuntimeEngine(Function<String, GoalAgentRegistration> agents, RemoteInvoker remoteInvoker,
            GoalService goalService) {
        this(agents, remoteInvoker, goalService, DEFAULT_MAX_CONCURRENT_RUNS, Clock.systemUTC());
    }

    /**
     * Creates an engine with explicit limits. Goals of one session may run at the same time.
     *
     * @param agents returns how an agent is hosted by its identifier. Returns {@code null} for an
     *     agent that is not hosted.
     * @param remoteInvoker calls remote capabilities; may be {@code null}
     * @param goalService manages the contexts of goals; may be {@code null}
     * @param newMaxConcurrentRuns how many runs may execute at the same time in the whole engine;
     *     at least 1
     * @param clock clock used for timestamps
     */
    public DefaultRuntimeEngine(Function<String, GoalAgentRegistration> agents, RemoteInvoker remoteInvoker,
            GoalService goalService, int newMaxConcurrentRuns, Clock clock) {
        this(agents, remoteInvoker, goalService, newMaxConcurrentRuns, clock, Integer.MAX_VALUE);
    }

    /**
     * Creates an engine with explicit limits.
     *
     * @param agents returns how an agent is hosted by its identifier. Returns {@code null} for an
     *     agent that is not hosted.
     * @param remoteInvoker calls remote capabilities; may be {@code null}
     * @param goalService manages the contexts of goals; may be {@code null}
     * @param newMaxConcurrentRuns how many runs may execute at the same time in the whole engine;
     *     at least 1
     * @param clock clock used for timestamps
     * @param newMaxConcurrentGoalsPerSession how many goals of one session may run at the same
     *     time; at least 1. The engine queues the other goals of the session until a running goal
     *     waits or closes.
     */
    public DefaultRuntimeEngine(Function<String, GoalAgentRegistration> agents, RemoteInvoker remoteInvoker,
            GoalService goalService, int newMaxConcurrentRuns, Clock clock, int newMaxConcurrentGoalsPerSession) {
        if (agents == null) {
            throw new IllegalArgumentException("agents is required");
        }
        if (newMaxConcurrentRuns < 1) {
            throw new IllegalArgumentException("maxConcurrentRuns must be at least 1");
        }
        this.agents = agents;
        if (newMaxConcurrentGoalsPerSession < 1) {
            throw new IllegalArgumentException("maxConcurrentGoalsPerSession must be at least 1");
        }
        this.maxConcurrentRuns = newMaxConcurrentRuns;
        this.maxConcurrentGoalsPerSession = newMaxConcurrentGoalsPerSession;
        this.sessions = new SessionRecords(goalService, clock);
        this.registry = new Registry(clock);
        this.router = new GoalInputRouter(agents, registry, goalService, sessions);
        this.executor = new ThreadPoolExecutor(newMaxConcurrentRuns, newMaxConcurrentRuns, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(newMaxConcurrentRuns), namedThreads(), new ThreadPoolExecutor.AbortPolicy()) {
            @Override
            protected void terminated() {
                // Stop shared agent resources only after the last active run has released its handler.
                transitions.close();
                registry.releaseHandlers(DefaultRuntimeEngine.this::releaseInstance);
                starters.values().forEach(AgentHandler::stop);
                starters.clear();
            }
        };
        int admissionThreads = Math.max(2, Math.min(4, newMaxConcurrentRuns));
        ExecutorService admission = new ThreadPoolExecutor(admissionThreads, admissionThreads, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(ADMISSION_QUEUE), namedAdmissionThreads(), new ThreadPoolExecutor.AbortPolicy());
        this.admissionScheduler = Schedulers.fromExecutorService(admission, "engine-admission");
        RemoteInvoker invoker = remoteInvoker == null ? new UnsupportedRemoteInvoker() : remoteInvoker;
        this.remote = new RemoteCoordinator(invoker, new RemoteListener());
        this.transitions = new GoalTransitions(goalService, sessions, registry, this::schedule);
        invoker.bind(remote::deliver);
    }

    /**
     * Tells the protocols that the user has to answer before the goal goes on.
     *
     * @param record the goal
     * @param messageId message the question answers to; may be {@code null}
     * @param question what the user is asked
     * @param request the request for the user, as the agent or the remote capability stated it
     */
    private void askUser(GoalRecord record, String messageId, String question, Map<String, Object> request) {
        record.events().emit(record.currentRunId(), messageId, EventType.INTERACTION_REQUIRED, request);
    }

    @Override
    public Mono<Receipt> submit(InboundMessage message) {
        return Mono.fromCallable(() -> acceptAndStart(message)).subscribeOn(admissionScheduler)
                .onErrorMap(RejectedExecutionException.class, DefaultRuntimeEngine::overloaded);
    }

    @Override
    public Flux<OutputEvent> subscribe(SubscriptionRequest request) {
        GoalRecord record = recordOf(request);
        if (record == null) {
            return Flux.error(new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.GOAL_NOT_FOUND, "nothing to subscribe to")));
        }
        if (request.agentId() != null && !record.agentId().equals(request.agentId())) {
            return Flux.error(new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.GOAL_NOT_FOUND, "nothing to subscribe to")));
        }
        if (request.subject() != null && !record.subject().equals(request.subject())) {
            return Flux.error(new EngineRequestException(RuntimeError.of(RuntimeErrorCode.TARGET_FORBIDDEN,
                    "the subscribed goal belongs to another session or user")));
        }
        return record.events().stream(request.afterSequence()).publishOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Receipt> control(ControlCommand command) {
        return Mono.fromCallable(() -> applyControl(command)).subscribeOn(admissionScheduler)
                .onErrorMap(RejectedExecutionException.class, DefaultRuntimeEngine::overloaded);
    }

    @Override
    public Mono<GoalExecutionView> goal(String goalId) {
        GoalRecord record = registry.goal(goalId);
        return Mono.justOrEmpty(record == null ? null : record.view());
    }

    @Override
    public Flux<GoalExecutionView> goals(GoalExecutionQuery query) {
        return Flux.fromIterable(registry.query(query));
    }

    @Override
    public Flux<OutputEvent> stream(InboundMessage message) {
        // Placing the input may ask the agent, which may take time: it runs on a thread of the
        // engine, so that the thread of the caller is free until the stream is subscribed to.
        return Mono.fromCallable(() -> accept(message)).subscribeOn(admissionScheduler)
                .onErrorMap(RejectedExecutionException.class, DefaultRuntimeEngine::overloaded)
                .flatMapMany(accepted -> {
            if (accepted.record() == null) {
                return Flux.error(new EngineRequestException(accepted.error()));
            }
            GoalRecord record = accepted.record();
            // The response stays open while a remote call settles, so that a caller who waits
            // sees the final answer of its input. It ends when the goal needs the user, closes,
            // stops on its own, or waits for a remote result for too long.
            long[] remoteWaitingSince = {-1L};
            Flux<Long> turnEnd = Flux.interval(Duration.ofMillis(TURN_POLL_MILLIS))
                    .filter(tick -> DefaultRuntimeEngine.turnEnded(record, remoteWaitingSince)).take(1);
            // The subscriber is attached before the goal starts, so that it also receives the
            // transient events of the first run.
            // End the turn upstream of the asynchronous boundary so queued frames are drained.
            return record.events().streamLive()
                    .takeUntil(event -> message.messageId().equals(event.messageId()) && event.type() == EventType.ERROR)
                    .takeUntilOther(turnEnd)
                    .publishOn(Schedulers.boundedElastic()).doOnSubscribe(ignored -> start(accepted));
        });
    }

    /**
     * Stops the engine's threads. A run that is executing finishes its current call to the agent.
     */
    public void close() {
        admissionScheduler.dispose();
        synchronized (ready) {
            executor.shutdown();
        }
    }

    private Receipt acceptAndStart(InboundMessage message) {
        Accepted accepted = accept(message);
        if (accepted.record() != null) {
            start(accepted);
        }
        return accepted.receipt();
    }

    /**
     * Gives an input to the goal it belongs to.
     *
     * @param message the input
     * @return the goal, or the run without a goal, that received the input and the receipt. The
     *     record is {@code null} when the input was rejected
     */
    private Accepted accept(InboundMessage message) {
        MessageKey key = new MessageKey(message.subject().sessionKey(message.agentId(), message.sessionId()),
                message.messageId());
        Receipt seen = receiptOf(key);
        if (seen != null) {
            return new Accepted(null, seen, null, false);
        }
        Accepted accepted;
        try {
            GoalInputRouter.Routed routed = router.route(message);
            GoalRecord record = routed.record();
            boolean idle = record.offer(routed.message());
            Registry.Session session = registry.session(record.agentId(), record.sessionId());
            synchronized (record) {
                registry.remember(session, message.subject(), record.goalId(), true, message.text());
                if (message.trigger() == Trigger.USER_INPUT) {
                    sessions.input(record, message.text());
                }
            }
            Receipt receipt = record.hasGoal() ? Receipt.forGoal(message.messageId(), record.goalId())
                    : Receipt.forRun(message.messageId(), record.id());
            accepted = new Accepted(record, receipt, null, idle);
        } catch (EngineRequestException rejection) {
            accepted = new Accepted(null, Receipt.rejected(message.messageId(), rejection.getError().message()),
                    rejection.getError(), false);
        }
        remember(key, accepted.receipt());
        return accepted;
    }

    /**
     * Ends the input with the question of the agent: the user has to say which goal the input
     * belongs to. No goal is started.
     *
     * @param record the record that carries the question
     */
    private void askWhichGoal(GoalRecord record) {
        record.events().emit(record.currentRunId(), null, EventType.CLARIFICATION_REQUIRED, record.clarification());
        record.closeAdmission();
        record.events().completeAll();
        registry.retainClosed();
    }

    private GoalRecord recordOf(SubscriptionRequest request) {
        return request.goalId() != null ? registry.goal(request.goalId())
                : registry.runWithoutGoal(request.runId());
    }

    private Receipt applyControl(ControlCommand command) {
        String name = command.action().name();
        String goalId = command.target().goalId();
        GoalRecord record = goalId != null ? registry.goal(goalId)
                : registry.runWithoutGoal(command.target().runId());
        boolean missing = record == null || !record.agentId().equals(command.agentId())
                || !record.sessionId().equals(command.sessionId())
                || !record.subject().equals(command.subject()) || !record.isOpen();
        if (missing) {
            return Receipt.rejected(name, "the addressed goal does not exist or is closed");
        }
        if (command.action() == ControlAction.CANCEL_RUN) {
            record.cancelCurrentRun();
            return receiptFor(name, record);
        }
        if (!record.hasGoal()) {
            return Receipt.rejected(name, "goal control requires a goal target");
        }
        try {
            return askAgentToControl(record, command.subject(), command.action());
        } catch (EngineRequestException closed) {
            return Receipt.rejected(name, closed.getError().message());
        }
    }

    private Receipt askAgentToControl(GoalRecord record, TrustedSubject subject, ControlAction action) {
        InboundMessage input = new InboundMessage(record.agentId(), record.sessionId(),
                "control-" + action + "-" + record.id(), subject, List.of(), Target.goal(record.id()), Trigger.CONTROL,
                Map.of(Requests.KEY_CONTROL, action.name()));
        if (record.offer(input)) {
            schedule(record);
        }
        return receiptFor(input.messageId(), record);
    }

    private static Receipt receiptFor(String messageId, GoalRecord record) {
        return record.hasGoal() ? Receipt.forGoal(messageId, record.goalId())
                : Receipt.forRun(messageId, record.id());
    }

    private void start(Accepted accepted) {
        GoalRecord record = accepted.record();
        if (record.clarification() != null) {
            // The agent asked which goal the input belongs to: nothing is run.
            askWhichGoal(record);
            return;
        }
        if (record.hasGoal() && record.takeCreationPending()) {
            transitions.created(record);
        }
        if (accepted.idle()) {
            schedule(record);
        }
    }

    /** Starts the goals of a session that have their turn. */
    private void schedule(GoalRecord record) {
        Registry.Session session = registry.session(record.agentId(), record.sessionId());
        synchronized (ready) {
            session.pending().addLast(record);
            dispatch(session);
        }
    }

    /** Called under the scheduling lock. Rotate eligible sessions after each grant. */
    private void dispatch(Registry.Session changed) {
        if (!changed.pending().isEmpty() && changed.running() < maxConcurrentGoalsPerSession) {
            ready.add(changed);
        }
        while (running < maxConcurrentRuns && !ready.isEmpty() && !executor.isShutdown()) {
            Registry.Session session = ready.iterator().next();
            ready.remove(session);
            GoalRecord record = session.pending().removeFirst();
            session.enter();
            running++;
            executor.execute(() -> run(session, record));
            if (!session.pending().isEmpty() && session.running() < maxConcurrentGoalsPerSession) {
                ready.add(session);
            }
        }
    }

    private void run(Registry.Session session, GoalRecord record) {
        try {
            InboundMessage input = record.beginExecution();
            if (input != null) {
                process(record, session, input);
            }
        } catch (RuntimeException | Error failure) {
            log.error("Run failed in the engine goalId={}", record.id(), failure);
            record.events().emit(record.currentRunId(), null, EventType.ERROR,
                    RuntimeError.of(RuntimeErrorCode.EXECUTION_FAILED, "the runtime failed while running the goal"));
            record.events().emit(record.currentRunId(), null, EventType.RUN_STATE, RunState.FAILED);
            record.setWaitingFor(null);
        } finally {
            try {
                settle(record);
            } finally {
                boolean more = record.endExecution();
                synchronized (ready) {
                    running--;
                    session.leave();
                    if (more) {
                        session.pending().addLast(record);
                    }
                    dispatch(session);
                }
            }
        }
    }

    private void process(GoalRecord record, Registry.Session session, InboundMessage input) {
        if (input.trigger() == Trigger.EXTERNAL_RESULT) {
            if (record.remoteOrigin() == null) {
                return;
            }
            if (record.isPutAside()) {
                record.parkResult(input);
                return;
            }
            consumeRemote(record, session, input);
            return;
        }
        ControlAction action = router.action(record, input);
        if (action == ControlAction.RESUME_GOAL && !record.isPutAside()) {
            rejectInput(record, input, "目标没有挂起，无法恢复。");
            return;
        }
        if (record.isPutAside() && action == null && !GoalInputRouter.modification(input)) {
            record.events().emit(record.currentRunId(), input.messageId(), EventType.RESULT,
                    "目标已暂停。请明确要求继续办理，或取消目标。");
            return;
        }
        if (record.remoteOrigin() != null && action == ControlAction.PAUSE_GOAL) {
            pauseRemote(record, input);
            return;
        }
        if (action == ControlAction.RESUME_GOAL) {
            if (record.remoteOrigin() != null) {
                resumeRemote(record, session);
                return;
            }
            input = GoalInputRouter.routeControl(input, record, action, input.content()).message();
        }
        if (record.remoteOrigin() != null && input.trigger() == Trigger.USER_INPUT) {
            boolean change = GoalInputRouter.modification(input);
            if (change && record.remoteAwaitingAnswer() != null && remote.onlyQuestion(record)) {
                // A proposed change supersedes an unanswered question, never an in-flight transaction.
                remote.cancelGoal(record.goalId());
                record.setRemoteOrigin(null);
            } else if (change) {
                rejectInput(record, input, "请先核实在途操作的结果，再变更目标。");
                return;
            } else if (record.remoteAwaitingAnswer() != null && record.remoteQuestion() != null) {
                record.setRemoteQuestion(null);
                record.setLastQuestion(null);
                record.setWaitingFor(WaitReason.EXTERNAL_RESULT);
                transitions.sync(record, GoalStatus.WAITING, GoalWaitReason.EXTERNAL_RESULT);
                remote.reply(record, input.text());
                return;
            } else {
                rejectInput(record, input, "正在等待原操作的结果，请等待回执。");
                return;
            }
        }
        execute(record, session, input);
    }

    private static void rejectInput(GoalRecord record, InboundMessage input, String message) {
        record.events().emit(record.currentRunId(), input.messageId(), EventType.ERROR,
                RuntimeError.of(RuntimeErrorCode.INVALID_INPUT, message));
    }

    private void pauseRemote(GoalRecord record, InboundMessage input) {
        if (!record.isPutAside()) {
            transitions.pauseRemote(record);
            record.setWaitingFor(null);
            record.setLastQuestion(null);
        }
        record.events().emit(record.currentRunId(), input.messageId(), EventType.RESULT,
                "目标已暂停。已发出的操作可能继续执行，恢复后将接续原操作。");
    }

    /** Only a user continuation can release a parked result or reopen the original question. */
    private void resumeRemote(GoalRecord record, Registry.Session session) {
        transitions.sync(record, GoalStatus.ACTIVE, null);
        InboundMessage result = record.takeParkedResult();
        if (result != null) {
            consumeRemote(record, session, result);
        } else if (record.remoteQuestion() != null && record.remoteAwaitingAnswer() != null) {
            presentQuestion(record, record.remoteAwaitingAnswer(), record.remoteQuestion());
        } else {
            record.setWaitingFor(WaitReason.EXTERNAL_RESULT);
            transitions.sync(record, GoalStatus.WAITING, GoalWaitReason.EXTERNAL_RESULT);
        }
    }

    private void consumeRemote(GoalRecord record, Registry.Session session, InboundMessage input) {
        if (input.target().operationId() != null) {
            if (input.target().operationId().equals(record.remoteAwaitingAnswer())) {
                presentQuestion(record, input.target().operationId(), input.metadata().get("question"));
            }
            return;
        }
        record.setRemoteOrigin(null);
        execute(record, session, input);
    }

    private void presentQuestion(GoalRecord record, String operationId, Object question) {
        record.setRemoteQuestion(question);
        record.setWaitingFor(WaitReason.USER_INPUT);
        record.setLastQuestion(String.valueOf(question));
        transitions.sync(record, GoalStatus.WAITING, GoalWaitReason.USER_INPUT);
        askUser(record, null, String.valueOf(question), Map.of("operationId", operationId,
                "message", question, "question", question));
        synchronized (record) {
            sessions.answer(record, String.valueOf(question));
        }
    }

    private void execute(GoalRecord record, Registry.Session session, InboundMessage input) {
        AgentHandler handler = record.handler();
        if (handler == null) {
            GoalAgentRegistration agent = agents.apply(record.agentId());
            if (agent == null) {
                throw new IllegalStateException("Agent is no longer hosted: " + record.agentId());
            }
            handler = agent.handlers().get();
            record.setHandler(handler);
            try {
                handler.start();
            } catch (RuntimeException | Error failure) {
                releaseInstance(record);
                throw failure;
            }
            starters.putIfAbsent(record.agentId(), handler);
        }
        String runId = record.newRunId();
        // A run takes the goal up again, whichever way it was started.
        boolean resumed = record.isPutAside() || record.waitingFor() != null || input.trigger() == Trigger.EXTERNAL_RESULT;
        record.setWaitingFor(null);
        record.setLastQuestion(null);
        if (resumed) {
            transitions.sync(record, GoalStatus.ACTIVE, null);
        }
        record.events().emit(runId, input.messageId(), EventType.RUN_STATE, RunState.RUNNING);
        String control = input.trigger() == Trigger.CONTROL
                ? String.valueOf(input.metadata().get(Requests.KEY_CONTROL)) : null;
        ServeRequest request = Requests.forInput(record, input, remoteResults(input), control, runId,
                sessions::sharedFor);
        AgentRunner.Emitter emitter = (type, payload, messageId) -> {
            record.events().emit(runId, messageId, type, payload);
            if (type == EventType.MESSAGE && payload instanceof Map<?, ?> map && "message".equals(map.get("event"))
                    && map.get("content") instanceof String text && !text.isBlank()) {
                // What the agent told the user besides its answer is part of the conversation.
                synchronized (record) {
                    sessions.message(record, text);
                }
            }
        };
        AgentRunner.Round round = new AgentRunner(handler).run(record, request, emitter, input.messageId());
        finish(record, session, input, round);
        record.events().emit(runId, input.messageId(), EventType.RUN_STATE, stateOf(round));
    }

    private void finish(GoalRecord record, Registry.Session session, InboundMessage input, AgentRunner.Round round) {
        switch (round.outcome()) {
            case WAITING_FOR_USER:
                for (Map<String, Object> interrupt : round.interrupts()) {
                    String question = String.valueOf(interrupt.get("message"));
                    registry.remember(session, record.subject(), record.goalId(), false, question);
                    record.setLastQuestion(question);
                    askUser(record, input.messageId(), question, interrupt);
                    synchronized (record) {
                        sessions.answer(record, question);
                    }
                }
                record.setWaitingFor(WaitReason.USER_INPUT);
                transitions.sync(record, GoalStatus.WAITING, GoalWaitReason.USER_INPUT);
                break;
            case WAITING_FOR_REMOTE:
                record.setWaitingFor(WaitReason.EXTERNAL_RESULT);
                record.setRemoteOrigin(input);
                remote.start(record, round.remoteCalls(), record.subject());
                transitions.sync(record, GoalStatus.WAITING, GoalWaitReason.EXTERNAL_RESULT);
                break;
            case ENDED:
                record.events().emit(record.currentRunId(), input.messageId(), EventType.RESULT, round.result());
                synchronized (record) {
                    registry.remember(session, record.subject(), record.goalId(), false,
                            textOf(round.result()));
                    sessions.answer(record, textOf(round.result()));
                }
                if (!record.hasGoal()) {
                    record.closeAdmission();
                }
                break;
            case FAILED:
                record.events().emit(record.currentRunId(), input.messageId(), EventType.ERROR, round.error());
                if (!record.hasGoal()) {
                    record.closeAdmission();
                }
                break;
            case CANCELLED:
            default:
                if (!record.hasGoal()) {
                    record.closeAdmission();
                }
                break;
        }
    }

    /**
     * Checks whether the agent closed the goal, and lets go of the handler of the goal when it did.
     */
    private void settle(GoalRecord record) {
        if (!record.hasGoal()) {
            releaseInstance(record);
            if (!record.isOpen()) {
                record.events().completeAll();
                record.release();
                registry.retainClosed();
            }
            return;
        }
        if (!record.isOpen() || transitions.reconcile(record)) {
            record.closeAdmission();
            for (InboundMessage pending : record.drainPending()) {
                if (pending.trigger() != Trigger.EXTERNAL_RESULT) {
                    record.events().emit(record.currentRunId(), pending.messageId(), EventType.ERROR,
                            RuntimeError.of(RuntimeErrorCode.GOAL_CLOSED, "目标已关闭，排队中的请求未执行。"));
                }
            }
            releaseInstance(record);
            // Nothing waits for the goal any more: remote operations are dropped, and what only
            // a run needs is released. The history of the goal stays readable.
            remote.cancelGoal(record.goalId());
            record.events().completeAll();
            record.release();
            registry.retainClosed();
            log.info("Goal closed goalId={}", record.goalId());
        }
    }

    private void releaseInstance(GoalRecord record) {
        AgentHandler instance = record.handler();
        record.setHandler(null);
        if (instance instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception failure) {
                log.warn("Handler of the goal was not closed goalId={}", record.goalId(), failure);
            }
        }
    }

    private static RunState stateOf(AgentRunner.Round round) {
        return switch (round.outcome()) {
            case FAILED -> RunState.FAILED;
            case CANCELLED -> RunState.CANCELLED;
            default -> RunState.ENDED;
        };
    }

    /**
     * Whether the turn of an input is over. The turn is over when the goal closed, when it needs
     * the user, when it stopped without waiting, or when it has waited for a remote result longer
     * than {@link #REMOTE_WAIT_LIMIT_SECONDS}.
     *
     * @param record the goal
     * @param remoteWaitingSince first tick at which the goal was seen waiting for a remote result
     * @return {@code true} when no further output is expected for this input
     */
    static boolean turnEnded(GoalRecord record, long[] remoteWaitingSince) {
        if (!record.isOpen()) {
            // Completion of the event stream follows the final result and queued rejections.
            return false;
        }
        if (record.waitingFor() == WaitReason.EXTERNAL_RESULT) {
            if (remoteWaitingSince[0] < 0L) {
                remoteWaitingSince[0] = System.nanoTime();
                return false;
            }
            return System.nanoTime() - remoteWaitingSince[0] > Duration.ofSeconds(REMOTE_WAIT_LIMIT_SECONDS).toNanos();
        }
        return record.isIdle();
    }

    private static String textOf(Object result) {
        return result == null ? null : result instanceof CharSequence ? result.toString() : null;
    }

    private static RemoteCoordinator.Results remoteResults(InboundMessage input) {
        Object raw = input.metadata().get(Requests.KEY_REMOTE_RESULTS);
        if (raw instanceof RemoteCoordinator.Results batch) {
            return batch;
        }
        Map<String, String> results = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            map.forEach((key, value) -> results.put(String.valueOf(key), String.valueOf(value)));
        }
        return new RemoteCoordinator.Results(results, Map.of());
    }

    private synchronized Receipt receiptOf(MessageKey key) {
        return receipts.get(key);
    }

    private synchronized void remember(MessageKey key, Receipt receipt) {
        if (receipts.size() >= RECEIPT_LIMIT) {
            receipts.remove(receipts.keySet().iterator().next());
        }
        receipts.put(key, receipt);
    }

    /** Says that the engine cannot take more inputs now; the caller can retry. */
    private static EngineRequestException overloaded(RejectedExecutionException rejection) {
        return new EngineRequestException(RuntimeError.of(RuntimeErrorCode.OVERLOADED,
                "the runtime cannot take more inputs now; retry later"));
    }

    private static ThreadFactory namedAdmissionThreads() {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, "engine-admission-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private static ThreadFactory namedThreads() {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, THREAD_PREFIX + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /** An input together with the record that received it. */
    private record Accepted(GoalRecord record, Receipt receipt, RuntimeError error, boolean idle) {
    }

    /** Receives what the remote coordinator cannot handle by itself. */
    private final class RemoteListener implements RemoteCoordinator.Listener {

        @Override
        public void onResults(GoalRecord record, RemoteCoordinator.Results results, boolean failed) {
            InboundMessage origin = record.remoteOrigin();
            if (origin == null || !record.isOpen()) {
                return;
            }
            Map<String, Object> metadata = new LinkedHashMap<>(origin.metadata());
            // How the user's input was placed applies to that input only, not to the result.
            metadata.remove(KEY_INPUT_KIND);
            metadata.remove(KEY_MODIFIED_DESCRIPTION);
            metadata.remove(Requests.KEY_CONTROL);
            metadata.put(Requests.KEY_REMOTE_RESULTS, results);
            InboundMessage input = new InboundMessage(record.agentId(), record.sessionId(),
                    "remote-" + origin.messageId(), record.subject(), origin.content(), Target.none(),
                    Trigger.EXTERNAL_RESULT, metadata);
            if (record.offer(input)) {
                schedule(record);
            }
        }

        @Override
        public void onQuestion(GoalRecord record, String operationId, Object question) {
            InboundMessage input = new InboundMessage(record.agentId(), record.sessionId(), operationId,
                    record.subject(), List.of(), new Target(record.goalId(), null, null, operationId),
                    Trigger.EXTERNAL_RESULT, Map.of("question", question));
            if (record.isOpen() && record.offer(input)) {
                schedule(record);
            }
        }
    }
}
