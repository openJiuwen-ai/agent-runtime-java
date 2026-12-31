/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What all goals of one session share.
 *
 * <p>The context of a session has two parts. The part a goal keeps for itself belongs to that
 * goal alone. The part described here belongs to the session: every goal of the session reads it,
 * and the agent of the goal may add to it.
 *
 * <p>Two sides write it, each under names of its own. The runtime engine writes what it knows
 * about the session under names that start with {@code runtime.}: the inputs of the user, the
 * goals of the session and how each of them ended, and the conversation so far. An agent writes
 * what it learned under other names. When a goal reads its context, the engine builds this view
 * from the record of the session.
 *
 * @param inputs the inputs of the user, oldest first
 * @param goals every goal of the session, oldest first
 * @param history the inputs of the user and the answers given to them, oldest first
 * @param agentData what agents of the session wrote, by name
 * @since 0.1.6
 */
public record SessionContext(List<Input> inputs, List<SessionGoal> goals, List<Message> history,
        Map<String, Object> agentData) {

    /** Name of the inputs of the user in the record of a session. */
    public static final String INPUTS = "runtime.inputs";

    /** Name of the goals of the session in the record of a session. */
    public static final String GOALS = "runtime.goals";

    /** Name of the conversation in the record of a session. */
    public static final String HISTORY = "runtime.history";

    /** Every name the runtime engine writes under starts with this prefix. */
    public static final String RUNTIME_PREFIX = "runtime.";

    public SessionContext {
        inputs = inputs == null ? List.of() : List.copyOf(inputs);
        goals = goals == null ? List.of() : List.copyOf(goals);
        history = history == null ? List.of() : List.copyOf(history);
        agentData = agentData == null ? Map.of() : Map.copyOf(agentData);
    }

    /**
     * An input of the user.
     *
     * @param text what the user wrote
     * @param goalId the goal the input was given to; {@code null} when it was given to none
     * @param time when the input arrived
     */
    public record Input(String text, String goalId, Instant time) {
    }

    /**
     * A goal of the session as the shared part of the context tells it.
     *
     * @param goalId goal identifier
     * @param description what the goal is about
     * @param inputText the input that started the goal
     * @param status state of the goal, such as {@code ACTIVE} or {@code CLOSED}
     * @param outcome how the goal ended; {@code null} while it is open
     * @param conclusion what the goal achieved, as the agent stated it; {@code null} until then
     * @param steps the steps of the latest plan, each with its state; empty before a plan was made
     */
    public record SessionGoal(String goalId, String description, String inputText, String status, String outcome,
            String conclusion, List<Step> steps) {
    }

    /**
     * A step of a goal's plan.
     *
     * @param capability the service that does the step
     * @param status state of the step, such as {@code PENDING}, {@code RUNNING} or {@code SUCCEEDED}
     */
    public record Step(String capability, String status) {
    }

    /**
     * One entry of the conversation.
     *
     * @param fromUser {@code true} for an input of the user, {@code false} for an answer
     * @param text what was said
     * @param goalId the goal the entry belongs to; {@code null} when it belongs to none
     * @param seq number of the entry in the conversation, growing with every entry
     */
    public record Message(boolean fromUser, String text, String goalId, long seq) {
    }

    /**
     * Builds the shared part of the context from the record of a session.
     *
     * @param record the record of the session, as {@link GoalService#readSessionRecord(SessionKey)}
     *     returns it; may be {@code null}
     * @return the shared part of the context
     */
    public static SessionContext of(Map<String, Object> record) {
        if (record == null || record.isEmpty()) {
            return new SessionContext(List.of(), List.of(), List.of(), Map.of());
        }
        List<Input> inputs = new ArrayList<>();
        for (Object entry : list(record.get(INPUTS))) {
            if (entry instanceof Map<?, ?> map) {
                inputs.add(new Input(text(map.get("text")), text(map.get("goalId")), time(map.get("time"))));
            }
        }
        List<SessionGoal> goals = new ArrayList<>();
        for (Object entry : list(record.get(GOALS))) {
            if (entry instanceof Map<?, ?> map) {
                List<Step> steps = steps(map);
                goals.add(new SessionGoal(text(map.get("goalId")), text(map.get("description")),
                        text(map.get("inputText")), text(map.get("status")), text(map.get("outcome")),
                        text(map.get("conclusion")), steps));
            }
        }
        List<Message> history = new ArrayList<>();
        for (Object entry : list(record.get(HISTORY))) {
            if (entry instanceof Map<?, ?> map) {
                history.add(new Message(Boolean.TRUE.equals(map.get("fromUser")), text(map.get("text")),
                        text(map.get("goalId")), map.get("seq") instanceof Number seq ? seq.longValue() : 0L));
            }
        }
        Map<String, Object> agentData = new LinkedHashMap<>();
        record.forEach((name, value) -> {
            if (!name.startsWith(RUNTIME_PREFIX)) {
                agentData.put(name, value);
            }
        });
        return new SessionContext(inputs, goals, history, agentData);
    }

    private static List<Step> steps(Map<?, ?> map) {
        List<Step> steps = new ArrayList<>();
        for (Object step : list(map.get("steps"))) {
            if (step instanceof Map<?, ?> detail) {
                steps.add(new Step(text(detail.get("capability")), text(detail.get("status"))));
            }
        }
        return steps;
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Instant time(Object value) {
        return value instanceof Instant instant ? instant : null;
    }
}
