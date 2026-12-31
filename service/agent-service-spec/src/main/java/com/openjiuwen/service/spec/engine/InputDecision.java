/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Where an input belongs, as the agent decided.
 *
 * <p>An input starts a new goal, continues or changes a goal that exists, or cannot be placed and
 * is to be clarified with the user.
 *
 * @param goalId identifier of the goal the input belongs to; {@code null} for a new goal or a
 *     clarification
 * @param isModification whether the input changes what the goal is about, instead of answering it
 * @param description what a new goal is about; {@code null} lets the runtime engine use the text of
 *     the input
 * @param clarification the question to ask the user; {@code null} unless the input is clarified
 * @param control explicit goal control, never a transaction answer or plan modification
 * @since 0.1.6
 */
public record InputDecision(String goalId, boolean isModification, String description, Clarification clarification,
        ControlAction control) {

    public InputDecision {
        if (control != null) {
            boolean isAddressed = goalId != null && !goalId.isBlank();
            if (control == ControlAction.CANCEL_RUN || isModification || description != null
                    || isAddressed == (clarification != null)) {
                throw new IllegalArgumentException("a control requires a goal or a clarification");
            }
        }
    }

    public InputDecision(String goalId, boolean isModification, String description, Clarification clarification) {
        this(goalId, isModification, description, clarification, null);
    }

    /**
     * Route an explicit instruction to pause or cancel an existing goal.
     *
     * @param goalId identifier of the goal
     * @param action requested operation
     * @return decision targeting the selected goal with the requested action
     */
    public static InputDecision controlGoal(String goalId, ControlAction action) {
        return new InputDecision(goalId, false, null, null, java.util.Objects.requireNonNull(action));
    }

    /**
     * Ask which goal to control, retaining the action until the user chooses.
     *
     * @param question question awaiting an answer
     * @param action requested operation
     * @return decision asking the user to select a goal for the action
     */
    public static InputDecision clarifyControl(Clarification question, ControlAction action) {
        return new InputDecision(null, false, null, question, java.util.Objects.requireNonNull(action));
    }

    private static final InputDecision NEW_GOAL = new InputDecision(null, false, null, null);

    /**
     * Starts a new goal described by the text of the input.
     *
     * @return the decision
     */
    public static InputDecision newGoal() {
        return NEW_GOAL;
    }

    /**
     * Starts a new goal.
     *
     * @param goalDescription what the new goal is about; {@code null} or blank lets the runtime engine
     *     use the text of the input
     * @return the decision
     */
    public static InputDecision newGoal(String goalDescription) {
        return new InputDecision(null, false, goalDescription == null || goalDescription.isBlank() ? null
                : goalDescription, null);
    }

    /**
     * The input answers or continues a goal that exists.
     *
     * @param existingGoalId identifier of the goal
     * @return the decision
     */
    public static InputDecision continueGoal(String existingGoalId) {
        return of(existingGoalId, false);
    }

    /**
     * The input changes what a goal that exists is about.
     *
     * @param existingGoalId identifier of the goal
     * @return the decision
     */
    public static InputDecision modifyGoal(String existingGoalId) {
        return of(existingGoalId, true);
    }

    /**
     * The input changes what a goal that exists is about.
     *
     * @param existingGoalId identifier of the goal
     * @param changedDescription what the goal is about after the change
     * @return the decision
     */
    public static InputDecision modifyGoal(String existingGoalId, String changedDescription) {
        InputDecision decision = of(existingGoalId, true);
        return changedDescription == null || changedDescription.isBlank() ? decision
                : new InputDecision(existingGoalId, true, changedDescription, null);
    }

    /**
     * The agent could not tell which goal the input belongs to and asks the user.
     *
     * @param question the question with the goals to choose from
     * @return the decision
     */
    public static InputDecision clarify(Clarification question) {
        if (question == null) {
            throw new IllegalArgumentException("clarification is required");
        }
        return new InputDecision(null, false, null, question);
    }

    private static InputDecision of(String existingGoalId, boolean isModification) {
        if (existingGoalId == null || existingGoalId.isBlank()) {
            throw new IllegalArgumentException("goalId is required to continue a goal");
        }
        return new InputDecision(existingGoalId, isModification, null, null);
    }

    /**
     * Whether the input starts a new goal.
     *
     * @return {@code true} when no existing goal is named and nothing is to be clarified
     */
    public boolean isNewGoal() {
        return goalId == null && clarification == null;
    }

    /**
     * Whether the user has to be asked which goal the input belongs to.
     *
     * @return {@code true} when the input is to be clarified
     */
    public boolean isClarification() {
        return clarification != null;
    }
}
