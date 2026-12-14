/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalNotFoundException;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalValidationException;
import com.openjiuwen.service.spec.goal.SessionContext;
import com.openjiuwen.service.spec.goal.SessionKey;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the runtime engine writes into the part of the context that all goals of a session share.
 *
 * <p>The engine is one of the two sides that write the shared part, see
 * {@link SessionContext}. It writes only under names that start with {@code runtime.}: the inputs
 * of the user, the goals of the session with how each of them ended, and the conversation. An
 * agent writes under names of its own and is never overwritten here.
 *
 * <p>Every method reads the record, changes the entry of the engine, and writes that entry back.
 * The caller keeps concurrent inputs of one session from interleaving, so nothing is lost.
 *
 * @since 0.1.6
 */
final class SessionRecords {

    private static final Logger log = LoggerFactory.getLogger(SessionRecords.class);

    /** How many inputs and how many entries of the conversation are kept for one session. */
    private static final int LIMIT = 200;

    private final GoalService goals;

    private final Clock clock;

    SessionRecords(GoalService goalService, Clock clock) {
        goals = goalService;
        this.clock = clock;
    }

    /**
     * Notes an input of the user, in the inputs of the session and in the conversation.
     *
     * @param record the goal, or the run without a goal, that received the input
     * @param text what the user wrote
     */
    void input(GoalRecord record, String text) {
        if (goals == null || text == null || text.isBlank()) {
            return;
        }
        String goalId = record.hasGoal() ? record.goalId() : null;
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("text", text);
        input.put("goalId", goalId);
        input.put("time", clock.instant());
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("fromUser", true);
        entry.put("text", text);
        entry.put("goalId", goalId);
        try {
            SessionKey key = key(record);
            write(key, SessionContext.INPUTS, appended(goals.readSessionRecord(key), SessionContext.INPUTS, input));
            write(key, SessionContext.HISTORY, appended(goals.readSessionRecord(key), SessionContext.HISTORY, entry));
        } catch (GoalValidationException rejected) {
            log.debug("Input was not recorded in the session sessionId={} reason={}", record.sessionId(),
                    rejected.getMessage());
        }
    }

    /**
     * Notes an answer given to the user in the conversation of the session.
     *
     * @param record the goal, or the run without a goal, that gave the answer
     * @param text what was said
     */
    void answer(GoalRecord record, String text) {
        if (goals == null || text == null || text.isBlank()) {
            return;
        }
        String goalId = record.hasGoal() ? record.goalId() : null;
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("fromUser", false);
        entry.put("text", text);
        entry.put("goalId", goalId);
        try {
            SessionKey key = key(record);
            write(key, SessionContext.HISTORY, appended(goals.readSessionRecord(key), SessionContext.HISTORY, entry));
        } catch (GoalValidationException rejected) {
            log.debug("Answer was not recorded in the session sessionId={} reason={}", record.sessionId(),
                    rejected.getMessage());
        }
    }

    /**
     * Writes how a goal of the session stands: what it is about, its state, and how it ended. The
     * goal is added when it is not told yet, and its entry is replaced otherwise.
     *
     * @param record the goal
     * @param inputText the input that started the goal; used only when the goal is told for the
     *     first time
     */
    void goal(GoalRecord record, String inputText) {
        if (goals == null || !record.hasGoal()) {
            return;
        }
        try {
            GoalContext context = goals.read(record.goalId());
            Map<String, Object> goal = new LinkedHashMap<>();
            goal.put("goalId", context.getGoalId());
            goal.put("description", context.getDescription());
            goal.put("status", context.getStatus().name());
            goal.put("outcome", context.getOutcome() == null ? null : context.getOutcome().name());
            goal.put("conclusion", context.getConclusionDescription());
            SessionKey key = key(record);
            List<Object> told = new ArrayList<>();
            boolean replaced = false;
            for (Object entry : list(this.goals.readSessionRecord(key).get(SessionContext.GOALS))) {
                if (entry instanceof Map<?, ?> map && context.getGoalId().equals(map.get("goalId"))) {
                    // What started the goal stays as it was told when the goal was created.
                    goal.put("inputText", map.get("inputText"));
                    replaced = true;
                    told.add(goal);
                } else {
                    told.add(entry);
                }
            }
            if (!replaced) {
                goal.put("inputText", inputText);
                told.add(goal);
            }
            write(key, SessionContext.GOALS, told);
        } catch (GoalValidationException | GoalNotFoundException rejected) {
            log.debug("Goal was not recorded in the session goalId={} reason={}", record.goalId(),
                    rejected.getMessage());
        }
    }

    private static List<Object> appended(Map<String, Object> record, String name, Map<String, Object> entry) {
        List<Object> entries = new ArrayList<>(list(record.get(name)));
        entries.add(entry);
        while (entries.size() > LIMIT) {
            entries.remove(0);
        }
        return entries;
    }

    /**
     * Returns what the agents of the session wrote into the shared part of the context.
     *
     * @param message an input of the session
     * @return the entries by name; empty when nothing was written
     */
    Map<String, Object> agentData(InboundMessage message) {
        if (goals == null) {
            return Map.of();
        }
        try {
            return goals.readSharedContext(new SessionKey(message.agentId(), message.sessionId(),
                    message.subject().userId())).agentData();
        } catch (GoalValidationException rejected) {
            log.debug("Shared context of the session was not read sessionId={} reason={}", message.sessionId(),
                    rejected.getMessage());
            return Map.of();
        }
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private static SessionKey key(GoalRecord record) {
        return new SessionKey(record.agentId(), record.sessionId(), record.subject().userId());
    }

    private void write(SessionKey key, String name, Object value) {
        goals.writeSessionRecord(key, Map.of(name, value));
    }
}
