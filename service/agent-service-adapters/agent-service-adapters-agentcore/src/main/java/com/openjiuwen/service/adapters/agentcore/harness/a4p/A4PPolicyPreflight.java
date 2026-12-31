/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.a4p;

import com.openjiuwen.harness.security.PermissionLevel;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Evaluates a candidate A4P action against the permission policy that judges the call when it runs.
 *
 * <p>Ported from Python {@code jiuwenswarm.agents.harness.common.a4p.preflight}. The intent authorization tool
 * asks the permission rail of its agent for the level its policy gives the action, treated as one literal
 * invocation. An action the policy allows needs no approval and one it denies is refused without a card. A level
 * that cannot be trusted is reported as unknown, which keeps the action in the authorization request instead of
 * guessing.</p>
 *
 * @since 2026-12-31
 */
@FunctionalInterface
public interface A4PPolicyPreflight {
    /** Characters that turn a parameter into a pattern. */
    String PATTERN_CHARS = "*?[";

    /**
     * Evaluates one tool invocation the way the executing permission rail would, before any answer of the user
     * or any A4P token is considered.
     *
     * @param sessionId session the invocation belongs to
     * @param toolName tool of the invocation
     * @param arguments arguments of the invocation
     * @return the level of the policy, or an empty optional when no reliable evaluation is available
     */
    Optional<PermissionLevel> evaluate(String sessionId, String toolName, Map<String, Object> arguments);

    /**
     * Tells whether an authorization action is a literal invocation.
     *
     * <p>A parameter that carries a glob character is a pattern. The policy is evaluated for one call, so it
     * cannot stand for every call a pattern covers, and a token is verified against a call as well.</p>
     *
     * @param action authorization action with {@code name} and {@code params}
     * @return whether every parameter is a literal value
     */
    static boolean isConcreteAction(Map<String, Object> action) {
        return action != null && !containsPattern(action.get("params"));
    }

    /**
     * Tells whether a parameter value carries a glob character anywhere inside it.
     *
     * @param value parameter value: string, map, iterable or anything else
     * @return whether a string in the value carries a glob character
     */
    private static boolean containsPattern(Object value) {
        if (value instanceof String text) {
            return text.chars().anyMatch(character -> PATTERN_CHARS.indexOf(character) >= 0);
        }
        if (value instanceof Map<?, ?> map) {
            return map.values().stream().anyMatch(A4PPolicyPreflight::containsPattern);
        }
        if (value instanceof Iterable<?> items) {
            for (Object item : items) {
                if (containsPattern(item)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * A preflight that receives the rail that evaluates it after the tools of an agent were built.
     *
     * <p>The intent tool of an agent is built before its rails, so it starts bound to nothing: every action is
     * reported as unknown until the rail of the same agent is bound to it.</p>
     *
     * @since 2026-12-31
     */
    final class LateBinding implements A4PPolicyPreflight {
        private volatile A4PPolicyPreflight delegate = (sessionId, toolName, arguments) -> Optional.empty();

        /**
         * Binds the rail that evaluates the actions from now on.
         *
         * @param rail the permission rail of the agent that owns the intent tool
         * @throws NullPointerException when the rail is {@code null}
         */
        public void bind(A4PPolicyPreflight rail) {
            delegate = Objects.requireNonNull(rail, "rail");
        }

        @Override
        public Optional<PermissionLevel> evaluate(String sessionId, String toolName, Map<String, Object> arguments) {
            return delegate.evaluate(sessionId, toolName, arguments);
        }
    }
}
