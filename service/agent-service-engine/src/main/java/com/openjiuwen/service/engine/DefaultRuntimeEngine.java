/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;
import com.openjiuwen.service.goal.DefaultGoalService;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.InputDecisionException;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalNotFoundException;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.goal.GoalValidationException;

import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.security.EntryAccess;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;

import com.openjiuwen.service.spec.engine.GoalView;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.InputContext;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.Receipt;
import com.openjiuwen.service.spec.engine.RemoteInvoker;
import com.openjiuwen.service.spec.engine.RunState;

import java.time.Duration;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.SubscriptionRequest;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.engine.WaitReason;
import com.openjiuwen.service.spec.goal.CreateGoal;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.goal.GoalSummary;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.util.Iterator;
import java.util.LinkedHashMap;
import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.ContentPart;

import java.util.ArrayList;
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
    private final GoalService goals;
    private final int maxConcurrentRuns;

    /** How many goals of one session may run at the same time. */
    private final int maxConcurrentGoalsPerSession;

    /** Writes what the engine knows about a session into the context shared by its goals. */
    private final SessionRecords sessions;

    /** The handler that started an agent, by agent identifier. It stops the agent when the engine closes. */
    private final Map<String, AgentHandler> starters = new ConcurrentHashMap<>();
    private final Registry registry;
    private final ExecutorService executor;
    private final Scheduler scheduler;

    /** Takes in inputs and controls. It is kept apart from the runs, so that runs that block never
     * stop an input from being accepted. */
    private final ExecutorService admission;

    private final Scheduler admissionScheduler;
    private final RemoteCoordinator remote;
    private final RemoteInvoker remoteInvoker;
    private final Map<InputKey, Receipt> receipts = new LinkedHashMap<>();
    private final Set<InputKey> admitting = ConcurrentHashMap.newKeySet();
    private final FineGrainedAuthorizer authorizer;

    private record InputKey(TrustedSubject subject, String agent, String session, String message) {
    }

    /** Whether the goal service itself tells every change of the state of a goal. */
    private final boolean serviceTellsChanges;

    /** Sessions whose work waits for capacity of the engine, oldest first. */
    private final java.util.concurrent.ConcurrentLinkedQueue<String> postponed = new java.util.concurrent.ConcurrentLinkedQueue<>();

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
        this(agents, remoteInvoker, goalService, newMaxConcurrentRuns, clock, newMaxConcurrentGoalsPerSession, null);
    }

    /** Applies the optional host policy in addition to the engine's immutable ownership checks. */
    public DefaultRuntimeEngine(Function<String, GoalAgentRegistration> agents, RemoteInvoker remoteInvoker,
            GoalService goalService, int newMaxConcurrentRuns, Clock clock, int newMaxConcurrentGoalsPerSession,
            FineGrainedAuthorizer authorizer) {
        this.authorizer = authorizer;
        if (agents == null) {
            throw new IllegalArgumentException("agents is required");
        }
        if (newMaxConcurrentRuns < 1) {
            throw new IllegalArgumentException("maxConcurrentRuns must be at least 1");
        }
        this.agents = agents;
        this.goals = goalService;
        if (newMaxConcurrentGoalsPerSession < 1) {
            throw new IllegalArgumentException("maxConcurrentGoalsPerSession must be at least 1");
        }
        this.maxConcurrentRuns = newMaxConcurrentRuns;
        this.maxConcurrentGoalsPerSession = newMaxConcurrentGoalsPerSession;
        this.sessions = new SessionRecords(goalService, clock);
        this.registry = new Registry(clock);
        this.executor = new ThreadPoolExecutor(newMaxConcurrentRuns, newMaxConcurrentRuns, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(newMaxConcurrentRuns), namedThreads(), new ThreadPoolExecutor.AbortPolicy());
        this.scheduler = Schedulers.fromExecutorService(executor, "engine");
        int admissionThreads = Math.max(2, Math.min(4, newMaxConcurrentRuns));
        this.admission = new ThreadPoolExecutor(admissionThreads, admissionThreads, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(ADMISSION_QUEUE), namedAdmissionThreads(), new ThreadPoolExecutor.AbortPolicy());
        this.admissionScheduler = Schedulers.fromExecutorService(admission, "engine-admission");
        this.remoteInvoker = remoteInvoker == null ? new UnsupportedRemoteInvoker() : remoteInvoker;
        this.remote = new RemoteCoordinator(this.remoteInvoker, new RemoteListener());
        this.remoteInvoker.bind(remote::deliver);
        // The default service tells every change of the state of a goal at once. Any other
        // service is asked for the state when the engine changed it and when a run ends.
        serviceTellsChanges = goalService instanceof com.openjiuwen.service.goal.DefaultGoalService;
        if (goalService instanceof com.openjiuwen.service.goal.DefaultGoalService service) {
            service.addListener(this::onGoalChange);
        }
    }

    /**
     * Tells the protocols that the state of a goal changed.
     *
     * @param change the change made by the goal service
     */
    private void onGoalChange(com.openjiuwen.service.goal.DefaultGoalService.GoalChange change) {
        GoalRecord record = registry.goal(change.goalId());
        if (record == null) {
            return;
        }
        announce(record, change.previous(), change.context());
    }

    /**
     * Tells the protocols that the state of a goal changed, when the service did not tell it itself.
     *
     * @param record the goal
     * @param force whether to tell the state even when it seems unchanged; the reason may have
     *     changed, which the engine does not keep
     */
    private void announceIfChanged(GoalRecord record, boolean force) {
        if (goals == null) {
            return;
        }
        try {
            GoalContext context = goals.read(record.goalId());
            if (force || context.getStatus() != record.announcedStatus()) {
                announce(record, record.announcedStatus(), context);
            }
        } catch (GoalNotFoundException missing) {
            // The goal is gone; nothing is told about it.
        }
    }

    /**
     * Emits the event of a change of the state of a goal.
     *
     * @param record the goal
     * @param previous the state before the change; {@code null} when the goal was just created
     * @param context the goal after the change
     */
    private void announce(GoalRecord record, GoalStatus previous, GoalContext context) {
        GoalStateChange.Kind kind;
        if (previous == null) {
            kind = GoalStateChange.Kind.CREATED;
        } else {
            kind = switch (context.getStatus()) {
                case WAITING -> GoalStateChange.Kind.WAITING;
                case SUSPENDED -> GoalStateChange.Kind.SUSPENDED;
                case CLOSED -> GoalStateChange.Kind.CLOSED;
                default -> GoalStateChange.Kind.RESUMED;
            };
        }
        record.setAnnouncedStatus(context.getStatus());
        // How the goal stands is part of what all goals of the session share.
        sessions.goal(record, null);
        record.events().emit(record.currentRunId(), record.currentMessageId(), EventType.GOAL_STATE, new GoalStateChange(context.getGoalId(),
                kind, context.getDescription(), context.getWaitReason(), context.getSuspendReason(), context.getOutcome(),
                context.getCloseReason(), context.getConclusionDescription()));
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

    /**
     * Makes the goal service know that the goal waits, or waits no longer. The runtime engine decides
     * this when a run of the agent ends, so it is the engine that records it.
     *
     * @param record the goal
     * @param status the state of the goal
     * @param reason why the goal waits; {@code null} when it does not
     */
    private void syncStatus(GoalRecord record, GoalStatus status, GoalWaitReason reason) {
        if (goals == null) {
            return;
        }
        try {
            GoalContext context = goals.read(record.goalId());
            if (context.getStatus() == status
                    && java.util.Objects.equals(context.getWaitReason(), reason)) {
                return;
            }
            context.setStatus(status);
            context.setWaitReason(reason);
            goals.commit(context);
            // The default service told the change itself; any other service is told here.
            if (!serviceTellsChanges) {
                announceIfChanged(record, true);
            }
        } catch (GoalValidationException | GoalNotFoundException rejected) {
            // The agent put the goal aside or closed it meanwhile; its state stands.
            log.debug("State of the goal was not changed to {} goalId={} reason={}", status, record.goalId(),
                    rejected.getMessage());
        }
    }

    @Override
    public Mono<Receipt> submit(InboundMessage message) {
        return Mono.fromCallable(() -> acceptAndStart(message)).subscribeOn(admissionScheduler)
                .onErrorMap(RejectedExecutionException.class, DefaultRuntimeEngine::overloaded);
    }

    @Override
    public Flux<OutputEvent> subscribe(SubscriptionRequest request) {
        return Flux.defer(() -> {
            GoalRecord record = recordOf(request);
            if (record == null) {
                String code = request.goalId() == null ? RuntimeErrorCode.RUN_NOT_FOUND : RuntimeErrorCode.GOAL_NOT_FOUND;
                return Flux.error(failure(code, "nothing to subscribe to"));
            }
            checkSubscription(record, request);
            return record.events().stream(request.afterSequence()).doOnNext(event -> checkSubscription(record, request));
        });
    }

    private void checkSubscription(GoalRecord record, SubscriptionRequest request) {
        if (!permitted(record, request.agentId(), request.subject(), "subscribe")) {
            throw failure(RuntimeErrorCode.TARGET_FORBIDDEN, "subscription not permitted");
        }
    }

    private boolean permitted(GoalRecord record, String agentId, TrustedSubject subject, String action) {
        return record.agentId().equals(agentId) && sameSubject(record, subject)
                && EntryAccess.allowed(authorizer, subject, record.hasGoal() ? "goal" : "run", action,
                        Map.of("agentId", agentId, "sessionId", record.sessionId(),
                                record.hasGoal() ? "goalId" : "runId", record.id()));
    }

    private static EngineRequestException failure(String code, String reason) {
        return new EngineRequestException(RuntimeError.of(code, reason));
    }

    @Override
    public Mono<Receipt> control(ControlCommand command) {
        return Mono.fromCallable(() -> applyControl(command)).subscribeOn(admissionScheduler)
                .onErrorMap(RejectedExecutionException.class, DefaultRuntimeEngine::overloaded);
    }

    @Override
    public Flux<OutputEvent> stream(InboundMessage message) {
        return Mono.fromCallable(() -> admit(message, true)).subscribeOn(admissionScheduler)
                .onErrorMap(RejectedExecutionException.class, DefaultRuntimeEngine::overloaded)
                .flatMapMany(this::response)
                .doOnDiscard(Accepted.class, Accepted::release);
    }

    private Flux<OutputEvent> response(Accepted accepted) {
        if (accepted.record() == null) {
            if (accepted.error() == null) {
                return Flux.error(failure(RuntimeErrorCode.DUPLICATE_INPUT, "input already submitted"));
            }
            return Flux.error(new EngineRequestException(accepted.error()));
        }
        GoalRecord record = accepted.record();
        long[] remoteWaitingSince = {-1L};
        // Complete the feed, not the downstream, so buffered final events can drain.
        return Flux.using(() -> Flux.interval(Duration.ofMillis(TURN_POLL_MILLIS))
                        .filter(tick -> turnEnded(record, remoteWaitingSince)).take(1)
                        .subscribe(tick -> accepted.turn().close()),
                timer -> accepted.turn().events(), timer -> {
                    timer.dispose();
                    accepted.release();
                });
    }

    /**
     * Stops the engine's threads. A run that is executing finishes its current call to the agent.
     */
    public void close() {
        for (AgentHandler starter : starters.values()) {
            starter.stop();
        }
        executor.shutdown();
        scheduler.dispose();
        admission.shutdown();
        admissionScheduler.dispose();
    }

    /**
     * Starts a handler before its first run and keeps the first one of an agent, which stops the
     * agent when the engine closes. Starting may block, so it is called on a thread of the engine.
     *
     * @param agentId agent identifier
     * @param instance the handler, obtained for one goal or for one run
     * @return the handler that was started
     */
    private AgentHandler startInstance(String agentId, AgentHandler instance) {
        instance.start();
        if (starters.putIfAbsent(agentId, instance) == null) {
            log.info("Agent started agentId={}", agentId);
        }
        return instance;
    }

    private Receipt acceptAndStart(InboundMessage message) {
        return admit(message, false).receipt();
    }

    private Accepted admit(InboundMessage message, boolean stream) {
        InputKey key = new InputKey(message.subject(), message.agentId(), message.sessionId(), message.messageId());
        if (!admitting.add(key)) {
            return rejected(message, RuntimeError.of(RuntimeErrorCode.DUPLICATE_INPUT, "input being admitted"));
        }
        try {
            Receipt seen = receiptOf(key);
            if (seen != null) {
                return replay(message, seen);
            }
            Accepted accepted = place(message, stream);
            if (accepted.record() != null) {
                remember(key, accepted.receipt());
                try {
                    start(accepted.record());
                } catch (RuntimeException failure) {
                    accepted.release();
                    throw failure;
                }
            }
            return accepted;
        } finally {
            admitting.remove(key);
        }
    }

    private Accepted replay(InboundMessage message, Receipt seen) {
        Target actual = seen.goalId() == null ? Target.run(seen.runId()) : Target.goal(seen.goalId());
        if (!message.target().isEmpty() && !actual.equals(message.target())) {
            return rejected(message, RuntimeError.of(RuntimeErrorCode.DUPLICATE_INPUT, "different target"));
        }
        GoalRecord record = seen.goalId() == null ? registry.runWithoutGoal(seen.runId()) : registry.goal(seen.goalId());
        if (record == null || !permitted(record, message.agentId(), message.subject(), "input")) {
            return rejected(message, RuntimeError.of(RuntimeErrorCode.TARGET_FORBIDDEN, "receipt unavailable"));
        }
        return new Accepted(null, seen, null, null);
    }

    private static Accepted rejected(InboundMessage message, RuntimeError error) {
        return new Accepted(null, Receipt.rejected(message.messageId(), error.message()), error, null);
    }

    private Accepted place(InboundMessage message, boolean stream) {
        EventLog.Turn turn = null;
        GoalRecord record = null;
        try {
            Routed routed = route(message);
            record = routed.record();
            if (stream) {
                if (!record.claimStream()) {
                    throw failure(RuntimeErrorCode.OVERLOADED, "another turn is active");
                }
                turn = record.events().openTurn(message.messageId());
            }
            boolean idle = record.offer(routed.message());
            Registry.Session session = registry.session(record.agentId(), record.sessionId());
            synchronized (record) {
                registry.remember(session, subjectKey(message.subject()), record.goalId(), true, message.text());
                if (message.trigger() == Trigger.USER_INPUT) {
                    sessions.input(record, message.text());
                }
                if (record.hasGoal()) {
                    // A goal refers to the shared part of the session as it is now, and keeps
                    // referring to it.
                    sessions.markBaseline(record);
                }
            }
            if (idle) {
                Registry.queue(session, record);
            }
            Receipt receipt = record.hasGoal() ? Receipt.forGoal(message.messageId(), record.goalId())
                    : Receipt.forRun(message.messageId(), record.id());
            return new Accepted(record, receipt, null, turn);
        } catch (RuntimeException failure) {
            if (turn != null) {
                turn.close();
                record.releaseStream();
            }
            if (failure instanceof EngineRequestException rejection) {
                return rejected(message, rejection.getError());
            }
            throw failure;
        }
    }

    private Routed route(InboundMessage message) {
        GoalAgentRegistration agent = agents.apply(message.agentId());
        if (agent == null) {
            throw new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.UNKNOWN_AGENT, "agent not hosted " + message.agentId()));
        }
        if (message.trigger() == Trigger.CONTROL) {
            // A control names a goal or applies to the goal of the conversation; it never goes
            // through the placement of an input.
            InboundMessage control = forControl(message);
            return new Routed(message.target().isEmpty() ? goalOfControl(message) : resolveTarget(message),
                    control);
        }
        if (!message.target().isEmpty()) {
            if (message.target().goalId() == null && message.target().runId() == null) {
                // An interaction or an operation is addressed inside a goal, never on its own.
                throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.INVALID_INPUT,
                        "an interaction or an operation is addressed within its goal; give the goal"));
            }
            return new Routed(resolveTarget(message), message);
        }
        if (!agent.worksWithGoals()) {
            return new Routed(registry.addRunWithoutGoal(message.sessionId(), message.agentId(), message.subject()),
                    message);
        }
        if (goals == null) {
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.UNSUPPORTED,
                    "the agent works with goals but this runtime has no goal service"));
        }
        Registry.Session session = registry.session(message.agentId(), message.sessionId());
        Registry.Choice chosen = Registry.choice(session, subjectKey(message.subject()), message.text());
        if (chosen != null && chosen != Registry.NO_CLARIFICATION) {
            // The user answered the question of the engine with a number: the input that could not
            // be placed before now belongs to the goal of that number.
            return new Routed(chosen.goal(), new InboundMessage(message.agentId(), message.sessionId(),
                    message.messageId(), message.subject(), List.of(ContentPart.text(chosen.text())), Target.none(),
                    Trigger.USER_INPUT, message.metadata()));
        }
        List<GoalView> openGoals = registry.openGoals(message.agentId(), message.sessionId(), message.subject())
                .stream().map(this::toView).toList();
        InputDecision decision;
        try {
            decision = agent.classifier().classify(
                    new InputContext(Requests.forClassification(message),
                            Registry.history(session, subjectKey(message.subject())), openGoals,
                            sessions.agentData(message)));
        } catch (InputDecisionException failure) {
            // The agent could not place the input: it is rejected and reaches no goal.
            throw new EngineRequestException(failure.error());
        }
        if (decision == null || decision.isNewGoal()) {
            return new Routed(createGoal(message, decision == null ? null : decision.description()), message);
        }
        if (decision.isClarification()) {
            GoalRecord ask = registry.addRunWithoutGoal(message.sessionId(), message.agentId(), message.subject());
            ask.setClarification(decision.clarification());
            ask.setClarifiedInput(message.text());
            return new Routed(ask, message);
        }
        GoalRecord existing = registry.goal(decision.goalId());
        boolean foreign = existing == null || !existing.agentId().equals(message.agentId())
                || !existing.sessionId().equals(message.sessionId())
                || !sameSubject(existing, message.subject()) || !existing.isOpen();
        if (foreign) {
            log.warn("Input was decided for a goal that is not open; a new goal is started goalId={}",
                    decision.goalId());
            return new Routed(createGoal(message, null), message);
        }
        // An input that changes the goal is marked, so that it is not taken for an answer.
        Map<String, Object> metadata = new LinkedHashMap<>(message.metadata());
        if (decision.modification()) {
            metadata.put(KEY_INPUT_KIND, INPUT_KIND_MODIFICATION);
            if (decision.description() != null) {
                // What the goal is about after the change, as the agent described it.
                metadata.put(KEY_MODIFIED_DESCRIPTION, decision.description());
            }
        }
        return new Routed(existing, new InboundMessage(message.agentId(), message.sessionId(), message.messageId(),
                message.subject(), message.content(), message.target(), message.trigger(), metadata));
    }

    /**
     * Ends the input with the question of the agent: the user has to say which goal the input
     * belongs to. No goal is started.
     *
     * @param record the record that carries the question
     */
    private void askWhichGoal(GoalRecord record) {
        record.events().emit(record.currentRunId(), record.currentMessageId(), EventType.CLARIFICATION_REQUIRED, record.clarification());
        // A reply that is a number names one of the goals that were offered.
        List<GoalRecord> offered = new ArrayList<>();
        for (Clarification.Choice choice : record.clarification().goals()) {
            GoalRecord goal = registry.goal(choice.goalId());
            if (goal != null) {
                offered.add(goal);
            }
        }
        Registry.clarify(registry.session(record.agentId(), record.sessionId()), subjectKey(record.subject()),
                offered, record.clarifiedInput());
        record.setClosed(true);
        record.events().completeAll();
        registry.retainClosed();
    }

    /**
     * Creates a goal for an input.
     *
     * @param message the input
     * @param description what the goal is about, as the agent described it; {@code null} uses the text
     *     of the input
     * @return the record of the goal
     */
    /**
     * Finds the goal a control applies to when the control names none: the goal of the conversation
     * that waits for the user or is running, or the only goal that is open.
     *
     * @param message the control
     * @return the goal
     */
    private GoalRecord goalOfControl(InboundMessage message) {
        List<GoalRecord> open = registry.openGoals(message.agentId(), message.sessionId(), message.subject());
        for (GoalRecord record : open) {
            if (record.waitingFor() == WaitReason.USER_INPUT || record.isExecuting()) {
                return record;
            }
        }
        if (open.size() == 1) {
            return open.get(0);
        }
        throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.GOAL_NOT_FOUND, open.isEmpty()
                ? "the conversation has no open goal" : "the conversation has several open goals; name the goal"));
    }

    /**
     * Says what a control asks the agent to do. The action is taken from the metadata of the
     * message, or from the text of the message, which is {@code pause} or {@code cancel}.
     *
     * @param message the control
     * @return the control, marked with its action
     * @throws EngineRequestException when the action is missing or is not known
     */
    private static InboundMessage forControl(InboundMessage message) {
        String action = message.metadata().get(Requests.KEY_CONTROL) instanceof String named ? named.trim()
                .toLowerCase(java.util.Locale.ROOT) : message.text().trim().toLowerCase(java.util.Locale.ROOT);
        ControlAction control = switch (action) {
            case "pause", "pause_goal" -> ControlAction.PAUSE_GOAL;
            case "cancel", "cancel_goal" -> ControlAction.CANCEL_GOAL;
            default -> null;
        };
        if (control == null) {
            // A control whose action is not understood must not reach the agent: the agent would
            // act on an action the caller never asked for.
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.INVALID_INPUT,
                    "the control action is missing or not known: pause and cancel are supported"));
        }
        Map<String, Object> metadata = new LinkedHashMap<>(message.metadata());
        metadata.put(Requests.KEY_CONTROL, control.name());
        return new InboundMessage(message.agentId(), message.sessionId(), message.messageId(), message.subject(),
                message.content(), message.target(), message.trigger(), metadata);
    }

    /** The key under which the conversation of one subject of a session is kept. */
    static String subjectKey(TrustedSubject subject) {
        return part(subject.tenantId()) + part(subject.userId()) + part(subject.spaceId()) + part(subject.projectId());
    }

    private static String part(String id) {
        return id == null ? "-:" : id.length() + ":" + id;
    }

    /** Whether a goal or a run was made on behalf of the same tenant, user and space. */
    static boolean sameSubject(GoalRecord record, TrustedSubject subject) {
        return record.subject().equals(subject);
    }

    private GoalRecord createGoal(InboundMessage message, String description) {
        if (goals == null) {
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.UNSUPPORTED,
                    "the agent works with goals but this runtime has no goal service"));
        }
        GoalSummary summary = GoalSummary.of(goals.create(new CreateGoal(message.agentId(), message.sessionId(),
                message.subject().tenantId(), message.subject().userId(),
                description == null ? message.text() : description, message.subject().spaceId(),
                message.subject().projectId())));
        GoalRecord record = registry.addGoal(summary.goalId(), message.sessionId(), message.agentId(), message.subject());
        // Which input started the goal is told to every goal of the session.
        sessions.goal(record, message.text());
        // The creation is told when the goal starts, so that a caller who streams sees it.
        record.markCreated();
        return record;
    }

    private GoalView toView(GoalRecord record) {
        GoalContext context = goals.read(record.goalId());
        return new GoalView(GoalSummary.of(context), record.view(), context.getPlans(), record.lastQuestion());
    }

    private GoalRecord resolveTarget(InboundMessage message) {
        String goalId = message.target().goalId();
        if (goalId != null && message.target().runId() != null) {
            throw failure(RuntimeErrorCode.INVALID_INPUT, "ambiguous target");
        }
        GoalRecord record = goalId != null ? registry.goal(goalId)
                : registry.runWithoutGoal(message.target().runId());
        if (record == null) {
            throw new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.GOAL_NOT_FOUND, "the addressed goal does not exist"));
        }
        if (!record.sessionId().equals(message.sessionId())
                || !permitted(record, message.agentId(), message.subject(), "input")) {
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.TARGET_FORBIDDEN,
                    "the addressed goal belongs to another session or user"));
        }
        if (!record.isOpen()) {
            throw new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.GOAL_CLOSED, "the addressed goal is closed"));
        }
        if (message.target().interactionId() != null || message.target().operationId() != null) {
            // This engine can address a goal, but cannot atomically consume a specific question.
            throw failure(RuntimeErrorCode.UNSUPPORTED, "directed replies are unavailable");
        }
        return record;
    }

    private GoalRecord recordOf(SubscriptionRequest request) {
        return request.goalId() != null ? registry.goal(request.goalId())
                : registry.runWithoutGoal(request.runId());
    }

    private Receipt applyControl(ControlCommand command) {
        String name = command.messageId();
        String goalId = command.target().goalId();
        GoalRecord record = goalId != null ? registry.goal(goalId)
                : registry.runWithoutGoal(command.target().runId());
        boolean missing = record == null || !record.sessionId().equals(command.sessionId())
                || !record.isOpen()
                || !permitted(record, command.agentId(), command.subject(), command.action().name());
        if (missing) {
            return Receipt.rejected(name, "the addressed goal does not exist or is closed");
        }
        if (command.action() == ControlAction.CANCEL_RUN) {
            record.setCancelled(true);
            return receiptFor(name, record);
        }
        return askAgentToControl(record, command);
    }

    private Receipt askAgentToControl(GoalRecord record, ControlCommand command) {
        InboundMessage input = new InboundMessage(record.agentId(), record.sessionId(),
                command.messageId(), command.subject(), List.of(), Target.goal(record.id()), Trigger.CONTROL,
                Map.of(Requests.KEY_CONTROL, command.action().name()));
        boolean idle = record.offer(input);
        Registry.Session session = registry.session(record.agentId(), record.sessionId());
        if (idle) {
            Registry.queue(session, record);
            schedule(session);
        }
        return receiptFor(input.messageId(), record);
    }

    private static Receipt receiptFor(String messageId, GoalRecord record) {
        return record.hasGoal() ? Receipt.forGoal(messageId, record.goalId())
                : Receipt.forRun(messageId, record.id());
    }

    private void start(GoalRecord record) {
        if (record.clarification() != null) {
            // The agent asked which goal the input belongs to: nothing is run.
            askWhichGoal(record);
            return;
        }
        if (record.hasGoal() && record.takeCreationPending()) {
            onGoalChange(new com.openjiuwen.service.goal.DefaultGoalService.GoalChange(record.goalId(), null,
                    goals.read(record.goalId())));
        }
        schedule(registry.session(record.agentId(), record.sessionId()));
    }

    /** Starts the goals of a session that have their turn. */
    private void schedule(Registry.Session session) {
        int limit = Math.max(1, Math.min(maxConcurrentGoalsPerSession, maxConcurrentRuns));
        synchronized (session) {
            Iterator<GoalRecord> waiting = session.pending().iterator();
            while (waiting.hasNext()) {
                GoalRecord record = waiting.next();
                if (!record.isOpen() || !record.hasPendingInput()) {
                    waiting.remove();
                    continue;
                }
                if (session.running() >= limit) {
                    return;
                }
                session.enter();
                try {
                    executor.execute(() -> run(session, record));
                } catch (RejectedExecutionException rejection) {
                    session.leave();
                    // The work stays with the session and is started when a run of any session
                    // ends; it does not depend on another input of this session.
                    postponed.add(sessionKey(session));
                    log.warn("Run postponed, the engine is at capacity goalId={}", record.id());
                    return;
                }
                waiting.remove();
            }
        }
    }

    private void run(Registry.Session session, GoalRecord record) {
        if (!record.beginExecution()) {
            session.leave();
            schedule(session);
            return;
        }
        try {
            if (prepareInstance(record)) {
                process(record, session);
            }
        } catch (RuntimeException | Error failure) {
            // A failure of the engine itself must not leave the goal hanging without a word.
            log.error("Run failed in the engine goalId={}", record.id(), failure);
            record.events().emit(record.currentRunId(), record.currentMessageId(), EventType.ERROR,
                    RuntimeError.of(RuntimeErrorCode.EXECUTION_FAILED, "the runtime failed while running the goal"));
            record.events().emit(record.currentRunId(), record.currentMessageId(), EventType.RUN_STATE, RunState.FAILED);
            record.setWaitingFor(null);
        } finally {
            // An input may have arrived while the goal ran, for example a remote result. The goal
            // is then put back in line for its next turn.
            boolean more;
            synchronized (record) {
                more = record.isOpen() && record.hasPendingInput();
                record.endExecution();
            }
            session.leave();
            if (more) {
                Registry.queue(session, record);
            }
            settle(record);
            schedule(session);
            schedulePostponed();
        }
    }

    /**
     * Starts the work of the sessions that were postponed while the engine was at capacity. Only
     * the sessions postponed so far are tried: a session that is postponed again waits for the
     * end of the next run, so that this never turns into a busy wait.
     */
    private void schedulePostponed() {
        int count = postponed.size();
        for (int index = 0; index < count; index++) {
            String key = postponed.poll();
            if (key == null) {
                return;
            }
            int split = key.indexOf('\n');
            schedule(registry.session(key.substring(0, split), key.substring(split + 1)));
        }
    }

    private static String sessionKey(Registry.Session session) {
        return session.agentId() + '\n' + session.sessionId();
    }

    /**
     * Obtains and starts the handler of a goal when the goal runs for the first time.
     *
     * @param record the goal
     * @return {@code true} when the goal may run
     */
    private boolean prepareInstance(GoalRecord record) {
        if (!record.hasGoal() || record.isInstancePrepared()) {
            return true;
        }
        GoalAgentRegistration agent = agents.apply(record.agentId());
        if (agent == null) {
            log.warn("Agent is no longer hosted goalId={}", record.id());
            return false;
        }
        // Every goal gets a handler of its own. What a goal has to remember lives in the context
        // of the goal and in its session, so the handler is let go of when the goal closes.
        record.setGoalToken(startInstance(record.agentId(), agent.handlers().get()));
        record.setInstancePrepared(true);
        return true;
    }

    private void process(GoalRecord record, Registry.Session session) {
        InboundMessage input;
        while ((input = record.poll()) != null) {
            if (!record.isOpen()) {
                return;
            }
            if (record.remoteAwaitingAnswer() != null && input.trigger() != Trigger.EXTERNAL_RESULT) {
                boolean answer = input.trigger() == Trigger.USER_INPUT
                        && !INPUT_KIND_MODIFICATION.equals(input.metadata().get(KEY_INPUT_KIND));
                if (answer) {
                    // The user answers the remote capability that asked. The goal waits for it
                    // from now on, so that the caller sees what comes of the answer.
                    record.setWaitingFor(WaitReason.EXTERNAL_RESULT);
                    remote.reply(record, input.text());
                    return;
                }
                // The user pauses, cancels or changes the goal instead, or a program controls it:
                // the question is dropped. Words such as "暂停" are not an answer to a booking
                // question; the agent decides what happens to the goal, and the step that asked
                // is run again when the goal is resumed.
                remote.cancel(record.remoteAwaitingAnswer());
                record.setRemoteAwaitingAnswer(null);
            }
            execute(record, session, input);
            if (!record.isOpen() || record.waitingFor() != null) {
                return;
            }
        }
    }

    private void execute(GoalRecord record, Registry.Session session, InboundMessage input) {
        GoalAgentRegistration agent = agents.apply(record.agentId());
        if (agent == null) {
            return;
        }
        AgentHandler handler;
        if (record.hasGoal()) {
            handler = record.goalToken() instanceof AgentHandler running ? running : null;
        } else {
            // A run without a goal has a handler of its own as well.
            handler = startInstance(record.agentId(), agent.handlers().get());
        }
        if (handler == null) {
            log.warn("The goal has no handler to run it goalId={}", record.id());
            return;
        }
        String runId = record.newRunId();
        // A run takes the goal up again, whichever way it was started.
        record.setPutAside(false);
        boolean resumed = record.waitingFor() != null;
        record.setWaitingFor(null);
        record.setLastQuestion(null);
        record.setCancelled(false);
        if (resumed) {
            syncStatus(record, GoalStatus.ACTIVE, null);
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
                    registry.remember(session, subjectKey(record.subject()), record.goalId(), false, question);
                    record.setLastQuestion(question);
                    askUser(record, input.messageId(), question, interrupt);
                    synchronized (record) {
                        sessions.answer(record, question);
                    }
                }
                record.setWaitingFor(WaitReason.USER_INPUT);
                syncStatus(record, GoalStatus.WAITING, GoalWaitReason.USER_INPUT);
                break;
            case WAITING_FOR_REMOTE:
                record.setWaitingFor(WaitReason.EXTERNAL_RESULT);
                syncStatus(record, GoalStatus.WAITING, GoalWaitReason.EXTERNAL_RESULT);
                remote.start(record, round.remoteCalls(), record.subject());
                break;
            case ENDED:
                record.events().emit(record.currentRunId(), input.messageId(), EventType.RESULT, round.result());
                synchronized (record) {
                    registry.remember(session, subjectKey(record.subject()), record.goalId(), false,
                            textOf(round.result()));
                    sessions.answer(record, textOf(round.result()));
                }
                if (!record.hasGoal()) {
                    record.setClosed(true);
                }
                break;
            case FAILED:
                record.events().emit(record.currentRunId(), input.messageId(), EventType.ERROR, round.error());
                if (!record.hasGoal()) {
                    record.setClosed(true);
                }
                break;
            case CANCELLED:
            default:
                if (!record.hasGoal()) {
                    record.setClosed(true);
                }
                break;
        }
        if (record.hasGoal() && goals != null && round.outcome() != AgentRunner.Outcome.WAITING_FOR_REMOTE) {
            dropRemoteCallsOfSuspendedGoal(record);
        }
    }

    /**
     * Notes whether the agent put the goal aside with the run that just ended, and then drops its
     * remote calls. The user paused the goal while it waited for a remote result: nothing waits
     * for that result any more, and one that arrives late must not take the goal up again. When
     * the goal is resumed, the agent makes the call again.
     *
     * @param record the goal
     */
    private void dropRemoteCallsOfSuspendedGoal(GoalRecord record) {
        boolean putAside;
        try {
            putAside = goals.read(record.goalId()).getStatus() == GoalStatus.SUSPENDED;
        } catch (GoalNotFoundException missing) {
            // The goal is gone: its calls were dropped when it closed.
            return;
        }
        record.setPutAside(putAside);
        if (putAside) {
            remote.cancelGoal(record.goalId());
        }
    }

    /**
     * Checks whether the agent closed the goal, and lets go of the handler of the goal when it did.
     */
    private void settle(GoalRecord record) {
        if (!record.hasGoal()) {
            if (!record.isOpen()) {
                record.events().completeAll();
                record.release();
                registry.retainClosed();
            }
            return;
        }
        if (goals == null) {
            return;
        }
        boolean closed;
        try {
            closed = goals.read(record.goalId()).getStatus() == GoalStatus.CLOSED;
        } catch (GoalNotFoundException missing) {
            closed = true;
        }
        if (closed && record.isOpen()) {
            record.setClosed(true);
            releaseInstance(record);
            // Nothing waits for the goal any more: remote operations are dropped, and what only
            // a run needs is released. The history of the goal stays readable.
            remote.cancelGoal(record.goalId());
            // The change is told before the subscribers are completed, so that they receive it.
            if (!serviceTellsChanges) {
                announceIfChanged(record, false);
            }
            record.events().completeAll();
            record.release();
            registry.retainClosed();
            log.info("Goal closed goalId={}", record.goalId());
        }
    }

    private void releaseInstance(GoalRecord record) {
        Object instance = record.goalToken();
        record.setGoalToken(null);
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
            return true;
        }
        if (record.waitingFor() == WaitReason.USER_INPUT) {
            // The goal waits for the user, unless an input of the user is already on its way to
            // the agent: the turn of that input has only just begun.
            return !record.isExecuting() && !record.hasPendingInput();
        }
        if (record.waitingFor() == WaitReason.EXTERNAL_RESULT) {
            if (remoteWaitingSince[0] < 0L) {
                remoteWaitingSince[0] = System.nanoTime();
                return false;
            }
            return System.nanoTime() - remoteWaitingSince[0] > Duration.ofSeconds(REMOTE_WAIT_LIMIT_SECONDS).toNanos();
        }
        return !record.isExecuting() && !record.hasPendingInput();
    }

    private static String textOf(Object result) {
        return result == null ? null : result instanceof CharSequence ? result.toString() : null;
    }

    private static Map<String, String> remoteResults(InboundMessage input) {
        Map<String, String> results = new LinkedHashMap<>();
        Object raw = input.metadata().get(Requests.KEY_REMOTE_RESULTS);
        if (raw instanceof Map<?, ?> map) {
            map.forEach((key, value) -> results.put(String.valueOf(key), String.valueOf(value)));
        }
        return results;
    }

    private synchronized Receipt receiptOf(InputKey key) {
        return receipts.get(key);
    }

    private synchronized void remember(InputKey key, Receipt receipt) {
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

    /** A record together with the input it receives. */
    private record Routed(GoalRecord record, InboundMessage message) {
    }

    /** An input together with the record that received it. */
    private record Accepted(GoalRecord record, Receipt receipt, RuntimeError error, EventLog.Turn turn) {
        void release() {
            if (turn != null) {
                turn.close();
                record.releaseStream();
            }
        }
    }

    /** Receives what the remote coordinator cannot handle by itself. */
    private final class RemoteListener implements RemoteCoordinator.Listener {

        @Override
        public void onResults(GoalRecord record, Map<String, String> results, boolean failed) {
            if (!record.isOpen() || record.isPutAside()) {
                // A goal the agent put aside is not taken up again by a result that arrives late;
                // the agent makes the call again when the user resumes the goal.
                return;
            }
            // The result is delivered with what the user's request carried, so that the agent
            // continues with the same request context as before the call.
            Map<String, Object> metadata = new LinkedHashMap<>(record.lastUserMetadata());
            // How the user's input was placed applies to that input only, not to the result.
            metadata.remove(KEY_INPUT_KIND);
            metadata.remove(KEY_MODIFIED_DESCRIPTION);
            metadata.remove(Requests.KEY_CONTROL);
            metadata.put(Requests.KEY_REMOTE_RESULTS, results);
            InboundMessage input = new InboundMessage(record.agentId(), record.sessionId(),
                    record.currentMessageId(), record.subject(), record.lastUserInput(), Target.none(),
                    Trigger.EXTERNAL_RESULT, metadata);
            boolean idle = record.offer(input);
            Registry.Session session = registry.session(record.agentId(), record.sessionId());
            if (idle) {
                Registry.queue(session, record);
                schedule(session);
            }
        }

        @Override
        public void onQuestion(GoalRecord record, String operationId, Object question) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("operationId", operationId);
            payload.put("message", question);
            payload.put("question", question);
            // From now on the goal waits for the user, not for the remote capability.
            record.setWaitingFor(WaitReason.USER_INPUT);
            record.setLastQuestion(String.valueOf(question));
            syncStatus(record, GoalStatus.WAITING, GoalWaitReason.USER_INPUT);
            askUser(record, record.currentMessageId(), String.valueOf(question), payload);
            synchronized (record) {
                sessions.answer(record, String.valueOf(question));
            }
        }
    }
}
