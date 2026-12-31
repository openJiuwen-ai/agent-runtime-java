/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.middleware.goal;

import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.PersistenceCheckpointer;
import com.openjiuwen.core.graph.store.Store;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.checkpointer.step.StepCursor;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.service.spec.engine.GoalSessionIds;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Keeps the state of the sessions of goals in the context of their goal.
 *
 * <p>Core asks its checkpointer for the state of a session by the identifier of the session. For
 * a session that belongs to a goal, see {@link GoalSessionIds}, this checkpointer keeps the state
 * as data of the goal, and for every other session it leaves the work to the checkpointer Core
 * would use on its own. What a goal has to remember therefore outlives the handler that worked
 * on it: the next handler of the goal finds the conversation and the interrupted call where it
 * left off, and works with an empty context when the goal has none yet.
 *
 * <p>Workflows and the scan for steps of all sessions do not concern goals: they are left to the
 * checkpointer of Core.
 *
 * @since 0.1.6
 */
public final class GoalContextCheckpointer extends Checkpointer {
    /** The goal of the session a thread works on for the checkpointer; set while a session is worked on. */
    private static final ThreadLocal<String> GOAL = new ThreadLocal<>();

    /** The goal services of the process; a goal is kept by the one that knows it. */
    private final List<com.openjiuwen.service.spec.goal.GoalService> services = new CopyOnWriteArrayList<>();

    /** Keeps the state of the sessions of goals in whichever goal service knows the goal. */
    private final Checkpointer goals = new PersistenceCheckpointer(new GoalContextKvStore(services));

    /** The checkpointer used for sessions that belong to no goal. */
    private volatile Checkpointer other;

    /**
     * Creates the checkpointer.
     *
     * @param others the checkpointer Core uses for sessions that belong to no goal
     */
    GoalContextCheckpointer(Checkpointer others) {
        other = others;
    }

    /**
     * Also keeps the state of the sessions of goals that the given goal service knows.
     *
     * @param goalService service providing goal storage
     */
    void keepIn(com.openjiuwen.service.spec.goal.GoalService goalService) {
        if (!services.contains(goalService)) {
            // The service told last is asked first: it is the one the process works with now.
            services.add(0, goalService);
        }
    }

    /**
     * The checkpointer used for sessions that belong to no goal.
     *
     * @return delegate for sessions without a goal
     */
    Checkpointer others() {
        return other;
    }

    /**
     * Uses the given checkpointer for sessions that belong to no goal from now on.
     *
     * @param checkpointer delegate for sessions outside the goal engine
     */
    void useForOtherSessions(Checkpointer checkpointer) {
        other = checkpointer;
    }

    @Override
    public void preAgentExecute(BaseSession session, Object input) {
        run(session, store -> store.preAgentExecute(session, input));
    }

    @Override
    public void interruptAgentExecute(BaseSession session) {
        run(session, store -> store.interruptAgentExecute(session));
    }

    @Override
    public void postAgentExecute(BaseSession session) {
        run(session, store -> store.postAgentExecute(session));
    }

    @Override
    public void stepCompleted(BaseSession session, StepCursor cursor) {
        run(session, store -> store.stepCompleted(session, cursor));
    }

    @Override
    public StepCursor lastCompletedStep(BaseSession session) {
        return within(session, store -> store.lastCompletedStep(session));
    }

    @Override
    public void stepFailed(BaseSession session, StepCursor cursor) {
        run(session, store -> store.stepFailed(session, cursor));
    }

    @Override
    public StepCursor lastFailedStep(BaseSession session) {
        return within(session, store -> store.lastFailedStep(session));
    }

    @Override
    public boolean stepPaused(BaseSession session, StepCursor cursor, Map<String, Object> info) {
        return within(session, store -> store.stepPaused(session, cursor, info));
    }

    @Override
    public StepCursor lastPausedStep(BaseSession session) {
        return within(session, store -> store.lastPausedStep(session));
    }

    @Override
    public void preAgentTeamExecute(BaseSession session, Object input) {
        run(session, store -> store.preAgentTeamExecute(session, input));
    }

    @Override
    public void postAgentTeamExecute(BaseSession session) {
        run(session, store -> store.postAgentTeamExecute(session));
    }

    @Override
    public void preWorkflowExecute(BaseSession session, InteractiveInput input) {
        other.preWorkflowExecute(session, input);
    }

    @Override
    public void preWorkflowExecute(BaseSession session, Object input) {
        other.preWorkflowExecute(session, input);
    }

    @Override
    public void postWorkflowExecute(BaseSession session, Object output, Exception error) {
        other.postWorkflowExecute(session, output, error);
    }

    @Override
    public boolean sessionExists(String sessionId) {
        return GoalSessionIds.isGoalSession(sessionId) ? goals.sessionExists(sessionId)
                : other.sessionExists(sessionId);
    }

    @Override
    public void release(String sessionId) {
        // What a goal kept stays with the goal: the history of the goal can still be read.
        if (!GoalSessionIds.isGoalSession(sessionId)) {
            other.release(sessionId);
        }
    }

    @Override
    public List<StepCursor> scanRunningSteps() {
        return other.scanRunningSteps();
    }

    @Override
    public List<StepCursor> scanPausedSteps() {
        return other.scanPausedSteps();
    }

    @Override
    public void resumePaused(StepCursor cursor) {
        other.resumePaused(cursor);
    }

    @Override
    public void resumePaused(String sessionId) {
        if (!GoalSessionIds.isGoalSession(sessionId)) {
            other.resumePaused(sessionId);
        }
    }

    @Override
    public StepCursor lastPausedStep(String sessionId) {
        return other.lastPausedStep(sessionId);
    }

    @Override
    public Store graphStore() {
        return other.graphStore();
    }

    @Override
    public void close() {
        // The checkpointer of Core is shared with sessions that belong to no goal: it stays open.
    }

    /**
     * The goal of the session the current thread works on for the checkpointer; {@code null} for none.
     *
     * @return current thread's goal identifier, or {@code null} outside a goal
     */
    static String currentGoal() {
        return GOAL.get();
    }

    /**
     * Lets the checkpointer of the session do the work: the one of goals when the session belongs
     * to a goal, otherwise the one of Core. While the work is done, the goal of the session is
     * known to the thread, so that state Core keeps under a key is stored with that goal.
     *
     * @param session session selecting the checkpoint store
     * @param work operation to run with that store
     */
    private void run(BaseSession session, java.util.function.Consumer<Checkpointer> work) {
        within(session, store -> {
            work.accept(store);
            return null;
        });
    }

    private <T> T within(BaseSession session, Function<Checkpointer, T> work) {
        String goalId = session == null ? null : GoalSessionIds.goalIdOf(session.sessionId());
        Checkpointer store = goalId == null ? null : goals;
        if (store == null) {
            return work.apply(other);
        }
        String earlier = GOAL.get();
        GOAL.set(goalId);
        try {
            return work.apply(store);
        } finally {
            if (earlier == null) {
                GOAL.remove();
            } else {
                GOAL.set(earlier);
            }
        }
    }
}
