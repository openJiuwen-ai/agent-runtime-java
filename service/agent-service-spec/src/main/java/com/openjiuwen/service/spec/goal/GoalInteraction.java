/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

/**
 * A request the agent made to the user and the answer the user gave.
 *
 * <p>The answer is not printed by {@link #toString()} so that an answer does not end up in a log by
 * accident.
 *
 * @param interactionId identifier of the interaction
 * @param type type of the interaction, for example {@code confirmation} or {@code selection}
 * @param request what the agent asked
 * @param answer what the user answered; {@code null} while the interaction is unanswered
 * @since 0.1.6
 */
public record GoalInteraction(String interactionId, String type, Object request, Object answer) {

    public GoalInteraction {
        if (interactionId == null || interactionId.isBlank()) {
            throw new IllegalArgumentException("interactionId is required");
        }
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("interaction type is required");
        }
    }

    /**
     * Whether the user has answered.
     *
     * @return {@code true} when an answer is present
     */
    public boolean isAnswered() {
        return answer != null;
    }

    /**
     * Creates an interaction that has no answer yet.
     *
     * @param interactionId identifier used to correlate the answer
     * @param type kind of interaction
     * @param request prompt or data presented to the user
     * @return interaction awaiting its first answer
     */
    public static GoalInteraction open(String interactionId, String type, Object request) {
        return new GoalInteraction(interactionId, type, request, null);
    }

    /**
     * Returns a copy of the interaction with the given answer.
     *
     * @param newAnswer answer to associate with this interaction
     * @return copy of the interaction containing the answer
     */
    public GoalInteraction withAnswer(Object newAnswer) {
        return new GoalInteraction(interactionId, type, request, newAnswer);
    }

    @Override
    public String toString() {
        return "GoalInteraction[interactionId=" + interactionId + ", type=" + type + ", request=" + request
                + ", answered=" + isAnswered() + "]";
    }
}
