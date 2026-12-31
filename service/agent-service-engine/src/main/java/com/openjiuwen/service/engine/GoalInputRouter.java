/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.GoalView;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.InputContext;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.InputDecisionException;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.WaitReason;
import com.openjiuwen.service.spec.goal.CreateGoal;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalSummary;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

/** Resolves ownership and action once, before scheduling. Does not run a handler. */
final class GoalInputRouter {
    private final Function<String, GoalAgentRegistration> agents;
    private final Registry registry;
    private final GoalService goals;
    private final SessionRecords sessions;
    private final Predicate<GoalRecord> canInput;

    GoalInputRouter(Function<String, GoalAgentRegistration> agents, Registry registry, GoalService goals,
            SessionRecords sessions, Predicate<GoalRecord> canInput) {
        this.canInput = canInput;
        this.agents = agents;
        this.registry = registry;
        this.goals = goals;
        this.sessions = sessions;
    }

    /** A record together with the input it receives. */
    record Routed(GoalRecord record, InboundMessage message) {
    }

    Routed route(InboundMessage message) {
        GoalAgentRegistration agent = agents.apply(message.agentId());
        if (agent == null) {
            throw new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.UNKNOWN_AGENT, "agent not hosted " + message.agentId()));
        }
        if (message.trigger() == Trigger.USER_INPUT && message.metadata().containsKey(Requests.KEY_CONTROL)) {
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.INVALID_INPUT,
                    "use a control message to request a goal action"));
        }
        if (message.trigger() == Trigger.CONTROL) {
            if (!message.target().isEmpty() && message.target().goalId() == null) {
                throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.INVALID_INPUT,
                        "goal control requires a goal target"));
            }
            // A control names a goal or applies to the goal of the conversation; it never goes
            // through the placement of an input.
            InboundMessage control = forControl(message);
            return new Routed(message.target().isEmpty() ? goalOfControl(control) : resolveTarget(control),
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
        Optional<Registry.Choice> choice = Registry.choice(session, message.subject(), message.text());
        if (choice.isPresent()) {
            Registry.Choice chosen = choice.get();
            // The user answered the question of the engine with a number: the input that could not
            // be placed before now belongs to the goal of that number.
            requireInput(chosen.goal(), message);
            if (chosen.control() != null) {
                return routeControl(message, chosen.goal(), chosen.control(), List.of(ContentPart.text(chosen.text())));
            }
            return new Routed(chosen.goal(), new InboundMessage(message.agentId(), message.sessionId(),
                    message.messageId(), message.subject(), List.of(ContentPart.text(chosen.text())), Target.none(),
                    Trigger.USER_INPUT, message.metadata()));
        }
        return classify(message, agent, session);
    }

    private Routed classify(InboundMessage message, GoalAgentRegistration agent, Registry.Session session) {
        List<GoalView> openGoals = registry.openGoals(message.agentId(), message.sessionId(), message.subject())
                .stream().filter(canInput).map(this::toView).toList();
        InputDecision decision;
        try {
            decision = agent.classifier().classify(
                    new InputContext(Requests.forClassification(message),
                            Registry.history(session, message.subject()), openGoals,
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
            offered.forEach(goal -> requireInput(goal, message));
            Registry.clarify(session, message.subject(), offered, message.text(), decision.control());
            GoalRecord ask = registry.addRunWithoutGoal(message.sessionId(), message.agentId(), message.subject());
            ask.setClarification(decision.clarification());
            return new Routed(ask, message);
        }
        GoalRecord existing = registry.goal(decision.goalId());
        requireInput(existing, message);
        if (decision.control() != null) {
            return routeControl(message, existing, decision.control(), message.content());
        }
        // An input that changes the goal is marked, so that it is not taken for an answer.
        Map<String, Object> metadata = new LinkedHashMap<>(message.metadata());
        if (decision.isModification()) {
            metadata.put(DefaultRuntimeEngine.KEY_INPUT_KIND, DefaultRuntimeEngine.INPUT_KIND_MODIFICATION);
            if (decision.description() != null) {
                // What the goal is about after the change, as the agent described it.
                metadata.put(DefaultRuntimeEngine.KEY_MODIFIED_DESCRIPTION, decision.description());
            }
        }
        return new Routed(existing, new InboundMessage(message.agentId(), message.sessionId(), message.messageId(),
                message.subject(), message.content(), message.target(), message.trigger(), metadata));
    }

    /**
     * Addressing a suspended goal does not authorize resuming it.
     *
     * @param goal goal to inspect
     * @param input message being routed
     * @return applicable control action, or empty for ordinary input
     */
    Optional<ControlAction> action(GoalRecord goal, InboundMessage input) {
        if (input.trigger() == Trigger.CONTROL) {
            String control = String.class.cast(input.metadata().get(Requests.KEY_CONTROL));
            return Optional.of(ControlAction.valueOf(control));
        }
        if (!goal.isPutAside() || input.trigger() != Trigger.USER_INPUT || modification(input)) {
            return Optional.empty();
        }
        GoalAgentRegistration agent = agents.apply(goal.agentId());
        return agent != null && agent.worksWithGoals() && agent.classifier().requestsResume(input.text())
                ? Optional.of(ControlAction.RESUME_GOAL) : Optional.empty();
    }

    static boolean modification(InboundMessage input) {
        return DefaultRuntimeEngine.INPUT_KIND_MODIFICATION.equals(
                input.metadata().get(DefaultRuntimeEngine.KEY_INPUT_KIND));
    }

    static Routed routeControl(InboundMessage message, GoalRecord goal, ControlAction action,
            List<ContentPart> content) {
        Map<String, Object> metadata = new LinkedHashMap<>(message.metadata());
        metadata.put(Requests.KEY_CONTROL, action.name());
        return new Routed(goal, new InboundMessage(message.agentId(), message.sessionId(), message.messageId(),
                message.subject(), content, Target.goal(goal.goalId()), Trigger.CONTROL, metadata));
    }

    /**
     * Finds the goal a control applies to when the control names none: the goal of the conversation
     * that waits for the user or is running, or the only goal that is open.
     *
     * @param message the control
     * @return the goal
     */
    private GoalRecord goalOfControl(InboundMessage message) {
        List<GoalRecord> open = registry.openGoals(message.agentId(), message.sessionId(), message.subject())
                .stream().filter(canInput).toList();
        boolean isResume = ControlAction.RESUME_GOAL.name().equals(message.metadata().get(Requests.KEY_CONTROL));
        List<GoalRecord> candidates = open.stream().filter(record -> isResume ? record.isPutAside()
                : record.waitingFor() == WaitReason.USER_INPUT || record.isExecuting()).toList();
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
     * message, or from the text of the message, which names the requested action.
     *
     * @param message the control
     * @return the control, marked with its action
     * @throws EngineRequestException when the action is missing or is not known
     */
    private static InboundMessage forControl(InboundMessage message) {
        String action = message.metadata().get(Requests.KEY_CONTROL) instanceof String named ? named.trim()
                .toLowerCase(java.util.Locale.ROOT) : message.text().trim().toLowerCase(java.util.Locale.ROOT);
        ControlAction control = switch (action) {
            case "resume", "resume_goal" -> ControlAction.RESUME_GOAL;
            case "pause", "pause_goal" -> ControlAction.PAUSE_GOAL;
            case "cancel", "cancel_goal" -> ControlAction.CANCEL_GOAL;
            default -> null;
        };
        if (control == null) {
            // A control whose action is not understood must not reach the agent: the agent would
            // act on an action the caller never asked for.
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.INVALID_INPUT,
                    "the control action is missing or not known: pause, resume and cancel are supported"));
        }
        Map<String, Object> metadata = new LinkedHashMap<>(message.metadata());
        metadata.put(Requests.KEY_CONTROL, control.name());
        return new InboundMessage(message.agentId(), message.sessionId(), message.messageId(), message.subject(),
                message.content(), message.target(), message.trigger(), metadata);
    }

    private GoalRecord createGoal(InboundMessage message, String description) {
        if (goals == null) {
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.UNSUPPORTED,
                    "the agent works with goals but this runtime has no goal service"));
        }
        GoalContext created = goals.create(new CreateGoal(message.agentId(), message.sessionId(),
                message.subject().tenantId(), message.subject().userId(),
                description == null ? message.text() : description, message.subject().spaceId(),
                message.subject().projectId()));
        GoalRecord record = registry.addGoal(created.getGoalId(), message.sessionId(), message.agentId(),
                message.subject());
        // Which input started the goal is told to every goal of the session.
        sessions.markBaseline(record);
        sessions.goal(record, created, message.text());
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
        return requireInput(record, message);
    }

    private GoalRecord requireInput(GoalRecord record, InboundMessage message) {
        if (record == null) {
            throw new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.GOAL_NOT_FOUND, "the addressed goal does not exist"));
        }
        if (!record.agentId().equals(message.agentId()) || !record.sessionId().equals(message.sessionId())
                || !record.subject().equals(message.subject()) || !canInput.test(record)) {
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.TARGET_FORBIDDEN,
                    "the addressed goal belongs to another session or user"));
        }
        if (!record.isOpen()) {
            throw new EngineRequestException(
                    RuntimeError.of(RuntimeErrorCode.GOAL_CLOSED, "the addressed goal is closed"));
        }
        if (message.target().interactionId() != null || message.target().operationId() != null) {
            throw new EngineRequestException(RuntimeError.of(RuntimeErrorCode.UNSUPPORTED,
                    "directed replies are unavailable"));
        }
        return record;
    }
}
