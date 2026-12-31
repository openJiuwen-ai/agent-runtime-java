/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import java.util.Optional;

/**
 * The identifier of the session an agent works in when it runs for a goal.
 *
 * <p>Every goal of a session gets a session of its own, so that goals that run at the same time
 * or one after the other never mix what they keep. The identifier of that session is the
 * identifier of the conversation of the user, the separator, and the identifier of the goal.
 *
 * @since 0.1.6
 */
public final class GoalSessionIds {
    /** What separates the conversation of the user from the goal in the identifier of a session. */
    public static final String SEPARATOR = "__goal__";

    private GoalSessionIds() {
    }

    /**
     * Returns the identifier of the session of a goal.
     *
     * @param sessionId identifier of the conversation of the user
     * @param goalId goal identifier
     * @return the identifier of the session of the goal
     */
    public static String ofGoal(String sessionId, String goalId) {
        if (sessionId == null || sessionId.isBlank() || goalId == null || goalId.isBlank()) {
            throw new IllegalArgumentException("sessionId and goalId are required");
        }
        return sessionId + SEPARATOR + goalId;
    }

    /**
     * The conversation is opaque and may itself contain the reserved goal separator.
     *
     * @param sessionId identifier of the conversation
     * @return conversation prefix, or the original identifier when no separator is present
     */
    public static String conversationOf(String sessionId) {
        int at = sessionId == null ? -1 : sessionId.lastIndexOf(SEPARATOR);
        return at < 0 ? sessionId : sessionId.substring(0, at);
    }

    /**
     * Only the root session receives conversation history. Child tool sessions have a suffix.
     *
     * @param sessionId identifier of the conversation
     * @return whether the session is the root of a goal
     */
    public static boolean isRoot(String sessionId) {
        return findGoalId(sessionId).filter(id -> sessionId.endsWith(SEPARATOR + id)).isPresent();
    }

    /**
     * Returns the goal a session identifier belongs to. The identifier may carry more parts after
     * the goal, separated by characters that never occur in the identifier of a goal.
     *
     * @param sessionId identifier of a session, or a key that contains one
     * @return the goal identifier, or {@code null} when the session belongs to no goal
     */
    public static String goalIdOf(String sessionId) {
        return findGoalId(sessionId).orElse(null);
    }

    private static Optional<String> findGoalId(String sessionId) {
        int at = sessionId == null ? -1 : sessionId.lastIndexOf(SEPARATOR);
        if (at < 0) {
            return Optional.empty();
        }
        int from = at + SEPARATOR.length();
        int end = from;
        while (end < sessionId.length() && partOfGoalId(sessionId.charAt(end))) {
            end++;
        }
        return end == from ? Optional.empty() : Optional.of(sessionId.substring(from, end));
    }

    /**
     * Returns whether a session identifier is that of a goal.
     *
     * @param sessionId identifier of a session, or a key that contains one
     * @return {@code true} when a goal identifier follows the separator
     */
    public static boolean isGoalSession(String sessionId) {
        return findGoalId(sessionId).isPresent();
    }

    /**
     * A goal identifier is made of letters, digits, hyphens and underscores.
     *
     * @param character candidate character in the goal identifier
     * @return whether the character is valid within the goal identifier
     */
    private static boolean partOfGoalId(char character) {
        return Character.isLetterOrDigit(character) || character == '-' || character == '_';
    }
}
