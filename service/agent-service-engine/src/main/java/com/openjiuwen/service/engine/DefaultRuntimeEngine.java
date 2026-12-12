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
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.ControlCommand;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.GoalExecutionQuery;
import com.openjiuwen.service.spec.engine.GoalExecutionView;
import com.openjiuwen.service.spec.engine.GoalStart;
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
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.goal.GoalSummary;
import com.openjiuwen.service.spec.engine.GoalAgentHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

    /** Metadata key that says how the agent classified the input. */
    public static final String KEY_INPUT_KIND = "runtime.inputKind";

    /** Value of the input kind for an input that changes a goal. */
    public static final String INPUT_KIND_MODIFICATION = "MODIFICATION";

    /** Name of the event that says the user has to answer before the goal goes on. */
    public static final String QUESTION_EVENT = "task_input_required";

    private static final long TURN_POLL_MILLIS = 100;

    private static final int REMOTE_WAIT_LIMIT_SECONDS = 120;

    private final Function<String, GoalAgentHandler> agents;
    private final GoalService goals;
    private final int maxConcurrentRuns;
    private final Registry registry;
    private final ExecutorService executor;
    private final Scheduler scheduler;
    private final RemoteCoordinator remote;
    private final RemoteInvoker remoteInvoker;
    private final Map<String, Receipt> receipts = new LinkedHashMap<>();
    private final Set<String> startedAgents = ConcurrentHashMap.newKeySet();

    /**
     * Creates an engine.
     *
     * @param agents resolves the handler of an agent by its identifier. Returns {@code null} for
     *     an agent that is not hosted.
     * @param remoteInvoker calls remote capabilities. {@code null} when remote calls are not
     *     supported, in which case a call fails and the failure is handed to the agent.
     * @param goalService manages the contexts of goals. {@code null} when no hosted agent works
     *     with goals.
     */
    public DefaultRuntimeEngine(Function<String, GoalAgentHandler> agents, RemoteInvoker remoteInvoker,
            GoalService goalService) {
        this(agents, remoteInvoker, goalService, DEFAULT_MAX_CONCURRENT_RUNS, Clock.systemUTC());
    }

    /**
     * Creates an engine with explicit limits.
     *
     * @param agents resolves the handler of an agent by its identifier
     * @param remoteInvoker calls remote capabilities; may be {@code null}
     * @param goalService manages the contexts of goals; may be {@code null}
     * @param newMaxConcurrentRuns how many runs may execute at the same time in the whole engine;
     *     at least 1
     * @param clock clock used for timestamps
     */
    public DefaultRuntimeEngine(Function<String, GoalAgentHandler> agents, RemoteInvoker remoteInvoker,
            GoalService goalService, int newMaxConcurrentRuns, Clock clock) {
        if (agents == null) {
            throw new IllegalArgumentException("agents is required");
        }
        if (newMaxConcurrentRuns < 1) {
            throw new IllegalArgumentException("maxConcurrentRuns must be at least 1");
        }
        this.agents = agents;
        this.goals = goalService;
        this.maxConcurrentRuns = newMaxConcurrentRuns;
        this.registry = new Registry(clock);
        this.executor = new ThreadPoolExecutor(newMaxConcurrentRuns, newMaxConcurrentRuns, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(newMaxConcurrentRuns), namedThreads(), new ThreadPoolExecutor.AbortPolicy());
        this.scheduler = Schedulers.fromExecutorService(executor, "engine");
        this.remoteInvoker = remoteInvoker == null ? new UnsupportedRemoteInvoker() : remoteInvoker;
        this.remote = new RemoteCoordinator(this.remoteInvoker, new RemoteListener());
        this.remoteInvoker.bind(remote::deliver);
        if (goalService instanceof com.openjiuwen.service.goal.DefaultGoalService service) {
            // Every change of the state of a goal becomes an event, whoever made the change.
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
        GoalContext context = change.context();
        GoalStateChange.Kind kind;
        if (change.previous() == null) {
            kind = GoalStateChange.Kind.CREATED;
        } else {
            kind = switch (context.getStatus()) {
                case WAITING -> GoalStateChange.Kind.WAITING;
                case SUSPENDED -> GoalStateChange.Kind.SUSPENDED;
                case CLOSED -> GoalStateChange.Kind.CLOSED;
                default -> GoalStateChange.Kind.RESUMED;
            };
        }
        record.events().emit(record.currentRunId(), null, EventType.GOAL_STATE, new GoalStateChange(change.goalId(),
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
        // The event name the existing front end knows for a run that needs the user to answer.
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("event", QUESTION_EVENT);
        status.put("content", question);
        record.events().emit(record.currentRunId(), messageId, EventType.CUSTOM, status);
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
            if (context.getStatus() == status) {
                return;
            }
            context.setStatus(status);
            context.setWaitReason(reason);
            goals.commit(context);
        } catch (GoalValidationException | GoalNotFoundException rejected) {
            // The agent put the goal aside or closed it meanwhile; its state stands.
            log.debug("State of the goal was not changed to {} goalId={} reason={}", status, record.goalId(),
                    rejected.getMessage());
        }
    }

    @Override
    public Mono<Receipt> submit(InboundMessage message) {
        return Mono.fromCallable(() -> acceptAndStart(message)).subscribeOn(scheduler);
    }

    @Override
    public Flux<OutputEvent> subscribe(SubscriptionRequest request) {
        GoalRecord record = recordOf(request);
        if (record == null) {
            return Flux.error(new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.GOAL_NOT_FOUND, "nothing to subscribe to")));
        }
        return record.events().stream(request.afterSequence());
    }

    @Override
    public Mono<Receipt> control(ControlCommand command) {
        return Mono.fromCallable(() -> applyControl(command)).subscribeOn(scheduler);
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
        return Flux.defer(() -> {
            Accepted accepted = accept(message);
            if (accepted.record() == null) {
                return Flux.error(new EngineRequestException(
                        RuntimeError.of(RuntimeErrorCode.INVALID_INPUT, accepted.receipt().reason())));
            }
            // The subscriber is attached before the goal starts, so that it also receives the
            // transient events of the first run.
            GoalRecord record = accepted.record();
            // The response stays open while a remote call settles, so that a caller who waits
            // sees the final answer of its input. It ends when the goal needs the user, closes,
            // stops on its own, or waits for a remote result for too long.
            long[] remoteWaitingSince = {-1L};
            Flux<Long> turnEnd = Flux.interval(Duration.ofMillis(TURN_POLL_MILLIS))
                    .filter(tick -> DefaultRuntimeEngine.turnEnded(record, remoteWaitingSince)).take(1);
            return record.events().streamLive().takeUntilOther(turnEnd)
                    .doOnSubscribe(ignored -> {
                        if (record.clarification() != null) {
                            askWhichGoal(record);
                        } else {
                            start(record);
                        }
                    });
        });
    }

    /**
     * Stops the engine's threads. A run that is executing finishes its current call to the agent.
     */
    public void close() {
        for (String agentId : startedAgents) {
            GoalAgentHandler agent = agents.apply(agentId);
            if (agent != null) {
                agent.stop();
            }
        }
        executor.shutdown();
        scheduler.dispose();
    }

    /**
     * Starts an agent before its first use. Starting may block, so it is called on a thread of the
     * engine.
     *
     * @param agentId agent identifier
     * @param agent the agent
     */
    private void startAgent(String agentId, GoalAgentHandler agent) {
        if (startedAgents.add(agentId)) {
            agent.start();
            log.info("Agent started agentId={}", agentId);
        }
    }

    private Receipt acceptAndStart(InboundMessage message) {
        Accepted accepted = accept(message);
        if (accepted.record() != null) {
            start(accepted.record());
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
        String key = message.agentId() + '\n' + message.sessionId() + '\n' + message.messageId();
        Receipt seen = receiptOf(key);
        if (seen != null) {
            return new Accepted(null, seen);
        }
        Accepted accepted;
        try {
            Routed routed = route(message);
            GoalRecord record = routed.record();
            boolean idle = record.offer(routed.message());
            Registry.Session session = registry.session(record.agentId(), record.sessionId());
            registry.remember(session, record.goalId(), true, message.text());
            if (idle) {
                Registry.queue(session, record);
            }
            Receipt receipt = record.hasGoal() ? Receipt.forGoal(message.messageId(), record.goalId())
                    : Receipt.forRun(message.messageId(), record.id());
            accepted = new Accepted(record, receipt);
        } catch (EngineRequestException rejection) {
            accepted = new Accepted(null, Receipt.rejected(message.messageId(), rejection.getError().message()));
        }
        remember(key, accepted.receipt());
        return accepted;
    }

    private Routed route(InboundMessage message) {
        GoalAgentHandler handler = agents.apply(message.agentId());
        if (handler == null) {
            throw new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.UNKNOWN_AGENT, "agent not hosted " + message.agentId()));
        }
        if (!message.target().isEmpty()) {
            return new Routed(resolveTarget(message), message);
        }
        if (message.trigger() == Trigger.CONTROL) {
            return new Routed(goalOfControl(message), forControl(message));
        }
        if (!handler.supportsGoals()) {
            return new Routed(registry.addRunWithoutGoal(message.sessionId(), message.agentId(), message.subject()),
                    message);
        }
        if (goals == null) {
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.UNSUPPORTED,
                    "the agent works with goals but this runtime has no goal service"));
        }
        Registry.Session session = registry.session(message.agentId(), message.sessionId());
        List<GoalView> openGoals = registry.openGoals(message.agentId(), message.sessionId(),
                message.subject().userId()).stream().map(this::toView).toList();
        InputDecision decision;
        try {
            decision = handler.decideInput(
                    new InputContext(Requests.forClassification(message), Registry.history(session), openGoals));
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
            return new Routed(ask, message);
        }
        GoalRecord existing = registry.goal(decision.goalId());
        boolean foreign = existing == null || !existing.sessionId().equals(message.sessionId())
                || !existing.subject().userId().equals(message.subject().userId()) || !existing.isOpen();
        if (foreign) {
            log.warn("Input was decided for a goal that is not open; a new goal is started goalId={}",
                    decision.goalId());
            return new Routed(createGoal(message, null), message);
        }
        // An input that changes the goal is marked, so that it is not taken for an answer.
        Map<String, Object> metadata = new LinkedHashMap<>(message.metadata());
        if (decision.modification()) {
            metadata.put(KEY_INPUT_KIND, INPUT_KIND_MODIFICATION);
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
        record.events().emit(record.currentRunId(), null, EventType.CLARIFICATION_REQUIRED, record.clarification());
        record.setClosed(true);
        record.events().completeAll();
        registry.forgetRunWithoutGoal(record);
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
        List<GoalRecord> open = registry.openGoals(message.agentId(), message.sessionId(), message.subject().userId());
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

    /** Marks a control with what it asks the agent to do. */
    private static InboundMessage forControl(InboundMessage message) {
        Map<String, Object> metadata = new LinkedHashMap<>(message.metadata());
        metadata.put(Requests.KEY_CONTROL, "pause".equals(message.text()) ? ControlAction.PAUSE_GOAL.name()
                : ControlAction.CANCEL_GOAL.name());
        return new InboundMessage(message.agentId(), message.sessionId(), message.messageId(), message.subject(),
                message.content(), message.target(), message.trigger(), metadata);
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
        boolean sameSession = record.sessionId().equals(message.sessionId());
        boolean sameUser = record.subject().userId().equals(message.subject().userId());
        if (!sameSession || !sameUser) {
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
        boolean missing = record == null || !record.sessionId().equals(command.sessionId())
                || !record.subject().userId().equals(command.subject().userId()) || !record.isOpen();
        if (missing) {
            return Receipt.rejected(name, "the addressed goal does not exist or is closed");
        }
        if (command.action() == ControlAction.CANCEL_RUN) {
            record.setCancelled(true);
            return receiptFor(name, record);
        }
        return askAgentToControl(record, command.subject(), command.action());
    }

    private Receipt askAgentToControl(GoalRecord record, TrustedSubject subject, ControlAction action) {
        InboundMessage input = new InboundMessage(record.agentId(), record.sessionId(),
                "control-" + action + "-" + record.id(), subject, List.of(), Target.goal(record.id()), Trigger.CONTROL,
                Map.of(Requests.KEY_CONTROL, action.name()));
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
        if (record.hasGoal() && record.takeCreationPending()) {
            onGoalChange(new com.openjiuwen.service.goal.DefaultGoalService.GoalChange(record.goalId(), null,
                    goals.read(record.goalId())));
        }
        schedule(registry.session(record.agentId(), record.sessionId()));
    }

    /** Starts the goals of a session that have their turn. */
    private void schedule(Registry.Session session) {
        GoalAgentHandler handler = agents.apply(session.agentId());
        int declared = handler == null ? Integer.MAX_VALUE : handler.maxConcurrentGoals(session.sessionId());
        int limit = Math.max(1, Math.min(declared, maxConcurrentRuns));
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
            startAgent(record.agentId(), agents.apply(record.agentId()));
            if (prepareInstance(record)) {
                process(record, session);
            }
        } catch (RuntimeException | Error failure) {
            // A failure of the engine itself must not leave the goal hanging without a word.
            log.error("Run failed in the engine goalId={}", record.id(), failure);
            record.events().emit(record.currentRunId(), null, EventType.ERROR,
                    RuntimeError.of(RuntimeErrorCode.EXECUTION_FAILED, "the runtime failed while running the goal"));
            record.events().emit(record.currentRunId(), null, EventType.RUN_STATE, RunState.FAILED);
            record.setWaitingFor(null);
        } finally {
            // An input may have arrived while the goal ran, for example a remote result. The goal
            // is then put back in line for its next turn.
            boolean more = record.isOpen() && record.hasPendingInput();
            record.endExecution();
            session.leave();
            if (more) {
                Registry.queue(session, record);
            }
            settle(record);
            schedule(session);
        }
    }

    /**
     * Prepares the agent instance of a goal when the goal runs for the first time.
     *
     * @param record the goal
     * @return {@code true} when the goal may run
     */
    private boolean prepareInstance(GoalRecord record) {
        if (!record.hasGoal() || record.isInstancePrepared()) {
            return true;
        }
        GoalAgentHandler handler = agents.apply(record.agentId());
        if (handler == null) {
            log.warn("Agent is no longer hosted goalId={}", record.id());
            return false;
        }
        Optional<Object> token = handler.prepareGoal(new GoalStart(record.goalId(), record.sessionId(),
                record.subject()));
        record.setGoalToken(token.orElse(null));
        record.setInstancePrepared(true);
        return true;
    }

    private void process(GoalRecord record, Registry.Session session) {
        InboundMessage input;
        while ((input = record.poll()) != null) {
            if (!record.isOpen()) {
                return;
            }
            if (input.trigger() == Trigger.USER_INPUT && record.remoteAwaitingAnswer() != null) {
                // A remote capability asked the user. Whatever the user says next reaches it: an
                // answer completes the call, and other words are its own to interpret, for example
                // as a refusal or as a request it does not handle. The goal waits for the remote
                // capability from now on, so that the caller sees what comes of it.
                record.setWaitingFor(WaitReason.EXTERNAL_RESULT);
                remote.reply(record, input.text());
                return;
            }
            execute(record, session, input);
            if (!record.isOpen() || record.waitingFor() != null) {
                return;
            }
        }
    }

    private void execute(GoalRecord record, Registry.Session session, InboundMessage input) {
        GoalAgentHandler handler = agents.apply(record.agentId());
        if (handler == null) {
            return;
        }
        String runId = record.newRunId();
        boolean resumed = record.waitingFor() != null;
        record.setWaitingFor(null);
        record.setLastQuestion(null);
        record.setCancelled(false);
        if (resumed) {
            syncStatus(record, GoalStatus.ACTIVE, null);
        }
        record.events().emit(runId, input.messageId(), EventType.RUN_STATE, RunState.RUNNING);
        String control = input.trigger() == Trigger.CONTROL
                ? String.valueOf(input.metadata().getOrDefault(Requests.KEY_CONTROL, ControlAction.CANCEL_GOAL.name()))
                : null;
        ServeRequest request = Requests.forInput(record, input, remoteResults(input), control, runId);
        AgentRunner.Emitter emitter = (type, payload, messageId) -> record.events().emit(runId, messageId, type,
                payload);
        AgentRunner.Round round = new AgentRunner(handler).run(record, request, emitter, input.messageId());
        finish(record, session, input, round);
        record.events().emit(runId, input.messageId(), EventType.RUN_STATE, stateOf(round));
    }

    private void finish(GoalRecord record, Registry.Session session, InboundMessage input, AgentRunner.Round round) {
        switch (round.outcome()) {
            case WAITING_FOR_USER:
                for (Map<String, Object> interrupt : round.interrupts()) {
                    String question = String.valueOf(interrupt.get("message"));
                    registry.remember(session, record.goalId(), false, question);
                    record.setLastQuestion(question);
                    askUser(record, input.messageId(), question, interrupt);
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
                registry.remember(session, record.goalId(), false, textOf(round.result()));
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
     * Checks whether the agent closed the goal, and releases the agent instance when it did.
     */
    private void settle(GoalRecord record) {
        if (!record.hasGoal()) {
            if (!record.isOpen()) {
                record.events().completeAll();
                registry.forgetRunWithoutGoal(record);
            }
            return;
        }
        boolean closed = goals != null && goals.read(record.goalId()).getStatus() == GoalStatus.CLOSED;
        if (closed && record.isOpen()) {
            record.setClosed(true);
            releaseInstance(record);
            record.events().completeAll();
            log.info("Goal closed goalId={}", record.goalId());
        }
    }

    private void releaseInstance(GoalRecord record) {
        if (!record.isInstancePrepared()) {
            return;
        }
        GoalAgentHandler handler = agents.apply(record.agentId());
        if (handler != null) {
            handler.completeGoal(record.goalId(), record.token());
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
    private record Accepted(GoalRecord record, Receipt receipt) {
    }

    /** Receives what the remote coordinator cannot handle by itself. */
    private final class RemoteListener implements RemoteCoordinator.Listener {

        @Override
        public void onResults(GoalRecord record, Map<String, String> results, boolean failed) {
            if (!record.isOpen()) {
                return;
            }
            // The result is delivered with what the user's request carried, so that the agent
            // continues with the same request context as before the call.
            Map<String, Object> metadata = new LinkedHashMap<>(record.lastUserMetadata());
            // How the user's input was placed applies to that input only, not to the result.
            metadata.remove(KEY_INPUT_KIND);
            metadata.remove(Requests.KEY_CONTROL);
            metadata.put(Requests.KEY_REMOTE_RESULTS, results);
            InboundMessage input = new InboundMessage(record.agentId(), record.sessionId(),
                    "remote-" + record.id() + '-' + results.size(), record.subject(), record.lastUserInput(), Target.none(),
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
            payload.put("question", question);
            // From now on the goal waits for the user, not for the remote capability.
            record.setWaitingFor(WaitReason.USER_INPUT);
            record.setLastQuestion(String.valueOf(question));
            syncStatus(record, GoalStatus.WAITING, GoalWaitReason.USER_INPUT);
            askUser(record, null, String.valueOf(question), payload);
        }
    }
}
