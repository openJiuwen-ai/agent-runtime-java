/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.util.Optional;

/**
 * An agent as the runtime engine sees it.
 *
 * <p>The engine calls {@link #run} once for every run and asks the agent where an input belongs
 * before the first run of a goal. The agent decides what to do; the engine decides when to call
 * it.
 *
 * <p>An agent that works through the runtime engine implements this interface, for example an
 * agent that works with goals. Agents that are served by the existing pipeline keep using
 * {@link com.openjiuwen.service.spec.spi.AgentHandler}; that interface is not changed.
 *
 * @since 0.1.6
 */
public interface GoalAgentHandler {

    /**
     * Executes one run.
     *
     * <p>The call blocks until the agent finished the run or needs something from outside; the
     * engine runs it on a thread of its own. The agent reports what it produced through the
     * observer and stops as soon as the observer reports that the run was cancelled.
     *
     * <p>The request tells the agent which goal and which run it works on through the metadata
     * keys {@code runtime.goalId}, {@code runtime.runId} and {@code runtime.trigger}. The handle
     * of the agent instance of the goal is in {@link ServeRequest#getGoalToken()}.
     *
     * @param request the request that carries the input
     * @param observer where the agent reports chunks and errors
     */
    void run(ServeRequest request, QueryStreamObserver observer);

    /**
     * Runs the agent for one input and reports on the run. Agents that need to ask the runtime
     * engine for something while they run, such as a remote call, override this method and use
     * the {@link GoalRunObserver}; other agents only implement
     * {@link #run(ServeRequest, QueryStreamObserver)}.
     *
     * @param request the input
     * @param observer receives the output of the run and the requests of the agent
     */
    default void run(ServeRequest request, GoalRunObserver observer) {
        run(request, (QueryStreamObserver) observer);
    }

    /**
     * Starts the agent before the first run. The engine calls it once.
     */
    default void start() {
    }

    /**
     * Stops the agent when the engine stops.
     */
    default void stop() {
    }

    /**
     * Returns whether this agent works with goals.
     *
     * <p>For an agent that does, the engine creates a goal for an input that starts something
     * new, asks the agent where every other input belongs, and may keep one agent instance per
     * goal. For an agent that does not, every input is one run on its own.
     *
     * <p>An agent that overrides any of {@link #decideInput(InputContext)},
     * {@link #prepareGoal(GoalStart)}, {@link #completeGoal(String, Optional)} or
     * {@link #maxConcurrentGoals(String)} must also override this method to return {@code true}.
     *
     * @return {@code true} when the agent works with goals
     */
    default boolean supportsGoals() {
        return false;
    }

    /**
     * Decides whether an input starts a new goal or belongs to a goal that exists.
     *
     * <p>The engine calls it before it creates an agent instance and before it starts any run for
     * the input, so the method must only classify the input and must not execute business. It is
     * called only when the input names no goal.
     *
     * <p>The default decision is a new goal.
     *
     * @param context the input, the recent history of the session, and the open goals of the
     *     session
     * @return the decision
     */
    default InputDecision decideInput(InputContext context) {
        return InputDecision.newGoal();
    }

    /**
     * Prepares the agent instance of a goal. Called once, when the goal is about to run for the
     * first time.
     *
     * <p>The returned handle is handed to every run of the goal through
     * {@link ServeRequest#getGoalToken()}. An empty result means the agent works without an
     * instance, which is the default.
     *
     * @param start the goal that is about to run
     * @return the handle of the instance, or an empty result
     */
    default Optional<Object> prepareGoal(GoalStart start) {
        return Optional.empty();
    }

    /**
     * Releases the agent instance of a goal. Called when the goal is closed.
     *
     * <p>Implementations must treat an empty handle as a no-op.
     *
     * @param goalId goal identifier
     * @param goalToken the handle returned by {@link #prepareGoal(GoalStart)}
     */
    default void completeGoal(String goalId, Optional<Object> goalToken) {
    }

    /**
     * Returns how many goals of one session the agent allows to run at the same time. The engine
     * queues the other goals of the session until a running goal waits or closes.
     *
     * <p>The default is unlimited.
     *
     * @param sessionId session identifier
     * @return the maximum number of goals that may run at the same time; at least 1
     */
    default int maxConcurrentGoals(String sessionId) {
        return Integer.MAX_VALUE;
    }
}
