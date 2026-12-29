/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.Map;

/**
 * Port of agent_runtime/session_manager/routing.py.
 *
 * <p>Expression tree node (Python type alias {@code BoolNode = MatchExpression | AndNode | OrNode}): a
 * condition leaf or an and/or branch. It is the parse product of a {@code routing_rules} string; scopes store
 * the original string in {@code expr}.
 *
 * @since 2026-12-18
 */
public sealed interface BoolNode permits MatchExpression, AndNode, OrNode {
    /**
     * Evaluates the node against the request attributes.
     *
     * @param attrs attribute map keyed by {@code user_id} / {@code group_id} / {@code bot_id}; a missing key
     *              evaluates as the empty string
     * @return true when the expression holds
     */
    boolean matches(Map<String, String> attrs);
}
