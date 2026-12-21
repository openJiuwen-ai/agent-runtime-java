/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.goal.DefaultGoalService;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.GoalExecutionQuery;
import com.openjiuwen.service.spec.engine.GoalExecutionView;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.GoalView;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.InputContext;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.InputDecisionException;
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
import com.openjiuwen.service.spec.goal.CreateGoal;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalNotFoundException;
import com.openjiuwen.service.spec.goal.GoalResumeInfo;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalSummary;
import com.openjiuwen.service.spec.goal.GoalSuspendReason;
import com.openjiuwen.service.spec.goal.GoalValidationException;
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

    /** Takes in inputs and controls. It is kept apart from the runs, so that runs that block never
     * stop an input from being accepted. */
    private final Scheduler admissionScheduler;
    private final RemoteCoordinator remote;
    private final Map<String, Receipt> receipts = new LinkedHashMap<>();

    /** Whether the goal service itself tells every change of the state of a goal. */
    private final boolean serviceTellsChanges;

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
        this.goals = goalService;
        if (newMaxConcurrentGoalsPerSession < 1) {
            throw new IllegalArgumentException("maxConcurrentGoalsPerSession must be at least 1");
        }
        this.maxConcurrentRuns = newMaxConcurrentRuns;
        this.maxConcurrentGoalsPerSession = newMaxConcurrentGoalsPerSession;
        this.sessions = new SessionRecords(goalService, clock);
        this.registry = new Registry(clock);
        this.executor = new ThreadPoolExecutor(newMaxConcurrentRuns, newMaxConcurrentRuns, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(newMaxConcurrentRuns), namedThreads(), new ThreadPoolExecutor.AbortPolicy()) {
            @Override
            protected void terminated() {
                // Stop shared agent resources only after the last active run has released its handler.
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
        invoker.bind(remote::deliver);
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
        record.events().emit(record.currentRunId(), null, EventType.GOAL_STATE, new GoalStateChange(context.getGoalId(),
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
            GoalResumeInfo info = context.getResumeInfo();
            String operation = record.remoteOrigin() == null ? null : record.operationId();
            boolean operationChanged = !java.util.Objects.equals(operation, info.operationId());
            if (operationChanged) {
                context.setResumeInfo(new GoalResumeInfo(info.pendingTodoId(), info.pendingInteractionId(),
                        operation, info.continuation(), info.answers()));
            }
            if (!operationChanged && context.getStatus() == status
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
        GoalRecord record = recordOf(request);
        if (record == null) {
            return Flux.error(new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.GOAL_NOT_FOUND, "nothing to subscribe to")));
        }
        if (request.agentId() != null && !record.agentId().equals(request.agentId())) {
            return Flux.error(new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.GOAL_NOT_FOUND, "nothing to subscribe to")));
        }
        if (request.subject() != null && !sameSubject(record, request.subject())) {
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
        String key = subjectKey(message.subject()) + '\n' + message.agentId() + '\n' + message.sessionId() + '\n' + message.messageId();
        Receipt seen = receiptOf(key);
        if (seen != null) {
            return new Accepted(null, seen, null, false);
        }
        Accepted accepted;
        try {
            Routed routed = route(message);
            GoalRecord record = routed.record();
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

    private Routed route(InboundMessage message) {
        GoalAgentRegistration agent = agents.apply(message.agentId());
        if (agent == null) {
            throw new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.UNKNOWN_AGENT, "agent not hosted " + message.agentId()));
        }
        if (message.trigger() == Trigger.CONTROL) {
            if (!message.target().isEmpty() && message.target().goalId() == null) {
                throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.INVALID_INPUT,
                        "goal control requires a goal target"));
            }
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
            if (chosen.control() != null) {
                return routeControl(message, chosen.goal(), chosen.control(), List.of(ContentPart.text(chosen.text())));
            }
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
            List<GoalRecord> offered = decision.clarification().goals().stream()
                    .map(choice -> choice.goalId() == null ? null : registry.goal(choice.goalId())).toList();
            if (offered.stream().anyMatch(goal -> !available(goal, message))) {
                throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.GOAL_NOT_FOUND,
                        "clarification target is unavailable"));
            }
            Registry.clarify(session, subjectKey(message.subject()), offered, message.text(), decision.control());
            GoalRecord ask = registry.addRunWithoutGoal(message.sessionId(), message.agentId(), message.subject());
            ask.setClarification(decision.clarification());
            return new Routed(ask, message);
        }
        GoalRecord existing = registry.goal(decision.goalId());
        boolean foreign = !available(existing, message);
        if (decision.control() != null) {
            if (foreign) {
                throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.GOAL_NOT_FOUND,
                        "control target is unavailable"));
            }
            return routeControl(message, existing, decision.control(), message.content());
        }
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

    private static boolean available(GoalRecord goal, InboundMessage message) {
        return goal != null && goal.isOpen() && goal.agentId().equals(message.agentId())
                && goal.sessionId().equals(message.sessionId()) && sameSubject(goal, message.subject());
    }

    private static Routed routeControl(InboundMessage message, GoalRecord goal, ControlAction action,
            List<ContentPart> content) {
        Map<String, Object> metadata = new LinkedHashMap<>(message.metadata());
        metadata.put(Requests.KEY_CONTROL, action.name());
        return new Routed(goal, new InboundMessage(message.agentId(), message.sessionId(), message.messageId(),
                message.subject(), content, Target.goal(goal.goalId()), Trigger.CONTROL, metadata));
    }

    /**
     * Ends the input with the question of the agent: the user has to say which goal the input
     * belongs to. No goal is started.
     *
     * @param record the record that carries the question
     */
    private void askWhichGoal(GoalRecord record) {
        record.events().emit(record.currentRunId(), null, EventType.CLARIFICATION_REQUIRED, record.clarification());
        record.setClosed(true);
        record.events().completeAll();
        registry.retainClosed();
    }

    /**
     * Finds the goal a control applies to when the control names none: the goal of the conversation
     * that waits for the user or is running, or the only goal that is open.
     *
     * @param message the control
     * @return the goal
     */
    private GoalRecord goalOfControl(InboundMessage message) {
        List<GoalRecord> open = registry.openGoals(message.agentId(), message.sessionId(), message.subject());
        List<GoalRecord> candidates = open.stream()
                .filter(record -> record.waitingFor() == WaitReason.USER_INPUT || record.isExecuting()).toList();
        if (candidates.size() == 1) {
            return candidates.get(0);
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
        return subject.tenantId() + "\n" + subject.userId() + "\n" + subject.spaceId();
    }

    /** Whether a goal or a run was made on behalf of the same tenant, user and space. */
    static boolean sameSubject(GoalRecord record, TrustedSubject subject) {
        TrustedSubject owner = record.subject();
        return java.util.Objects.equals(owner.tenantId(), subject.tenantId())
                && java.util.Objects.equals(owner.userId(), subject.userId())
                && java.util.Objects.equals(owner.spaceId(), subject.spaceId());
    }

    private GoalRecord createGoal(InboundMessage message, String description) {
        if (goals == null) {
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.UNSUPPORTED,
                    "the agent works with goals but this runtime has no goal service"));
        }
        GoalSummary summary = GoalSummary.of(goals.create(new CreateGoal(message.agentId(), message.sessionId(),
                message.subject().tenantId(), message.subject().userId(),
                description == null ? message.text() : description)));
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
        GoalRecord record = goalId != null ? registry.goal(goalId)
                : registry.runWithoutGoal(message.target().runId());
        if (record == null) {
            throw new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.GOAL_NOT_FOUND, "the addressed goal does not exist"));
        }
        if (!record.agentId().equals(message.agentId()) || !record.sessionId().equals(message.sessionId())
                || !sameSubject(record, message.subject())) {
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.TARGET_FORBIDDEN,
                    "the addressed goal belongs to another session or user"));
        }
        if (!record.isOpen()) {
            throw new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.GOAL_CLOSED, "the addressed goal is closed"));
        }
        return record;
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
                || !sameSubject(record, command.subject()) || !record.isOpen();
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
        return askAgentToControl(record, command.subject(), command.action());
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
            onGoalChange(new com.openjiuwen.service.goal.DefaultGoalService.GoalChange(record.goalId(), null,
                    goals.read(record.goalId())));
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
            if (record.isOpen()) {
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
        if (record.hasGoal() && record.remoteOrigin() != null && input.trigger() == Trigger.CONTROL
                && ControlAction.PAUSE_GOAL.name().equals(input.metadata().get(Requests.KEY_CONTROL))) {
            // The handler is interrupted inside a tool. Passing the control as its next input
            // would consume the continuation as if "pause" were the tool's result.
            pauseRemote(record, input);
            return;
        }
        if (record.remoteOrigin() != null && input.trigger() == Trigger.USER_INPUT) {
            boolean change = INPUT_KIND_MODIFICATION.equals(input.metadata().get(KEY_INPUT_KIND));
            if (change && record.remoteAwaitingAnswer() != null && remote.onlyQuestion(record)) {
                // A proposed change supersedes an unanswered question, never an in-flight transaction.
                remote.cancelGoal(record.goalId());
                record.setRemoteOrigin(null);
            } else if (change) {
                record.events().emit(record.currentRunId(), input.messageId(), EventType.ERROR,
                        RuntimeError.of(RuntimeErrorCode.INVALID_INPUT, "请先核实在途操作的结果，再变更目标。"));
                return;
            } else if (record.isPutAside()) {
                resumeRemote(record, session);
                return;
            } else if (record.remoteAwaitingAnswer() != null && record.remoteQuestion() != null) {
                record.setRemoteQuestion(null);
                record.setLastQuestion(null);
                record.setWaitingFor(WaitReason.EXTERNAL_RESULT);
                syncStatus(record, GoalStatus.WAITING, GoalWaitReason.EXTERNAL_RESULT);
                remote.reply(record, input.text());
                return;
            } else {
                record.events().emit(record.currentRunId(), input.messageId(), EventType.ERROR,
                        RuntimeError.of(RuntimeErrorCode.INVALID_INPUT, "正在等待原操作的结果，请等待回执。"));
                return;
            }
        }
        execute(record, session, input);
    }

    private void pauseRemote(GoalRecord record, InboundMessage input) {
        if (!record.isPutAside()) {
            syncStatus(record, GoalStatus.ACTIVE, null);
            GoalContext goal = goals.read(record.goalId());
            goal.setStatus(GoalStatus.SUSPENDED);
            goal.setSuspendReason(GoalSuspendReason.USER_PAUSED);
            goals.commit(goal);
            if (!serviceTellsChanges) {
                announceIfChanged(record, false);
            }
            record.setWaitingFor(null);
            record.setLastQuestion(null);
        }
        record.events().emit(record.currentRunId(), input.messageId(), EventType.RESULT,
                "目标已暂停。已发出的操作可能继续执行，恢复后将接续原操作。");
    }

    /** Only a user continuation can release a parked result or reopen the original question. */
    private void resumeRemote(GoalRecord record, Registry.Session session) {
        record.setPutAside(false);
        syncStatus(record, GoalStatus.ACTIVE, null);
        InboundMessage result = record.takeParkedResult();
        if (result != null) {
            consumeRemote(record, session, result);
        } else if (record.remoteQuestion() != null && record.remoteAwaitingAnswer() != null) {
            presentQuestion(record, record.remoteAwaitingAnswer(), record.remoteQuestion());
        } else {
            record.setWaitingFor(WaitReason.EXTERNAL_RESULT);
            syncStatus(record, GoalStatus.WAITING, GoalWaitReason.EXTERNAL_RESULT);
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
        syncStatus(record, GoalStatus.WAITING, GoalWaitReason.USER_INPUT);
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
        record.setPutAside(false);
        boolean resumed = record.waitingFor() != null || input.trigger() == Trigger.EXTERNAL_RESULT;
        record.setWaitingFor(null);
        record.setLastQuestion(null);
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
                record.setRemoteOrigin(input);
                remote.start(record, round.remoteCalls(), record.subject());
                syncStatus(record, GoalStatus.WAITING, GoalWaitReason.EXTERNAL_RESULT);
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
        if (goals == null) {
            return;
        }
        boolean closed;
        try {
            GoalStatus status = goals.read(record.goalId()).getStatus();
            record.setPutAside(status == GoalStatus.SUSPENDED);
            closed = status == GoalStatus.CLOSED;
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

    private synchronized Receipt receiptOf(String key) {
        return receipts.get(key);
    }

    private synchronized void remember(String key, Receipt receipt) {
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
    private record Accepted(GoalRecord record, Receipt receipt, RuntimeError error, boolean idle) {
    }

    /** Receives what the remote coordinator cannot handle by itself. */
    private final class RemoteListener implements RemoteCoordinator.Listener {

        @Override
        public void onResults(GoalRecord record, Map<String, String> results, boolean failed) {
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
