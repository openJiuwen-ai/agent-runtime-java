/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalNotFoundException;
import com.openjiuwen.service.spec.goal.GoalService;
import com.openjiuwen.service.spec.goal.GoalPlan;
import com.openjiuwen.service.spec.goal.GoalTodo;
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
        Map<String, Object> entry = conversationEntry(goalId, true, text);
        SessionKey key = key(record);
        try {
            locked(key, () -> {
                Map<String, Object> stored = goals.readSessionRecord(key);
                write(key, SessionContext.INPUTS, appended(stored, SessionContext.INPUTS, input));
                write(key, SessionContext.HISTORY, appended(stored, SessionContext.HISTORY, entry));
                return null;
            });
        } catch (GoalValidationException rejected) {
            log.debug("Input was not recorded in the session sessionId={} reason={}", record.sessionId(),
                    rejected.getMessage());
        }
    }

    /**
     * Notes where the conversation of the session ends for a goal that was just created. The goal
     * refers to the shared part of the session up to here from now on.
     *
     * @param record the goal that was created
     */
    void markBaseline(GoalRecord record) {
        if (goals == null || !record.hasGoal()) {
            return;
        }
        try {
            GoalContext context = goals.read(record.goalId());
            if (context.getSharedBaseline() != null) {
                return;
            }
            SessionKey key = key(record);
            Long last = locked(key, () -> lastSequence(goals.readSessionRecord(key)));
            if (last == null) {
                return;
            }
            context.setSharedBaseline(last);
            goals.commit(context);
        } catch (GoalValidationException | GoalNotFoundException rejected) {
            log.debug("Baseline of the goal was not recorded goalId={} reason={}", record.goalId(),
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
        note(record, false, text);
    }

    /**
     * Notes what an agent told the user besides its answer, for example a service it suggested.
     * Such messages are part of what the session shares: a later goal understands a short reply
     * such as "好的" only when it knows what was suggested before.
     *
     * @param record the goal that said it
     * @param text what was said
     */
    void message(GoalRecord record, String text) {
        note(record, false, text);
    }

    private void note(GoalRecord record, boolean fromUser, String text) {
        if (goals == null || text == null || text.isBlank()) {
            return;
        }
        String goalId = record.hasGoal() ? record.goalId() : null;
        Map<String, Object> entry = conversationEntry(goalId, fromUser, text);
        SessionKey key = key(record);
        try {
            locked(key, () -> {
                write(key, SessionContext.HISTORY,
                        appended(goals.readSessionRecord(key), SessionContext.HISTORY, entry));
                return null;
            });
        } catch (GoalValidationException rejected) {
            log.debug("Entry was not recorded in the session sessionId={} reason={}", record.sessionId(),
                    rejected.getMessage());
        }
    }

    private static Map<String, Object> conversationEntry(String goalId, boolean fromUser, String text) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("fromUser", fromUser);
        entry.put("text", text);
        entry.put("goalId", goalId);
        return entry;
    }

    /**
     * Returns the shared part of the session a goal refers to, as it was when the goal was
     * created: how the goals of the session stand, and the conversation up to the goal's baseline.
     * The goal's own words are left out: the run carries them already.
     *
     * @param record the goal
     * @return the shared part for the goal, or {@code null} when the goal refers to none
     */
    Map<String, Object> sharedFor(GoalRecord record) {
        if (goals == null || !record.hasGoal()) {
            return null;
        }
        try {
            Long baseline = goals.read(record.goalId()).getSharedBaseline();
            if (baseline == null) {
                return null;
            }
            SessionKey key = key(record);
            Map<String, Object> shared = goals.readSessionRecord(key);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("goals", list(shared.get(SessionContext.GOALS)));
            List<Object> conversation = new ArrayList<>();
            List<?> entries = list(shared.get(SessionContext.HISTORY));
            // Only the end of the conversation is handed over, and never more than a bounded amount.
            for (int index = Math.max(0, entries.size() - SHARED_ENTRIES_LIMIT); index < entries.size(); index++) {
                if (entryIsBefore(entries.get(index), baseline) && !isOwn(entries.get(index), record.goalId())) {
                    conversation.add(entries.get(index));
                }
            }
            result.put("conversation", conversation);
            return result;
        } catch (GoalValidationException | GoalNotFoundException rejected) {
            log.debug("Shared part of the session was not read goalId={} reason={}", record.goalId(),
                    rejected.getMessage());
            return null;
        }
    }

    /** How many entries of the conversation are handed to a goal at most. */
    private static final int SHARED_ENTRIES_LIMIT = 40;

    /** Whether an entry is what was said in the goal itself; the run carries that already. */
    private static boolean isOwn(Object entry, String goalId) {
        return entry instanceof Map<?, ?> map && goalId.equals(map.get("goalId"));
    }

    private static boolean entryIsBefore(Object entry, long baseline) {
        return entry instanceof Map<?, ?> map && map.get("seq") instanceof Number seq && seq.longValue() <= baseline;
    }

    private static Long lastSequence(Map<String, Object> stored) {
        List<?> entries = list(stored.get(SessionContext.HISTORY));
        if (entries.isEmpty()) {
            return 0L;
        }
        Object last = entries.get(entries.size() - 1);
        return last instanceof Map<?, ?> map && map.get("seq") instanceof Number seq ? seq.longValue() : 0L;
    }

    /** Runs a change of the record of one session alone: two changes at once would lose one of them. */
    private <T> T locked(SessionKey key, java.util.function.Supplier<T> change) throws GoalValidationException {
        Object lock = locks.computeIfAbsent(key.agentId() + "\n" + key.sessionId() + "\n" + key.userId(),
                ignored -> new Object());
        synchronized (lock) {
            return change.get();
        }
    }

    private final java.util.concurrent.ConcurrentHashMap<String, Object> locks = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Writes how a goal of the session stands: what it is about, its state, its steps, and how it
     * ended. The goal is added when it is not told yet, and its entry is replaced otherwise.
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
            goal.put("steps", stepsOf(context));
            SessionKey key = key(record);
            locked(key, () -> {
                List<Object> told = new ArrayList<>();
                boolean replaced = false;
                for (Object entry : list(goals.readSessionRecord(key).get(SessionContext.GOALS))) {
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
                return null;
            });
        } catch (GoalValidationException | GoalNotFoundException rejected) {
            log.debug("Goal was not recorded in the session goalId={} reason={}", record.goalId(),
                    rejected.getMessage());
        }
    }

    /** The steps of the latest plan of a goal, as the session tells them: what each step is and how it stands. */
    private static List<Map<String, Object>> stepsOf(GoalContext context) {
        List<GoalPlan> plans = context.getPlans();
        List<Map<String, Object>> steps = new ArrayList<>();
        if (!plans.isEmpty()) {
            for (GoalTodo todo : plans.get(plans.size() - 1).todos()) {
                Map<String, Object> step = new LinkedHashMap<>();
                step.put("capability", todo.capability());
                step.put("status", todo.status());
                steps.add(step);
            }
        }
        return steps;
    }

    private static List<Object> appended(Map<String, Object> record, String name, Map<String, Object> entry) {
        List<Object> entries = new ArrayList<>(list(record.get(name)));
        if (SessionContext.HISTORY.equals(name)) {
            // Every entry of the conversation has a number: a goal refers to the conversation by it.
            entry.put("seq", lastSequence(record));
        }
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
                    message.subject().userId(), message.subject().tenantId(), message.subject().spaceId(),
                    message.subject().projectId())).agentData();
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
        return new SessionKey(record.agentId(), record.sessionId(), record.subject().userId(),
                record.subject().tenantId(), record.subject().spaceId(), record.subject().projectId());
    }

    private void write(SessionKey key, String name, Object value) {
        goals.writeSessionRecord(key, Map.of(name, value));
    }
}
