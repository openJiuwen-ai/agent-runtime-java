/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import java.util.List;
import java.util.Map;

/**
 * Port of agent_runtime/session_manager/routing.py.
 *
 * <p>AND branch: true only when all children are true.
 *
 * @param children immutable child nodes, in source order
 * @since 2026-12-18
 */
public record AndNode(List<BoolNode> children) implements BoolNode {
    /**
     * Canonical constructor; copies {@code children} into an immutable list (Python tuple).
     *
     * @param children child nodes
     */
    public AndNode {
        children = List.copyOf(children);
    }

    @Override
    public boolean matches(Map<String, String> attrs) {
        for (BoolNode child : children) {
            if (!child.matches(attrs)) {
                return false;
            }
        }
        return true;
    }
}
