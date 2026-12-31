/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Decides which goal an input belongs to.
 *
 * <p>The runtime engine asks the classifier before it creates a goal and before it starts any run
 * for an input, so a classifier only classifies: it executes no business. The engine owns
 * everything else about goals, such as creating, starting and releasing the handler that runs a
 * goal and limiting how many goals run at the same time.
 *
 * <p>A classifier keeps no state of a goal or of a run. Everything it needs is in the
 * {@link InputContext}, so one classifier serves any number of sessions.
 *
 * @since 0.1.6
 */
public interface GoalInputClassifier {
    /**
     * Decides whether an input starts a new goal or belongs to a goal that exists.
     *
     * <p>The engine calls it only when the input names no goal.
     *
     * @param context the input, the recent history of the session, and the open goals of the
     *     session
     * @return the decision
     * @throws InputDecisionException when the input cannot be placed; the engine then rejects the
     *     input and no goal receives it
     */
    InputDecision classify(InputContext context) throws InputDecisionException;

    /**
     * Recognize an explicit legacy text command addressed to an already suspended goal.
     * Called on the goal queue. Do not invoke a model or execute business logic here.
     * Prefer controlGoal with RESUME_GOAL for unaddressed natural language.
     *
     * @param text user input to inspect
     * @return whether the input requests a resume
     */
    default boolean requestsResume(String text) {
        return "continue".equalsIgnoreCase(text.strip()) || "resume".equalsIgnoreCase(text.strip());
    }
}
